package app.renkan.activation

import app.renkan.catalog.CatalogAddress
import app.renkan.catalog.CatalogDecoder
import app.renkan.catalog.CatalogDecoding
import app.renkan.catalog.CatalogFixtures
import app.renkan.catalog.CatalogFixtures.extension
import app.renkan.catalog.CatalogFixtures.source
import app.renkan.catalog.CatalogResponse
import app.renkan.catalog.CatalogTransport
import app.renkan.catalog.ContentWarning
import app.renkan.catalog.OriginUse
import app.renkan.catalog.PackageFormat
import app.renkan.catalog.RepositoryFetcher
import app.renkan.catalog.UnsupportedReason
import app.renkan.library.storage.LibraryDatabase
import app.renkan.library.storage.LibraryWriter
import app.renkan.library.storage.RefreshProblem
import app.renkan.library.storage.RepositoryId
import app.renkan.library.storage.libraryTest
import app.renkan.library.storage.withLibrary
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout

/** Loads candidates with the library's real database, package files and fetcher, and a scripted network. */
class CandidateLoaderTest {

    private val directory: Path = Files.createTempDirectory("renkan-candidates")
    private val files = PackageFiles.android(directory, maxBytes = 1_000)
    private val key = Sha256("ab".repeat(32))
    private val name = "app.example.one"
    private val bytes = byteArrayOf(1, 2, 3)
    private val digest = Sha256(MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) })

    @AfterTest
    fun deleteFiles() {
        directory.toFile().walkBottomUp().forEach {
            it.setWritable(true)
            it.delete()
        }
    }

    private class Transport(private val answer: suspend (String) -> CatalogResponse) : CatalogTransport {
        val requests = mutableListOf<String>()

        override suspend fun get(address: CatalogAddress, maxBytes: Int, publicOnly: Boolean): CatalogResponse {
            requests += address.text
            return answer(address.text)
        }
    }

    private val serving = Transport { CatalogResponse.Body(bytes) }

    private fun LibraryWriter.publish(
        id: RepositoryId,
        apkUrl: String = "https://one.example/one.apk",
        library: String = "1.6",
        jarUrl: String? = null,
        signer: Sha256 = key,
        version: Long = 20,
    ) {
        val listing = extension(name, listOf(source(11)), library = library, apkUrl = apkUrl, jarUrl = jarUrl, versionCode = version)
        val store = CatalogFixtures.store(listOf(listing), signingKey = signer.hex)
        catalog.activateCatalog(catalog.beginRefresh(id), assertIs<CatalogDecoding.Decoded>(CatalogDecoder.decode(store)).catalog, Instant.fromEpochSeconds(1))
    }

    private suspend fun LibraryDatabase.repository(apkUrl: String = "https://one.example/one.apk", library: String = "1.6"): RepositoryId =
        write { writer -> writer.catalog.addRepository("https://one.example/index.pb").also { writer.publish(it, apkUrl, library) } }

    private fun inspected(file: Path, signer: Sha256 = key) =
        InspectedPackage(name, 20, "1.6", setOf(signer), if (Files.readAllBytes(file).contentEquals(bytes)) digest else Sha256("0".repeat(64)), ContentWarning.Safe, listOf("app.example.One"), format = PackageFormat.Apk)

    private fun loader(db: LibraryDatabase, transport: Transport, deadline: Duration = 60.seconds, inspector: PackageInspector = PackageInspector(::inspected)) =
        CandidateLoader({ db }, RepositoryFetcher(transport), files, inspector, deadline)

    @Test
    fun desktopUsesOnlyTheListedJarAndAsksBeforeFollowingItsRedirect() = libraryTest { path ->
        withLibrary(path) { db ->
            val id = db.repository()
            val transport = Transport { if ("assets" in it) CatalogResponse.Body(bytes) else CatalogResponse.Redirect("https://assets.example/file") }
            val desktop = PackageFiles.desktop(directory)
            val loader = CandidateLoader({ db }, RepositoryFetcher(transport), desktop, PackageInspector {
                inspected(it).copy(format = PackageFormat.Jar, versionName = "1.6.1")
            })
            val jar = "https://one.example/one.jar"
            assertEquals(CandidateLoad.NotOffered, loader.load(id, name))
            db.write { it.publish(id, jarUrl = jar, library = "1.7") }
            assertIs<CandidateLoad.Unsupported>(loader.load(id, name))
            assertEquals(emptyList(), transport.requests)
            db.write { it.publish(id, jarUrl = jar) }
            assertEquals(CandidateLoad.NeedsApproval("Example", OriginUse.Redirect, "https://assets.example", 3), loader.load(id, name))
            assertEquals(listOf(jar), transport.requests)
            db.write { it.catalog.approveOrigin(id, "https://assets.example") }
            val checked = assertIs<CandidateLoad.Checked>(loader.load(id, name))
            assertEquals(PackageFormat.Jar, assertIs<CandidateVerdict.NeedsApproval>(checked.verdict).request.format)
            assertEquals(listOf(jar, jar, "https://assets.example/file"), transport.requests)
            val wrong = CandidateLoader({ db }, RepositoryFetcher(transport), desktop, PackageInspector(::inspected))
            assertEquals(CandidateLoad.NotAnExtension, wrong.load(id, name))
            val changing = Transport {
                db.write { it.publish(id, jarUrl = jar) }
                CatalogResponse.Body(bytes)
            }
            val stale = CandidateLoader({ db }, RepositoryFetcher(changing), desktop, PackageInspector {
                inspected(it).copy(format = PackageFormat.Jar, versionName = "1.6.1")
            })
            assertEquals(CandidateLoad.NotOffered, stale.load(id, name))
        }
    }

    @Test
    fun verifiedJarMustMatchTheListingAndItsApprovalSurvivesAReopen() = libraryTest { path ->
        val signing = SignedJarFixtures.key(directory)
        val signer = SignedJarFixtures.digest(signing.certificate.encoded)
        val jar = "https://one.example/one.jar"
        val desktop = PackageFiles.desktop(directory)
        val db = LibraryDatabase.open(path, PackageFormat.Jar)
        val request = try {
            val id = db.repository()
            db.write { it.publish(id, apkUrl = "", jarUrl = jar, signer = signer) }
            suspend fun check(document: String): CandidateLoad.Checked {
                val signed = SignedJarFixtures.signed(signing, SignedJarFixtures.payload(document))
                val transport = Transport { CatalogResponse.Body(SignedJarFixtures.zip(signed)) }
                val loader = CandidateLoader({ db }, RepositoryFetcher(transport), desktop, JarPackageInspector)
                return assertIs<CandidateLoad.Checked>(loader.load(id, name))
            }
            val xml = SignedJarFixtures.xml
            for (lie in listOf(xml.replace(name, "app.example.two"), xml.replace("1.6.1", "1.6.2"), xml.replace("20", "21"))) {
                assertIs<CandidateVerdict.Rejected>(check(lie).verdict)
            }
            val checked = check(xml)
            val approval = assertIs<CandidateVerdict.NeedsApproval>(checked.verdict).request
            assertEquals(PackageFormat.Jar, approval.format)
            assertFailsWith<IllegalArgumentException> {
                db.write { it.activation.startProbe(approval.copy(format = PackageFormat.Apk), checked.snapshot) }
            }
            db.write { it.activation.startProbe(approval, checked.snapshot) }
            db.write { it.activation.activate(approval) }
            approval
        } finally {
            db.close()
        }
        val reopened = LibraryDatabase.open(path, PackageFormat.Jar)
        try {
            assertEquals(request, reopened.read { it.activation.record(name).active })
            assertNotNull(JarPackageInspector.snapshot(desktop, request))
            val updated = SignedJarFixtures.xml.replace("20", "21")
            val next = SignedJarFixtures.zip(SignedJarFixtures.signed(signing, SignedJarFixtures.payload(updated)))
            val transport = Transport { CatalogResponse.Body(next) }
            val loader = CandidateLoader({ reopened }, RepositoryFetcher(transport), desktop, JarPackageInspector)
            val id = assertNotNull(request.repositoryId)
            reopened.write { it.publish(id, jarUrl = jar, signer = signer, version = 21) }
            assertIs<CandidateVerdict.Eligible>(assertIs<CandidateLoad.Checked>(loader.load(id, name)).verdict)
        } finally {
            reopened.close()
        }
        Unit
    }

    @Test
    fun openingAnAndroidRecordOnDesktopCannotExtendItsApprovalToAJar() = libraryTest { path ->
        val signing = SignedJarFixtures.key(directory)
        val signer = SignedJarFixtures.digest(signing.certificate.encoded)
        val id = withLibrary(path) { db ->
            val id = db.repository()
            val android = PackageApproval(id, name, signer, 19, digest, PackageFormat.Apk)
            db.write { it.publish(id, jarUrl = "https://one.example/one.jar", signer = signer) }
            db.write { it.activation.startProbe(android, 2) }
            db.write { it.activation.activate(android) }
            id
        }
        val db = LibraryDatabase.open(path, PackageFormat.Jar)
        try {
            val jar = SignedJarFixtures.zip(SignedJarFixtures.signed(signing))
            val transport = Transport { CatalogResponse.Body(jar) }
            val desktop = PackageFiles.desktop(directory)
            desktop.add { bytes.inputStream() }
            val loader = CandidateLoader({ db }, RepositoryFetcher(transport), desktop, JarPackageInspector)
            val checked = assertIs<CandidateLoad.Checked>(loader.load(id, name))
            assertIs<CandidateVerdict.NeedsApproval>(checked.verdict)
        } finally {
            db.close()
        }
    }

    @Test
    fun aListedPackageIsStoredAndChecked() = libraryTest { path ->
        withLibrary(path) { db ->
            val id = db.repository()

            val checked = assertIs<CandidateLoad.Checked>(loader(db, serving).load(id, name))

            assertEquals(CandidateVerdict.NeedsApproval(PackageApproval(id, name, key, 20, digest, PackageFormat.Apk), listOf(ApprovalReason.NotYetApproved)), checked.verdict)
            assertEquals(1, checked.snapshot)
            assertContentEquals(bytes, Files.readAllBytes(assertNotNull(files.find(checked.candidate.stagedDigest))))
            assertEquals(ActivationRecord(), db.read { it.activation.record(name) })
            // What was checked is what a probe can start with.
            db.write { it.activation.startProbe(PackageApproval(id, name, key, 20, digest, PackageFormat.Apk), checked.snapshot) }
        }
    }

    @Test
    fun theActiveVersionsApprovalAndAgeCount() = libraryTest { path ->
        withLibrary(path) { db ->
            val id = db.repository()
            suspend fun activate(version: PackageApproval) = db.write {
                it.activation.startProbe(version, 1)
                it.activation.activate(version)
            }
            activate(PackageApproval(id, name, key, 19, Sha256("1".repeat(64)), PackageFormat.Apk))
            assertIs<CandidateVerdict.Eligible>(assertIs<CandidateLoad.Checked>(loader(db, serving).load(id, name)).verdict)

            activate(PackageApproval(id, name, key, 21, Sha256("2".repeat(64)), PackageFormat.Apk))
            assertEquals(
                CandidateVerdict.Rejected(listOf(CandidateProblem.OlderThanActive(active = 21, found = 20))),
                assertIs<CandidateLoad.Checked>(loader(db, serving).load(id, name)).verdict,
            )
        }
    }

    @Test
    fun serversTheRepositoryMayNotUseAreAskedAboutOneByOne() = libraryTest { path ->
        withLibrary(path) { db ->
            val id = db.repository(apkUrl = "https://releases.example/one.apk")
            val transport = Transport { if ("releases" in it) CatalogResponse.Redirect("https://assets.example/one") else CatalogResponse.Body(bytes) }
            val loader = loader(db, transport)

            assertEquals(CandidateLoad.NeedsApproval("Example", OriginUse.Package, "https://releases.example", snapshot = 1), loader.load(id, name))
            db.write { it.catalog.approveOrigin(id, "https://releases.example") }
            assertEquals(CandidateLoad.NeedsApproval("Example", OriginUse.Redirect, "https://assets.example", snapshot = 1), loader.load(id, name))
            db.write { it.catalog.approveOrigin(id, "https://assets.example") }
            assertIs<CandidateLoad.Checked>(loader.load(id, name))
            assertEquals(listOf("https://releases.example/one.apk", "https://releases.example/one.apk", "https://assets.example/one"), transport.requests)
        }
    }

    @Test
    fun whatIsNotOfferedOrNotSupportedIsNotDownloaded() = libraryTest { path ->
        withLibrary(path) { db ->
            val id = db.repository(library = "1.5")
            val loader = loader(db, serving)
            assertEquals(CandidateLoad.Unsupported(listOf(UnsupportedReason.ExtensionLibrary("1.5"))), loader.load(id, name))
            assertEquals(CandidateLoad.NotOffered, loader.load(id, "app.example.two"))
            db.write { it.catalog.setRepositoryEnabled(id, false) }
            assertEquals(CandidateLoad.NotOffered, loader.load(id, name))
            db.write { it.catalog.removeRepository(id) }
            assertEquals(CandidateLoad.NotOffered, loader.load(id, name))
            assertEquals(emptyList(), serving.requests)
        }
    }

    @Test
    fun aPackageIsNotOfferedOnceItsRepositoryChangedMeanwhile() = libraryTest { path ->
        val changes = listOf<LibraryWriter.(RepositoryId) -> Unit>(
            { publish(it) },
            { catalog.setRepositoryEnabled(it, false) },
            {
                catalog.setRepositoryEnabled(it, false)
                catalog.setRepositoryEnabled(it, true)
            },
            { catalog.removeRepository(it) },
        )
        withLibrary(path) { db ->
            for ((number, change) in changes.withIndex()) {
                val id = db.write { writer -> writer.catalog.addRepository("https://one.example/$number").also { writer.publish(it) } }
                val transport = Transport {
                    db.write { it.change(id) }
                    CatalogResponse.Body(bytes)
                }
                assertEquals(CandidateLoad.NotOffered, loader(db, transport).load(id, name), "$number")
            }
        }
    }

    @Test
    fun failuresSayWhatWentWrongAndStoreNothing() = libraryTest { path ->
        withLibrary(path) { db ->
            val id = db.repository()
            val silent = Transport { awaitCancellation() }
            assertEquals(CandidateLoad.NotDownloaded(RefreshProblem.TimedOut), loader(db, silent, deadline = 50.milliseconds).load(id, name))
            val elsewhere = Transport { CatalogResponse.Redirect("http://one.example/one.apk") }
            assertEquals(CandidateLoad.NotDownloaded(RefreshProblem.UnusableAddress), loader(db, elsewhere).load(id, name))
            assertEquals(emptyList(), directory.toFile().list().orEmpty().toList())

            assertEquals(CandidateLoad.NotAnExtension, loader(db, serving) { null }.load(id, name))
            val stranger = Sha256("ef".repeat(32))
            assertEquals(
                CandidateVerdict.Rejected(listOf(CandidateProblem.UnexpectedSigner(key.hex, setOf(stranger)))),
                assertIs<CandidateLoad.Checked>(loader(db, serving) { inspected(it, stranger) }.load(id, name)).verdict,
            )
        }
    }

    @Test
    fun cancellingADownloadStoresNothing() = libraryTest { path ->
        withLibrary(path) { db ->
            val id = db.repository()
            val asked = CompletableDeferred<Unit>()
            val transport = Transport {
                asked.complete(Unit)
                awaitCancellation()
            }
            coroutineScope {
                val loading = async { loader(db, transport).load(id, name) }
                withTimeout(30.seconds) { asked.await() }
                loading.cancelAndJoin()
            }
            assertEquals(emptyList(), directory.toFile().list().orEmpty().toList())
        }
    }
}
