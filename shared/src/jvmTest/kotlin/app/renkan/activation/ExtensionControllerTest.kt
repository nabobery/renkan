package app.renkan.activation

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import app.renkan.catalog.CatalogAddress
import app.renkan.catalog.CatalogFixtures
import app.renkan.catalog.CatalogFixtures.extension
import app.renkan.catalog.CatalogFixtures.source
import app.renkan.catalog.CatalogResponse
import app.renkan.catalog.CatalogTransport
import app.renkan.catalog.ContentWarning
import app.renkan.catalog.OriginUse
import app.renkan.catalog.PackageFormat
import app.renkan.catalog.PackageHost
import app.renkan.catalog.RepositoriesState
import app.renkan.catalog.RepositoryController
import app.renkan.catalog.RepositoryFetcher
import app.renkan.catalog.SourceId
import app.renkan.catalog.gzip
import app.renkan.library.storage.LibraryDatabase
import app.renkan.library.storage.RepositoryId
import app.renkan.library.storage.SqlActivationReader
import app.renkan.library.storage.libraryTest
import app.renkan.library.storage.useThenClose
import app.renkan.library.storage.withLibrary
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/** Drives the controller with the real repository controller, database and package files, a scripted network and a scripted trial. */
class ExtensionControllerTest {

    private val directory: Path = Files.createTempDirectory("renkan-extensions")
    private val key = Sha256("ab".repeat(32))
    private val name = "app.example.one"
    private val other = "app.example.two"
    private val index = "https://one.example/index.pb"

    /** An extension that uses the Runtime, which comes from a repository of its own. */
    private val dependent = "app.example.dependent"
    private val runtimeKey = Sha256("ba".repeat(32))
    private val runtimeIndex = "https://runtime.example/index.pb"
    private val images = RuntimeModule("images", api = 2, lowestApi = 1)

    /** The bytes of version [code] of [packageName], which the scripted inspector reads back. */
    private fun bytes(code: Long, packageName: String = name) = "$packageName $code".encodeToByteArray()

    private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").result(bytes)
    private fun MessageDigest.result(bytes: ByteArray): Sha256 = apply { update(bytes) }.result()

    private fun version(repository: RepositoryId?, code: Long, packageName: String = name) =
        PackageApproval(repository, packageName, if (packageName == RuntimePackage.NAME) runtimeKey else key, code, digest(bytes(code, packageName)), PackageFormat.Apk)

    /** The source the repository lists for [packageName]. */
    private fun sourceOf(packageName: String = name) = ProvidedSource(SourceId(packageName.hashCode().toLong()), "Source", "en")
    private fun started(packageName: String = name) = TrialReport(TrialOutcome.Started(listOf(sourceOf(packageName))))

    @AfterTest
    fun deleteFiles() {
        directory.toFile().walkBottomUp().forEach {
            it.setWritable(true)
            it.delete()
        }
    }

    /** The package whose file fails to be read. */
    @Volatile
    private var unreadable: String? = null

    /** Whether asking for the library fails. */
    @Volatile
    private var libraryFails = false

    /** The versions that use the Runtime, besides each of [dependent]. */
    private val runtimeVersions = ConcurrentHashMap.newKeySet<Pair<String, Long>>()
    private val inspections = AtomicInteger()

    /** Runs before a file is inspected, and returns whether it can be. */
    @Volatile
    private var inspecting: suspend () -> Boolean = { true }

    @Volatile
    private var warning: ContentWarning = ContentWarning.Safe

    private val inspector = PackageInspector { file ->
        inspections.incrementAndGet()
        if (!inspecting()) return@PackageInspector null
        val (packageName, code) = Files.readAllBytes(file).decodeToString().split(' ')
        if (packageName == unreadable) throw IOException("unreadable")
        InspectedPackage(packageName, code.toLong(), "1.6", setOf(if (packageName == RuntimePackage.NAME) runtimeKey else key), digestOf(file), warning, listOf("$packageName.Main"), usesRuntime = packageName == dependent || (packageName to code.toLong()) in runtimeVersions, format = PackageFormat.Apk)
    }

    /** Serves the packages in version [listed], each from [packageOrigin], and the Runtime in version [runtimeListed] from its own repository. */
    private inner class Network : CatalogTransport {
        @Volatile
        var listed = 20L

        @Volatile
        var runtimeListed = 1L

        @Volatile
        var runtimeApk = true

        @Volatile
        var packageOrigin = "https://one.example"

        @Volatile
        var stalled: String? = null
        val requests = ConcurrentLinkedQueue<String>()

        override suspend fun get(address: CatalogAddress, maxBytes: Int, publicOnly: Boolean): CatalogResponse {
            requests += address.text
            val packageName = address.text.substringAfterLast('/').substringBefore('-')
            if (packageName == stalled) awaitCancellation()
            return CatalogResponse.Body(
                if (address.text == runtimeIndex) {
                    val runtime = RuntimePackage.NAME
                    gzip(
                        CatalogFixtures.store(
                            listOf(extension(runtime, listOf(source(7)), apkUrl = if (runtimeApk) "https://runtime.example/$runtime-$runtimeListed" else "", versionCode = runtimeListed)),
                            signingKey = runtimeKey.hex,
                            name = "Runtime repository",
                        ),
                    )
                } else if (address.text == index) {
                    gzip(
                        CatalogFixtures.store(
                            listOf(name, other, dependent).map { extension(it, listOf(source(it.hashCode().toLong())), apkUrl = "$packageOrigin/$it-$listed", versionCode = listed) },
                            signingKey = key.hex,
                        ),
                    )
                } else {
                    bytes(address.text.substringAfterLast('-').toLong(), packageName)
                },
            )
        }
    }

    private inner class Trial : PackageTrial {
        val runs = ConcurrentLinkedQueue<String>()

        @Volatile
        var answer: suspend (String) -> TrialReport = { ran ->
            val packageName = ran.substringBefore(' ')
            when {
                packageName == RuntimePackage.NAME -> TrialReport(TrialOutcome.Started(), modules = listOf(images))
                " with " in ran -> started(packageName).copy(modules = listOf(images), lookups = listOf(ModuleLookup("images", ModuleAnswer.Accepted)))
                else -> started(packageName)
            }
        }

        override suspend fun run(tried: PackageCode, runtime: PackageCode?): TrialReport {
            val ran = listOfNotNull(tried, runtime).joinToString(" with ") { "${Files.readAllBytes(it.file).decodeToString()} ${it.entryClasses.joinToString()}" }
            runs += ran
            return answer(ran)
        }
    }

    private class App(val db: LibraryDatabase, val repositories: RepositoryController, val extensions: ExtensionController, val network: Network, val trial: Trial) {
        suspend fun until(condition: (ExtensionsState) -> Boolean): ExtensionsState = withTimeout(30.seconds) { extensions.state.first(condition) }

        suspend fun status(packageName: String, condition: (ExtensionStatus) -> Boolean): ExtensionStatus =
            until { state -> state.of(packageName)?.let(condition) == true }.of(packageName)!!

        suspend fun addRepository(address: String): RepositoryId {
            repositories.add(address)
            return withTimeout(30.seconds) { repositories.state.first { state -> state.repositories.any { it.address == address && it.published != null && !it.refreshing } } }
                .repositories.single { it.address == address }.id
        }

        suspend fun refresh(id: RepositoryId) {
            val before = db.read { it.catalog.repository(id) }!!.snapshot
            repositories.refresh(id)
            withTimeout(30.seconds) { repositories.state.first { state -> state.repositories.none { it.refreshing } && db.read { it.catalog.repository(id) }!!.snapshot > before } }
        }

        suspend fun install(id: RepositoryId, packageName: String) {
            extensions.install(id, packageName)
            val asked = status(packageName) { it.step == null && (it.question != null || it.problem != null || it.active != null) }
            asked.question?.let { extensions.answer(packageName, it, allow = true) }
            status(packageName) { it.step == null && it.question == null }
        }

        suspend fun record(packageName: String) = db.read { it.activation.record(packageName) }
    }

    /** Runs [body] with production controllers over [path] as one run of the app would, and closes them. */
    private suspend fun app(
        path: String,
        network: Network = Network(),
        trial: Trial = Trial(),
        driver: SQLiteDriver = BundledSQLiteDriver(),
        body: suspend App.() -> Unit,
    ) = LibraryDatabase.open(path, driver, PackageFormat.Apk).useThenClose { db ->
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val fetcher = RepositoryFetcher(network)
        val repositories = RepositoryController({ db }, scope, fetcher, PackageHost.Android)
        val extensions = ExtensionController({ if (libraryFails) throw IOException("library") else db }, repositories.state, scope, PackageFiles.android(directory, 1_000), fetcher, inspector, trial)
        try {
            App(db, repositories, extensions, network, trial).run {
                until { it.loaded }
                body()
            }
        } finally {
            withTimeout(30.seconds) {
                extensions.close()
                repositories.close()
            }
            scope.cancel()
        }
    }

    private fun fileNames() = directory.toFile().list().orEmpty().toSet()
    private fun fileOf(code: Long) = "${digest(bytes(code))}.apk"

    @Test
    fun aPackageIsTriedAndBecomesActiveOnlyAfterTheApprovalOfExactlyThatVersion() = libraryTest { path ->
        app(path) {
            val id = addRepository(index)
            extensions.install(id, name)
            val question = assertIs<ExtensionQuestion.Approve>(status(name) { it.question != null && it.step == null }.question)
            assertEquals(version(id, 20), question.request)
            assertEquals(listOf<ApprovalReason>(ApprovalReason.NotYetApproved), question.reasons)
            assertEquals(emptyList(), trial.runs.toList())
            assertEquals(ActivationRecord(), record(name))

            val recorded = CompletableDeferred<ActivationRecord>()
            trial.answer = {
                recorded.complete(record(name))
                started()
            }
            extensions.answer(name, question, allow = true)

            assertEquals(ExtensionStatus(name, active = version(id, 20), sources = listOf(sourceOf())), status(name) { it.active != null && it.step == null })
            assertEquals(ActivationRecord(probing = version(id, 20)), withTimeout(30.seconds) { recorded.await() })
            assertEquals(listOf("$name 20 $name.Main"), trial.runs.toList())
            assertEquals(ActivationRecord(active = version(id, 20)), record(name))
        }
    }

    @Test
    fun aDeclinedOrOutdatedAnswerTriesNothing() = libraryTest { path ->
        app(path) {
            val id = addRepository(index)
            extensions.install(id, name)
            val first = status(name) { it.question != null && it.step == null }.question!!
            extensions.answer(name, first, allow = false)
            until { it.of(name) == null }
            extensions.answer(name, first, allow = true)

            network.listed = 21
            extensions.install(id, name)
            // The listing still names 20, so this asks about the same version again, until a refresh lists another.
            status(name) { it.question != null && it.step == null }
            refresh(id)
            until { it.of(name) == null }
            extensions.answer(name, first, allow = true)
            extensions.install(id, name)
            val next = assertIs<ExtensionQuestion.Approve>(status(name) { it.question != null && it.step == null }.question)
            assertEquals(21, next.request.versionCode)
            extensions.answer(name, first, allow = true)
            assertEquals(emptyList(), trial.runs.toList())
            assertEquals(next, extensions.state.value.of(name)?.question)
        }
    }

    @Test
    fun anAnswerCannotCrossARefreshEvenWhenTheNewListingLooksIdentical() = libraryTest { path ->
        app(path) {
            val id = addRepository(index)
            extensions.install(id, name)
            val old = status(name) { it.question != null }.question!!
            refresh(id)
            until { it.of(name) == null }
            extensions.install(id, name)
            val current = status(name) { it.question != null }.question!!
            extensions.answer(name, old, allow = true)
            assertEquals(current, extensions.state.value.of(name)?.question)
            assertEquals(ActivationRecord(), record(name))
            assertEquals(emptyList(), trial.runs.toList())
        }
    }

    @Test
    fun aJarOnlyRuntimeIsNotOfferedToAnAndroidExtension() = libraryTest { path ->
        app(path) {
            network.runtimeApk = false
            addRepository(runtimeIndex)
            install(addRepository(index), dependent)
            assertEquals(RuntimeStatus.Missing(emptyList()), extensions.state.value.of(dependent)?.runtime)
        }
    }

    @Test
    fun theQuestionComparesWarningsFromInspectedFilesAfterARestart() = libraryTest { path ->
        app(path) {
            val id = addRepository(index)
            install(id, name)
        }
        app(path) {
            val repository = db.read { it.catalog.repositories().single().id }
            warning = ContentWarning.Nsfw
            network.listed = 21
            refresh(repository)
            extensions.install(repository, name)
            val question = assertIs<ExtensionQuestion.Approve>(status(name) { it.question != null }.question)
            assertEquals(ContentWarning.Safe, question.previousWarning)
            assertEquals(ContentWarning.Nsfw, question.contentWarning)
            assertEquals(listOf<ApprovalReason>(ApprovalReason.ContentUnderstated(ContentWarning.Safe, ContentWarning.Nsfw)), question.reasons)
            assertEquals(emptyList(), trial.runs.toList())
        }
    }

    @Test
    fun aFailedUpdateLeavesTheWorkingVersionAsItWas() = libraryTest { path ->
        app(path) {
            val id = addRepository(index)
            install(id, name)
            network.listed = 21
            refresh(id)
            val outcomes = listOf(TrialOutcome.Incompatible("a.B"), TrialOutcome.Failed("no"), TrialOutcome.Died, TrialOutcome.TimedOut, TrialOutcome.Unavailable)
            for (outcome in outcomes) {
                trial.answer = { TrialReport(outcome) }
                extensions.install(id, name)
                val status = status(name) { it.step == null && (it.problem as? ExtensionProblem.TrialFailed)?.outcome == outcome }
                assertEquals(ExtensionStatus(name, active = version(id, 20), problem = ExtensionProblem.TrialFailed(21, outcome), sources = listOf(sourceOf())), status)
                assertEquals(ActivationRecord(active = version(id, 20)), record(name))
                assertContentEquals(bytes(20), Files.readAllBytes(directory.resolve(fileOf(20))))
            }
            // A failure is not retried by itself.
            assertEquals(1 + outcomes.size, trial.runs.size)

            trial.answer = { started() }
            extensions.install(id, name)
            status(name) { it.active == version(id, 21) && it.step == null && it.problem == null }
            assertEquals(ActivationRecord(active = version(id, 21), lastGood = version(id, 20)), record(name))
        }
    }

    @Test
    fun eachNewServerIsAskedAboutBeforeItIsContacted() = libraryTest { path ->
        val network = Network().apply { packageOrigin = "https://files.example" }
        app(path, network) {
            val id = addRepository(index)
            extensions.install(id, name)
            val question = status(name) { it.question != null && it.step == null }.question!!
            assertEquals(ExtensionQuestion.ContactOrigin(id, "Example", OriginUse.Package, "https://files.example", snapshot = 1), question)
            assertEquals(listOf(index), network.requests.toList())

            extensions.answer(name, question, allow = true)
            assertIs<ExtensionQuestion.Approve>(status(name) { it.step == null && it.question != null && it.question != question }.question)
        }
    }

    @Test
    fun aServerTheRepositoryNoLongerUsesIsNotAllowed() = libraryTest { path ->
        val network = Network().apply { packageOrigin = "https://files.example" }
        app(path, network) {
            val id = addRepository(index)
            extensions.install(id, name)
            val question = status(name) { it.question != null && it.step == null }.question!!
            network.packageOrigin = "https://one.example"
            refresh(id)
            until { it.of(name) == null }

            // The answer can also be given before the refresh is noticed, so the grant itself checks.
            network.packageOrigin = "https://files.example"
            refresh(id)
            extensions.install(id, name)
            val current = assertIs<ExtensionQuestion.ContactOrigin>(status(name) { it.question != null && it.step == null }.question)
            assertEquals(assertIs<ExtensionQuestion.ContactOrigin>(question).copy(snapshot = 3), current)
            extensions.answer(name, question, allow = true)
            assertEquals(current, extensions.state.value.of(name)?.question)
            db.write { it.catalog.activateCatalog(it.catalog.beginRefresh(id), checkNotNull(it.catalog.catalog(id)), Instant.fromEpochSeconds(1)) }
            extensions.answer(name, current, allow = true)
            assertEquals(ExtensionProblem.NotOffered, status(name) { it.step == null && it.problem != null }.problem)
            assertEquals(emptySet(), db.read { it.catalog.approvedOrigins(id) })
        }
    }

    @Test
    fun removingOrTurningOffTheRepositoryStopsTheTrialAndNothingBecomesActive() = libraryTest { path ->
        app(path) {
            for (end in listOf<(RepositoryId) -> Unit>({ repositories.setEnabled(it, false) }, repositories::remove)) {
                val id = addRepository(index)
                val started = CompletableDeferred<Unit>()
                val stopped = CompletableDeferred<Unit>()
                trial.answer = {
                    started.complete(Unit)
                    try {
                        awaitCancellation()
                    } finally {
                        stopped.complete(Unit)
                    }
                }
                extensions.install(id, name)
                extensions.answer(name, status(name) { it.question != null && it.step == null }.question!!, allow = true)
                withTimeout(30.seconds) { started.await() }

                end(id)

                withTimeout(30.seconds) { stopped.await() }
                until { it.of(name) == null }
                assertEquals(ActivationRecord(), record(name))
                repositories.remove(id)
                withTimeout(30.seconds) { repositories.state.first { it.repositories.isEmpty() } }
            }
        }
    }

    @Test
    fun turningTheRepositoryOffAndOnAtOnceStopsTheTrialAndTheQuestion() = libraryTest { path ->
        app(path) {
            val id = addRepository(index)
            val started = CompletableDeferred<Unit>()
            val stopped = CompletableDeferred<Unit>()
            trial.answer = {
                started.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    stopped.complete(Unit)
                }
            }
            extensions.install(id, other)
            status(other) { it.question != null && it.step == null }
            extensions.install(id, name)
            extensions.answer(name, status(name) { it.question != null && it.step == null }.question!!, allow = true)
            withTimeout(30.seconds) { started.await() }

            // One transaction, so nobody sees the repository turned off.
            db.write {
                it.catalog.setRepositoryEnabled(id, false)
                it.catalog.setRepositoryEnabled(id, true)
            }
            repositories.choose { it.copy(languages = setOf("en")) }

            withTimeout(30.seconds) { stopped.await() }
            until { it.of(name) == null && it.of(other) == null }
            assertEquals(ActivationRecord(), record(name))
        }
    }

    @Test
    fun refreshingTheRepositoryLetsTheTrialFinish() = libraryTest { path ->
        app(path) {
            val id = addRepository(index)
            val started = CompletableDeferred<Unit>()
            val answer = CompletableDeferred<TrialReport>()
            trial.answer = {
                started.complete(Unit)
                answer.await()
            }
            extensions.install(id, name)
            extensions.answer(name, status(name) { it.question != null && it.step == null }.question!!, allow = true)
            withTimeout(30.seconds) { started.await() }
            extensions.install(id, other)
            status(other) { it.question != null && it.step == null }
            refresh(id)
            // The question is gone, so the refresh was noticed.
            until { it.of(other) == null }
            answer.complete(started())
            assertEquals(version(id, 20), status(name) { it.step == null }.active)
        }
    }

    @Test
    fun aTrialThatCouldNotBeClearedBlocksNoLaterOne() = libraryTest { path ->
        app(path) {
            val id = addRepository(index)
            db.write { it.activation.startProbe(version(id, 19), snapshot = 1) }
            install(id, name)
            assertEquals(ActivationRecord(active = version(id, 20)), record(name))
        }
    }

    @Test
    fun whatTheStartFoundIsShownEvenWhenTheLibraryCannotBeReadAgain() = libraryTest { path ->
        var id = RepositoryId("none")
        app(path) {
            id = addRepository(index)
            install(id, name)
        }
        withLibrary(path) { db ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val opened = AtomicInteger()
            val once = suspend { if (opened.getAndIncrement() == 0) db else error("unreadable") }
            val extensions = ExtensionController(once, MutableStateFlow(RepositoriesState()), scope, PackageFiles.android(directory, 1_000), RepositoryFetcher(Network()), inspector, Trial())
            val state = withTimeout(30.seconds) { extensions.state.first { it.loaded } }
            assertEquals(listOf(ExtensionStatus(name, active = version(id, 20))), state.extensions)
            extensions.close()
            scope.cancel()
        }
    }

    @Test
    fun theActiveVersionFollowsItsRepository() = libraryTest { path ->
        app(path) {
            val id = addRepository(index)
            install(id, name)
            repositories.setEnabled(id, false)
            assertEquals(version(id, 20), status(name) { it.standing == Standing.TurnedOff }.active)
            repositories.setEnabled(id, true)
            status(name) { it.standing == Standing.Usable }
            repositories.remove(id)
            assertEquals(version(null, 20), status(name) { it.standing == Standing.Revoked }.active)

            // Another repository with the same address is another one, so its first version asks again.
            val again = addRepository(index)
            extensions.install(again, name)
            assertEquals(version(again, 20), assertIs<ExtensionQuestion.Approve>(status(name) { it.question != null && it.step == null }.question).request)
        }
    }

    @Test
    fun aCancelledTrialIsOverEvenWhenItsAnswerArrivesLate() = libraryTest { path ->
        app(path) {
            val id = addRepository(index)
            install(id, name)
            network.listed = 21
            refresh(id)
            val started = CompletableDeferred<Unit>()
            val answer = CompletableDeferred<TrialReport>()
            trial.answer = {
                started.complete(Unit)
                withContext(NonCancellable) { answer.await() }
            }
            extensions.install(id, name)
            withTimeout(30.seconds) { started.await() }
            extensions.cancel(name)
            answer.complete(started())

            assertEquals(ExtensionStatus(name, active = version(id, 20), sources = listOf(sourceOf())), status(name) { it.step == null })
            assertEquals(ActivationRecord(active = version(id, 20)), record(name))
        }
    }

    @Test
    fun aTrialThatDidNotFinishCountsAsFailedAndIsNotRepeated() = libraryTest { path ->
        var id = RepositoryId("none")
        app(path) {
            id = addRepository(index)
            install(id, name)
            PackageFiles.android(directory, 1_000).add { bytes(21).inputStream() }
            db.write { it.activation.startProbe(version(id, 21), snapshot = 1) }
        }
        val trial = Trial()
        app(path, trial = trial) {
            assertEquals(ExtensionStatus(name, active = version(id, 20), problem = ExtensionProblem.Interrupted(21)), extensions.state.value.of(name))
            assertEquals(ActivationRecord(active = version(id, 20)), record(name))
            assertEquals(setOf(fileOf(20)), fileNames())
        }
        app(path, trial = trial) { assertEquals(ExtensionStatus(name, active = version(id, 20)), extensions.state.value.of(name)) }
        assertEquals(emptyList(), trial.runs.toList())
    }

    @Test
    fun aDamagedVersionGivesWayToTheOneBeforeItAndCanBeInstalledAgain() = libraryTest { path ->
        var id = RepositoryId("none")
        fun damage(code: Long) = directory.resolve(fileOf(code)).toFile().run {
            setWritable(true)
            writeText("damaged")
        }
        app(path) {
            id = addRepository(index)
            install(id, name)
            network.listed = 21
            refresh(id)
            install(id, name)
        }
        damage(21)
        app(path, Network().apply { listed = 21 }) {
            assertEquals(ExtensionStatus(name, active = version(id, 20), problem = ExtensionProblem.Restored(21)), extensions.state.value.of(name))
            assertEquals(setOf(fileOf(20)), fileNames())
        }
        damage(20)
        app(path, Network().apply { listed = 21 }) {
            assertEquals(ExtensionStatus(name, active = version(id, 20), standing = Standing.Damaged), extensions.state.value.of(name))
            extensions.install(id, name)
            status(name) { it.active == version(id, 21) && it.standing == Standing.Usable && it.step == null }
        }
    }

    @Test
    fun onlyTheUsableActiveVersionsCheckedFileIsHandedOut() = libraryTest { path ->
        app(path) {
            val id = addRepository(index)
            assertNull(extensions.code(name, digest(bytes(20))))
            install(id, name)

            val code = assertNotNull(extensions.code(name, digest(bytes(20))))
            assertEquals(directory.resolve(fileOf(20)), code.code.file)
            assertEquals(listOf("$name.Main"), code.code.entryClasses)
            assertFalse(code.usesRuntime)
            assertNull(extensions.code(name, digest(bytes(21))))

            repositories.setEnabled(id, false)
            status(name) { it.standing != Standing.Usable }
            assertNull(extensions.code(name, digest(bytes(20))))
            repositories.setEnabled(id, true)
            status(name) { it.standing == Standing.Usable }

            directory.resolve(fileOf(20)).toFile().run {
                setWritable(true)
                writeText("damaged")
            }
            assertNull(extensions.code(name, digest(bytes(20))))
            assertEquals(Standing.Damaged, status(name) { it.standing != Standing.Usable }.standing)
        }
    }

    @Test
    fun reinstallingTheSameDamagedVersionRepairsIt() = libraryTest { path ->
        var id = RepositoryId("none")
        app(path) {
            id = addRepository(index)
            install(id, name)
        }
        assertTrue(directory.resolve(fileOf(20)).toFile().delete())
        app(path) {
            assertEquals(Standing.Damaged, extensions.state.value.of(name)?.standing)
            extensions.install(id, name)
            status(name) { it.standing == Standing.Usable && it.step == null }
            assertEquals(ActivationRecord(active = version(id, 20)), record(name))
        }
        assertTrue(directory.resolve(fileOf(20)).toFile().delete())
        // The file is whole again however its trial ends.
        app(path, trial = Trial().apply { answer = { TrialReport(TrialOutcome.Died) } }) {
            extensions.install(id, name)
            val status = status(name) { it.step == null && it.problem != null }
            assertEquals(ExtensionStatus(name, active = version(id, 20), problem = ExtensionProblem.TrialFailed(20, TrialOutcome.Died)), status)
        }
    }

    @Test
    fun removingForgetsEveryVersionAndStopsATrial() = libraryTest { path ->
        app(path) {
            val id = addRepository(index)
            install(id, name)
            network.listed = 21
            refresh(id)
            val started = CompletableDeferred<Unit>()
            trial.answer = {
                started.complete(Unit)
                awaitCancellation()
            }
            extensions.install(id, name)
            withTimeout(30.seconds) { started.await() }

            extensions.remove(name)

            until { it.of(name) == null }
            assertEquals(ActivationRecord(), record(name))
            assertNotNull(db.read { it.catalog.repository(id) })
        }
        app(path) { assertEquals(emptySet(), fileNames()) }
    }

    @Test
    fun aStalledPackageHoldsUpNoOther() = libraryTest { path ->
        val network = Network().apply { stalled = name }
        app(path, network) {
            val id = addRepository(index)
            extensions.install(id, name)
            status(name) { it.step == ExtensionStep.Downloading }
            install(id, other)
            assertEquals(20, extensions.state.value.of(other)?.active?.versionCode)
            assertEquals(ExtensionStep.Downloading, extensions.state.value.of(name)?.step)
            extensions.cancel(name)
            until { it.of(name) == null }
        }
    }

    @Test
    fun aVersionWhoseSourcesDifferFromItsListingDoesNotBecomeActive() = libraryTest { path ->
        app(path) {
            val id = addRepository(index)
            install(id, name)
            network.listed = 21
            refresh(id)
            val another = ProvidedSource(SourceId(sourceOf().id.value + 1), "Source", "en")
            trial.answer = { TrialReport(TrialOutcome.Started(listOf(another))) }
            extensions.install(id, name)

            val problem = ExtensionProblem.SourcesDiffer(21, listOf(SourceDifference.NotProvided(sourceOf().id), SourceDifference.NotListed(another.id)))
            val status = status(name) { it.step == null && it.problem != null }
            assertEquals(ExtensionStatus(name, active = version(id, 20), problem = problem, sources = listOf(sourceOf())), status)
            assertEquals(ActivationRecord(active = version(id, 20)), record(name))
        }
    }

    @Test
    fun theRuntimeIsInstalledOnItsOwnApprovalAndOnlyWhenItOffersModules() = libraryTest { path ->
        app(path) {
            val id = addRepository(runtimeIndex)
            trial.answer = { TrialReport(TrialOutcome.Started()) }
            extensions.install(id, RuntimePackage.NAME)
            val question = assertIs<ExtensionQuestion.Approve>(status(RuntimePackage.NAME) { it.question != null && it.step == null }.question)
            assertEquals(version(id, 1, RuntimePackage.NAME), question.request)
            extensions.answer(RuntimePackage.NAME, question, allow = true)
            assertEquals(ExtensionStatus(RuntimePackage.NAME, problem = ExtensionProblem.NoModules(1)), status(RuntimePackage.NAME) { it.step == null && it.problem != null })

            trial.answer = { TrialReport(TrialOutcome.Started(), modules = listOf(images)) }
            install(id, RuntimePackage.NAME)
            // Its listing names a source it does not have.
            val installed = ExtensionStatus(RuntimePackage.NAME, active = version(id, 1, RuntimePackage.NAME), sources = emptyList(), modules = listOf(images))
            assertEquals(installed, extensions.state.value.of(RuntimePackage.NAME))
        }
    }

    @Test
    fun anExtensionShowsWhatItFindsOfTheRuntimeAndCanBeCheckedAgain() = libraryTest { path ->
        app(path) {
            val id = addRepository(index)
            install(id, dependent)
            assertEquals(RuntimeStatus.Missing(emptyList()), extensions.state.value.of(dependent)?.runtime)
            val runtimeId = addRepository(runtimeIndex)
            status(dependent) { it.runtime == RuntimeStatus.Missing(listOf(RuntimeOffer(runtimeId, "Runtime repository"))) }

            install(runtimeId, RuntimePackage.NAME)
            assertEquals(RuntimeStatus.NotTried, status(dependent) { it.runtime !is RuntimeStatus.Missing }.runtime)
            assertNull(extensions.state.value.of(RuntimePackage.NAME)?.runtime)

            trial.runs.clear()
            extensions.check(dependent)
            assertEquals(RuntimeStatus.Ready(listOf(images)), status(dependent) { it.step == null && it.runtime != RuntimeStatus.NotTried }.runtime)
            assertEquals(listOf("$dependent 20 $dependent.Main with ${RuntimePackage.NAME} 1 ${RuntimePackage.NAME}.Main"), trial.runs.toList())
            assertEquals(ActivationRecord(active = version(id, 20, dependent)), record(dependent))

            // What was found of one version of the Runtime says nothing about another.
            network.runtimeListed = 2
            refresh(runtimeId)
            extensions.install(runtimeId, RuntimePackage.NAME)
            status(RuntimePackage.NAME) { it.active?.versionCode == 2L && it.step == null }
            status(dependent) { it.runtime == RuntimeStatus.NotTried }
        }
        app(path) {
            assertEquals(RuntimeStatus.NotTried, extensions.state.value.of(dependent)?.runtime)
            assertNull(extensions.state.value.of(dependent)?.sources)
        }
    }

    @Test
    fun anExtensionThatDoesNotUseTheRuntimeNeverRunsWithIt() = libraryTest { path ->
        app(path) {
            install(addRepository(runtimeIndex), RuntimePackage.NAME)
            trial.runs.clear()
            install(addRepository(index), name)
            assertEquals(listOf("$name 20 $name.Main"), trial.runs.toList())
            assertNull(extensions.state.value.of(name)?.runtime)
        }
    }

    @Test
    fun aRuntimeThatMayNotBeUsedRunsNowhereAndEndsWhatUsesIt() = libraryTest { path ->
        app(path) {
            val runtimeId = addRepository(runtimeIndex)
            val id = addRepository(index)
            install(runtimeId, RuntimePackage.NAME)
            install(id, dependent)
            val working = trial.answer
            val ends = listOf<Pair<() -> Unit, RuntimeStatus>>(
                { repositories.setEnabled(runtimeId, false) } to RuntimeStatus.Unusable(Standing.TurnedOff),
                { extensions.remove(RuntimePackage.NAME) } to RuntimeStatus.Missing(listOf(RuntimeOffer(runtimeId, "Runtime repository"))),
            )
            for ((end, expected) in ends) {
                val started = CompletableDeferred<Unit>()
                val stopped = CompletableDeferred<Unit>()
                trial.answer = {
                    started.complete(Unit)
                    try {
                        awaitCancellation()
                    } finally {
                        stopped.complete(Unit)
                    }
                }
                extensions.check(dependent)
                withTimeout(30.seconds) { started.await() }
                end()
                withTimeout(30.seconds) { stopped.await() }
                val status = status(dependent) { it.step == null && it.runtime == expected }
                assertEquals(version(id, 20, dependent), status.active)

                trial.answer = working
                trial.runs.clear()
                extensions.check(dependent)
                withTimeout(30.seconds) { extensions.state.first { trial.runs.isNotEmpty() && it.of(dependent)?.step == null } }
                assertEquals(listOf("$dependent 20 $dependent.Main"), trial.runs.toList())
                repositories.setEnabled(runtimeId, true)
                status(dependent) { (it.runtime as? RuntimeStatus.Unusable) == null }
            }
        }
    }

    @Test
    fun aFailingRuntimeIsNamedAndLeavesBothVersionsInPlace() = libraryTest { path ->
        app(path) {
            val runtimeId = addRepository(runtimeIndex)
            val id = addRepository(index)
            install(runtimeId, RuntimePackage.NAME)
            val working = trial.answer
            val outcome = TrialOutcome.RuntimeFailed(TrialOutcome.Died)
            trial.answer = { TrialReport(outcome) }
            install(id, dependent)
            // Without an installed version, there is nothing to check again.
            assertEquals(ExtensionStatus(dependent, problem = ExtensionProblem.TrialFailed(20, outcome)), extensions.state.value.of(dependent))

            trial.answer = working
            extensions.install(id, dependent)
            extensions.answer(dependent, status(dependent) { it.question != null && it.step == null }.question!!, allow = true)
            status(dependent) { it.active != null && it.step == null }
            trial.answer = { TrialReport(outcome) }
            extensions.check(dependent)
            val status = status(dependent) { it.step == null && it.problem != null }
            assertEquals(ExtensionProblem.TrialFailed(20, outcome), status.problem)
            assertEquals(version(id, 20, dependent), status.active)
            assertEquals(RuntimeStatus.NotTried, status.runtime)
            assertEquals(ActivationRecord(active = version(runtimeId, 1, RuntimePackage.NAME)), record(RuntimePackage.NAME))
        }
    }

    @Test
    fun aCheckThatDidNotFinishKeepsTheVersionActive() = libraryTest { path ->
        var id = RepositoryId("none")
        app(path) {
            id = addRepository(index)
            install(id, name)
            val recorded = CompletableDeferred<ActivationRecord>()
            trial.answer = {
                recorded.complete(record(name))
                TrialReport(TrialOutcome.Died)
            }
            extensions.check(name)
            assertEquals(ActivationRecord(active = version(id, 20), probing = version(id, 20)), withTimeout(30.seconds) { recorded.await() })
            assertEquals(ExtensionProblem.TrialFailed(20, TrialOutcome.Died), status(name) { it.step == null && it.problem != null }.problem)
            assertEquals(ActivationRecord(active = version(id, 20)), record(name))
            db.write { it.activation.startProbe(version(id, 20), snapshot = 1) }
        }
        app(path) {
            assertEquals(ExtensionStatus(name, active = version(id, 20), problem = ExtensionProblem.Interrupted(20)), extensions.state.value.of(name))
            // A later listing says nothing about the version in use.
            network.listed = 21
            refresh(id)
            val kept = ProvidedSource(SourceId(5), "Earlier", "en")
            trial.answer = { TrialReport(TrialOutcome.Started(listOf(kept))) }
            extensions.check(name)
            assertEquals(ExtensionStatus(name, active = version(id, 20), sources = listOf(kept)), status(name) { it.step == null && it.sources != null })
        }
    }

    @Test
    fun anExtensionThatStallsCanBeStoppedAndHoldsUpNoOtherAfterwards() = libraryTest { path ->
        app(path) {
            val id = addRepository(index)
            install(id, name)
            val working = trial.answer
            val started = CompletableDeferred<Unit>()
            trial.answer = { ran ->
                if (ran.startsWith(name)) {
                    started.complete(Unit)
                    awaitCancellation()
                }
                working(ran)
            }
            extensions.check(name)
            withTimeout(30.seconds) { started.await() }
            extensions.cancel(name)
            install(id, other)
            assertEquals(listOf(sourceOf(other)), extensions.state.value.of(other)?.sources)
            assertEquals(ExtensionStatus(name, active = version(id, 20), sources = listOf(sourceOf())), status(name) { it.step == null })
        }
    }

    @Test
    fun nothingBecomesActiveWhenTheUseOfItsRuntimeEndedMeanwhile() = libraryTest { path ->
        app(path) {
            val runtimeId = addRepository(runtimeIndex)
            val id = addRepository(index)
            install(runtimeId, RuntimePackage.NAME)
            val working = trial.answer
            val ends = listOf<suspend () -> Unit>(
                {
                    // On again before anybody could see it turned off.
                    db.write {
                        it.catalog.setRepositoryEnabled(runtimeId, false)
                        it.catalog.setRepositoryEnabled(runtimeId, true)
                    }
                },
                { db.write { it.catalog.setRepositoryEnabled(runtimeId, false) } },
            )
            for (end in ends) {
                trial.answer = { ran -> working(ran).also { end() } }
                install(id, dependent)
                assertEquals(ActivationRecord(), record(dependent))
                assertNull(extensions.state.value.of(dependent)?.active)
            }
            assertEquals(ActivationRecord(active = version(runtimeId, 1, RuntimePackage.NAME)), record(RuntimePackage.NAME))
        }
    }

    @Test
    fun turningTheRepositoryOfTheRuntimeOffAndOnAtOnceStopsWhatUsesIt() = libraryTest { path ->
        app(path) {
            val runtimeId = addRepository(runtimeIndex)
            val id = addRepository(index)
            install(runtimeId, RuntimePackage.NAME)
            install(id, dependent)
            val started = CompletableDeferred<Unit>()
            val stopped = CompletableDeferred<Unit>()
            trial.answer = {
                started.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    stopped.complete(Unit)
                }
            }
            extensions.check(dependent)
            withTimeout(30.seconds) { started.await() }
            db.write {
                it.catalog.setRepositoryEnabled(runtimeId, false)
                it.catalog.setRepositoryEnabled(runtimeId, true)
            }
            repositories.choose { it.copy(languages = setOf("en")) }
            withTimeout(30.seconds) { stopped.await() }
            assertEquals(version(id, 20, dependent), status(dependent) { it.step == null }.active)
        }
    }

    @Test
    fun aCheckWhoseRecordEndedMeanwhileShowsNothing() = libraryTest { path ->
        var id = RepositoryId("none")
        app(path) {
            id = addRepository(index)
            install(id, name)
        }
        app(path) {
            trial.answer = {
                db.write { writer ->
                    writer.catalog.setRepositoryEnabled(id, false)
                    writer.catalog.setRepositoryEnabled(id, true)
                }
                started()
            }
            extensions.check(name)
            withTimeout(30.seconds) { extensions.state.first { trial.runs.isNotEmpty() && it.of(name)?.step == null } }
            val status = extensions.state.value.of(name)
            assertNull(status?.sources)
            assertEquals(version(id, 20), status?.active)
        }
    }

    @Test
    fun anInstalledFileThatCannotBeReadDisablesNoOtherExtension() = libraryTest { path ->
        app(path) {
            val id = addRepository(index)
            install(id, name)
            install(id, other)
        }
        unreadable = name
        app(path) {
            assertEquals(true, extensions.state.value.available)
            extensions.check(other)
            assertEquals(listOf(sourceOf(other)), status(other) { it.step == null && it.sources != null }.sources)
        }
    }

    @Test
    fun whatAnExtensionLacksOfTheRuntimeIsShownAlsoWhenItFailsBecauseOfThat() = libraryTest { path ->
        app(path) {
            val runtimeId = addRepository(runtimeIndex)
            val id = addRepository(index)
            install(runtimeId, RuntimePackage.NAME)
            install(id, dependent)
            val lookups = listOf(ModuleLookup("images", ModuleAnswer.TooOld))
            val lacking = RuntimeStatus.Lacking(listOf(ModuleGap("images", 2, ModuleAnswer.TooOld)))
            val another = TrialOutcome.Started(listOf(sourceOf(other)))
            for (outcome in listOf(TrialOutcome.Failed("Update the Runtime"), another)) {
                trial.answer = { TrialReport(outcome, listOf(images), lookups) }
                extensions.check(dependent)
                val status = status(dependent) { it.step == null && it.problem != null }
                assertEquals(lacking, status.runtime)
                assertEquals(version(id, 20, dependent), status.active)
                extensions.cancel(dependent)
                status(dependent) { it.problem == null }
            }
            // The same for a version that is not installed.
            extensions.remove(dependent)
            until { it.of(dependent) == null }
            install(id, dependent)
            assertEquals(lacking, status(dependent) { it.step == null && it.problem != null }.runtime)
        }
    }

    @Test
    fun theRuntimeIsRecordedAsRunningButNotBlamedForAnInterruptedExtension() = libraryTest { path ->
        var id = RepositoryId("none")
        var runtimeId = RepositoryId("none")
        app(path) {
            runtimeId = addRepository(runtimeIndex)
            id = addRepository(index)
            install(runtimeId, RuntimePackage.NAME)
            val recorded = CompletableDeferred<PackageApproval?>()
            val working = trial.answer
            trial.answer = { ran ->
                recorded.complete(record(RuntimePackage.NAME).probing)
                working(ran)
            }
            install(id, dependent)
            assertEquals(version(runtimeId, 1, RuntimePackage.NAME), withTimeout(30.seconds) { recorded.await() })
            assertEquals(ActivationRecord(active = version(runtimeId, 1, RuntimePackage.NAME)), record(RuntimePackage.NAME))
            db.write {
                it.activation.startProbe(version(id, 20, dependent), snapshot = 1)
                it.activation.startProbe(version(runtimeId, 1, RuntimePackage.NAME), snapshot = 1)
            }
        }
        app(path) {
            assertEquals(ExtensionProblem.Interrupted(20), extensions.state.value.of(dependent)?.problem)
            assertEquals(ExtensionStatus(RuntimePackage.NAME, active = version(runtimeId, 1, RuntimePackage.NAME)), extensions.state.value.of(RuntimePackage.NAME))
        }
    }

    @Test
    fun anActivationEndsTheTrialOfTheRuntimeInTheSameTransaction() = libraryTest { path ->
        val driver = CommitWatchingDriver()
        app(path, driver = driver) {
            val runtimeId = addRepository(runtimeIndex)
            val id = addRepository(index)
            install(runtimeId, RuntimePackage.NAME)
            val activated = ConcurrentLinkedQueue<ActivationRecord>()
            driver.committed = { connection ->
                val stored = SqlActivationReader(connection, PackageFormat.Apk) {}
                if (stored.record(dependent).active != null) activated += stored.record(RuntimePackage.NAME)
            }
            install(id, dependent)
            assertEquals(ActivationRecord(active = version(runtimeId, 1, RuntimePackage.NAME)), activated.first())
        }
    }

    @Test
    fun aCheckNeverRunsAVersionThatWasReplacedUnseen() = libraryTest { path ->
        val driver = CommitWatchingDriver()
        app(path, driver = driver) {
            val id = addRepository(index)
            install(id, name)
            network.listed = 21
            refresh(id)
            driver.committed = { connection -> if (SqlActivationReader(connection, PackageFormat.Apk) {}.record(name).active == version(id, 21)) driver.refusesReads = true }
            extensions.install(id, name)
            val runs = listOf("$name 20 $name.Main", "$name 21 $name.Main")
            withTimeout(30.seconds) { extensions.state.first { trial.runs.toList() == runs && it.of(name)?.step == null } }
            assertEquals(version(id, 20), extensions.state.value.of(name)?.active)

            driver.committed = {}
            driver.refusesReads = false
            extensions.check(name)

            status(name) { it.active == version(id, 21) && it.step == null }
            assertEquals(runs, trial.runs.toList())
        }
    }

    /** Calls [committed] right after each commit, before anything else can use the library. */
    private class CommitWatchingDriver : SQLiteDriver {
        @Volatile
        var committed: (SQLiteConnection) -> Unit = {}

        @Volatile
        var refusesReads = false

        override fun open(fileName: String): SQLiteConnection {
            val connection = BundledSQLiteDriver().open(fileName)
            return object : SQLiteConnection by connection {
                override fun prepare(sql: String): SQLiteStatement {
                    if (refusesReads && sql == "BEGIN DEFERRED") throw IOException("refused")
                    val statement = connection.prepare(sql)
                    if (sql != "COMMIT") return statement
                    return object : SQLiteStatement by statement {
                        override fun step(): Boolean = statement.step().also { committed(connection) }
                    }
                }
            }
        }
    }

    @Test
    fun versionsWhoseFilesCannotBeReadNowAreKeptAndUsedAgainLater() = libraryTest { path ->
        var id = RepositoryId("none")
        app(path) {
            id = addRepository(index)
            install(id, name)
            network.listed = 21
            refresh(id)
            install(id, name)
            install(id, other)
        }
        val record = ActivationRecord(active = version(id, 21), lastGood = version(id, 20))
        val active = directory.resolve(fileOf(21))
        // One file that cannot be opened, and then a directory that does not tell what is in it. Windows takes neither right away.
        val rights = listOf<(Boolean) -> Boolean>({ active.toFile().setReadable(it) }, { directory.toFile().setExecutable(it) })
        for (allow in rights) {
            if (!allow(false)) continue
            app(path) {
                assertEquals(ExtensionStatus(name, active = version(id, 21), standing = Standing.Unreadable), extensions.state.value.of(name))
                assertEquals(if (allow === rights[0]) Standing.Usable else Standing.Unreadable, extensions.state.value.of(other)?.standing)
                assertEquals(record, record(name))
            }
            assertTrue(allow(true))
            assertContentEquals(bytes(21), Files.readAllBytes(active))
            assertContentEquals(bytes(20), Files.readAllBytes(directory.resolve(fileOf(20))))
            app(path) {
                assertEquals(ExtensionStatus(name, active = version(id, 21)), extensions.state.value.of(name))
                assertEquals(record, record(name))
            }
        }
        // A file that is known to be missing does give way to the version before it.
        active.toFile().setWritable(true)
        Files.delete(active)
        app(path) {
            assertEquals(ExtensionStatus(name, active = version(id, 20), problem = ExtensionProblem.Restored(21)), extensions.state.value.of(name))
            assertEquals(ActivationRecord(active = version(id, 20)), record(name))
        }
    }

    @Test
    fun anUnreadableEarlierVersionDoesNotReplaceADamagedOne() = libraryTest { path ->
        var id = RepositoryId("none")
        app(path) {
            id = addRepository(index)
            install(id, name)
            network.listed = 21
            refresh(id)
            install(id, name)
        }
        directory.resolve(fileOf(21)).toFile().run {
            setWritable(true)
            writeText("damaged")
        }
        val earlier = directory.resolve(fileOf(20)).toFile()
        if (!earlier.setReadable(false)) return@libraryTest
        app(path) {
            assertEquals(ExtensionStatus(name, active = version(id, 21), standing = Standing.Damaged), extensions.state.value.of(name))
            assertEquals(ActivationRecord(active = version(id, 21), lastGood = version(id, 20)), record(name))
        }
        assertTrue(earlier.setReadable(true))
        assertContentEquals(bytes(20), Files.readAllBytes(earlier.toPath()))
        app(path) { assertEquals(ExtensionStatus(name, active = version(id, 20), problem = ExtensionProblem.Restored(21)), extensions.state.value.of(name)) }
    }

    private fun damage(packageName: String, code: Long) = directory.resolve("${digest(bytes(code, packageName))}.apk").toFile().run {
        assertTrue(setWritable(true))
        writeText("damaged")
    }

    @Test
    fun reinstallingTheOnlyVersionOfTheRuntimeRepairsItForWhatUsesIt() = libraryTest { path ->
        val runtime = RuntimePackage.NAME
        var id = RepositoryId("none")
        var runtimeId = RepositoryId("none")
        app(path) {
            runtimeId = addRepository(runtimeIndex)
            id = addRepository(index)
            install(runtimeId, runtime)
            install(id, dependent)
        }
        damage(runtime, 1)
        app(path) {
            assertEquals(ExtensionStatus(runtime, active = version(runtimeId, 1, runtime), standing = Standing.Damaged), extensions.state.value.of(runtime))
            val waiting = extensions.state.value.of(dependent)
            assertEquals(ExtensionStatus(dependent, active = version(id, 20, dependent), runtime = RuntimeStatus.Unusable(Standing.Damaged), activeUsesRuntime = true), waiting)
            extensions.check(dependent)
            status(dependent) { it.step == null && it.sources != null }
            assertEquals(listOf("$dependent 20 $dependent.Main"), trial.runs.toList())

            install(runtimeId, runtime)

            assertEquals(Standing.Usable, extensions.state.value.of(runtime)?.standing)
            assertEquals(ActivationRecord(active = version(runtimeId, 1, runtime)), record(runtime))
            assertEquals(RuntimeStatus.NotTried, extensions.state.value.of(dependent)?.runtime)
            extensions.check(dependent)
            assertEquals(RuntimeStatus.Ready(listOf(images)), status(dependent) { it.step == null && it.runtime != RuntimeStatus.NotTried }.runtime)
            assertEquals("$dependent 20 $dependent.Main with $runtime 1 $runtime.Main", trial.runs.last())
        }
    }

    @Test
    fun aDamagedRuntimeGivesWayToTheOneBeforeItWhichIsTriedAgainWithWhatUsesIt() = libraryTest { path ->
        val runtime = RuntimePackage.NAME
        var id = RepositoryId("none")
        var runtimeId = RepositoryId("none")
        app(path) {
            runtimeId = addRepository(runtimeIndex)
            id = addRepository(index)
            install(runtimeId, runtime)
            network.runtimeListed = 2
            refresh(runtimeId)
            install(runtimeId, runtime)
            install(id, dependent)
            assertEquals(ActivationRecord(active = version(runtimeId, 2, runtime), lastGood = version(runtimeId, 1, runtime)), record(runtime))
        }
        damage(runtime, 2)
        app(path) {
            assertEquals(ExtensionStatus(runtime, active = version(runtimeId, 1, runtime), problem = ExtensionProblem.Restored(2)), extensions.state.value.of(runtime))
            assertEquals(ExtensionStatus(dependent, active = version(id, 20, dependent), runtime = RuntimeStatus.NotTried, activeUsesRuntime = true), extensions.state.value.of(dependent))
            extensions.check(dependent)
            status(dependent) { it.step == null && it.sources != null }
            assertEquals(listOf("$dependent 20 $dependent.Main with $runtime 1 $runtime.Main"), trial.runs.toList())
        }
    }

    @Test
    fun anInterruptedUpdateOfTheRuntimeLeavesTheOneInUse() = libraryTest { path ->
        val runtime = RuntimePackage.NAME
        var runtimeId = RepositoryId("none")
        app(path) {
            runtimeId = addRepository(runtimeIndex)
            install(runtimeId, runtime)
            install(addRepository(index), dependent)
            PackageFiles.android(directory, 1_000).add { bytes(2, runtime).inputStream() }
            db.write { it.activation.startProbe(version(runtimeId, 2, runtime), snapshot = 1) }
        }
        app(path) {
            assertEquals(ExtensionStatus(runtime, active = version(runtimeId, 1, runtime), problem = ExtensionProblem.Interrupted(2)), extensions.state.value.of(runtime))
            assertEquals(ActivationRecord(active = version(runtimeId, 1, runtime)), record(runtime))
            assertEquals(emptyList(), trial.runs.toList())
            extensions.check(dependent)
            status(dependent) { it.step == null && it.sources != null }
            assertEquals(listOf("$dependent 20 $dependent.Main with $runtime 1 $runtime.Main"), trial.runs.toList())
        }
    }

    @Test
    fun aRuntimeThatCannotBeReadForAMomentIsNotDamaged() = libraryTest { path ->
        val runtime = RuntimePackage.NAME
        app(path) {
            val runtimeId = addRepository(runtimeIndex)
            install(runtimeId, runtime)
            install(addRepository(index), dependent)
            trial.runs.clear()
            unreadable = runtime
            extensions.check(dependent)
            status(dependent) { it.step == null && it.problem != null }
            assertEquals(Standing.Usable, extensions.state.value.of(runtime)?.standing)
            assertEquals(ActivationRecord(active = version(runtimeId, 1, runtime)), record(runtime))
            assertEquals(emptyList(), trial.runs.toList())

            unreadable = null
            extensions.check(dependent)
            status(dependent) { it.step == null && it.problem == null }
            assertEquals(listOf("$dependent 20 $dependent.Main with $runtime 1 $runtime.Main"), trial.runs.toList())
        }
    }

    @Test
    fun aCheckThatCannotReadAFileDoesNotSayThatTheLibraryFailed() = libraryTest { path ->
        app(path) {
            install(addRepository(runtimeIndex), RuntimePackage.NAME)
            install(addRepository(index), dependent)
            for (packageName in listOf(dependent, RuntimePackage.NAME)) {
                unreadable = packageName
                extensions.check(dependent)
                val status = status(dependent) { it.step == null && it.problem != null }
                assertEquals(ExtensionProblem.NotRead(packageName), status.problem)
                assertEquals(Standing.Usable, status.standing)
                unreadable = null
            }
        }
    }

    @Test
    fun anInstallationThatCannotReadTheStoredFileDoesNotSayThatTheLibraryFailed() = libraryTest { path ->
        app(path) {
            val id = addRepository(index)
            install(id, name)
            unreadable = name
            extensions.install(id, name)
            val status = status(name) { it.step == null && it.problem != null }
            assertEquals(ExtensionProblem.NotRead(name), status.problem)
            assertEquals(Standing.Usable, status.standing)
            assertEquals(version(id, 20), status.active)

            unreadable = null
            extensions.install(id, name)
            assertNull(status(name) { it.step == null && it.problem == null }.problem)
        }
    }

    @Test
    fun turningTheRepositoryOffAndEndingDuringATrialBlamesNoRuntime() = libraryTest { path ->
        var runtimeId = RepositoryId("none")
        val ended = "$path-ended"
        app(path) {
            runtimeId = addRepository(runtimeIndex)
            val id = addRepository(index)
            install(runtimeId, RuntimePackage.NAME)
            val stored = CompletableDeferred<ActivationRecord>()
            trial.answer = {
                withContext(NonCancellable) {
                    repositories.setEnabled(id, false)
                    withTimeout(30.seconds) { repositories.state.first { state -> state.repositories.single { it.id == id }.enabled.not() } }
                    // What a start finds when Renkan ends right here.
                    db.read { reader ->
                        listOf("", "-wal").map { Path.of(path + it) to Path.of(ended + it) }.filter { Files.exists(it.first) }.forEach { Files.copy(it.first, it.second) }
                        stored.complete(reader.activation.record(RuntimePackage.NAME))
                    }
                }
                awaitCancellation()
            }
            extensions.install(id, dependent)
            extensions.answer(dependent, status(dependent) { it.question != null && it.step == null }.question!!, allow = true)
            assertEquals(version(runtimeId, 1, RuntimePackage.NAME), withTimeout(30.seconds) { stored.await() }.probing)
        }
        app(ended) {
            assertEquals(ExtensionStatus(RuntimePackage.NAME, active = version(runtimeId, 1, RuntimePackage.NAME)), extensions.state.value.of(RuntimePackage.NAME))
            assertEquals(ActivationRecord(active = version(runtimeId, 1, RuntimePackage.NAME)), record(RuntimePackage.NAME))
        }
    }

    private suspend fun App.update(id: RepositoryId, code: Long) {
        network.listed = code
        refresh(id)
        install(id, name)
    }

    @Test
    fun theActiveVersionsUseOfTheRuntimeIsKnownOnAnUpdateAndARestart() = libraryTest { path ->
        var id = RepositoryId("none")
        runtimeVersions += name to 21L
        app(path) {
            id = addRepository(index)
            install(id, name)
            assertFalse(extensions.state.value.of(name)!!.activeUsesRuntime)
            update(id, 21)
            assertEquals(version(id, 21) to true, extensions.state.value.of(name)!!.let { it.active to it.activeUsesRuntime })
        }
        app(path) {
            assertEquals(version(id, 21) to true, extensions.state.value.of(name)!!.let { it.active to it.activeUsesRuntime })
            assertEquals(emptyList(), trial.runs.toList())
            update(id, 22)
            assertEquals(version(id, 22) to false, extensions.state.value.of(name)!!.let { it.active to it.activeUsesRuntime })
        }
    }

    @Test
    fun aRejectedUpdateSaysNothingAboutTheActiveVersionsUseOfTheRuntime() = libraryTest { path ->
        app(path) {
            val id = addRepository(index)
            val works = trial.answer
            for ((active, rejected, uses) in listOf(Triple(20L, 21L, false), Triple(22L, 23L, true))) {
                runtimeVersions += name to if (uses) active else rejected
                trial.answer = works
                update(id, active)
                trial.answer = { TrialReport(TrialOutcome.Failed("no")) }
                update(id, rejected)
                val status = status(name) { it.problem != null }
                assertEquals(version(id, active), status.active)
                assertEquals(uses, status.activeUsesRuntime)
                // What was tried last is the other way round.
                assertEquals(uses, status.runtime == null)
            }
        }
    }

    @Test
    fun goingBackToAVersionWithoutTheRuntimeIsKnown() = libraryTest { path ->
        var id = RepositoryId("none")
        runtimeVersions += name to 21L
        app(path) {
            id = addRepository(index)
            install(id, name)
            update(id, 21)
        }
        damage(name, 21)
        app(path) { assertEquals(ExtensionStatus(name, active = version(id, 20), problem = ExtensionProblem.Restored(21)), extensions.state.value.of(name)) }
    }

    @Test
    fun aVersionWhoseUseOfTheRuntimeCouldNotBeSeenAtTheStartIsNotUsedUntilTheNextOne() = libraryTest { path ->
        runtimeVersions += name to 20L
        app(path) { install(addRepository(index), name) }
        for (fail in listOf({ unreadable = name }, { inspecting = { false } })) {
            fail()
            app(path) {
                assertEquals(Standing.Unreadable to false, extensions.state.value.of(name)!!.let { it.standing to it.activeUsesRuntime })
                unreadable = null
                inspecting = { true }
                assertNull(extensions.code(name, digest(bytes(20))))
            }
            app(path) { assertEquals(Standing.Usable to true, extensions.state.value.of(name)!!.let { it.standing to it.activeUsesRuntime }) }
        }
    }

    @Test
    fun eachActiveFileIsInspectedOnceWhateverIsShownLater() = libraryTest { path ->
        var id = RepositoryId("none")
        app(path) {
            id = addRepository(index)
            install(id, name)
            install(id, dependent)
        }
        inspections.set(0)
        app(path) {
            repositories.setEnabled(id, false)
            status(dependent) { it.standing == Standing.TurnedOff }
            repositories.setEnabled(id, true)
            assertTrue(status(dependent) { it.standing == Standing.Usable }.activeUsesRuntime)
            assertEquals(2, inspections.get())
        }
    }

    @Test
    fun aReadThatFailsAfterTheFileWasInstalledAgainDoesNotCountAgainstIt() = libraryTest { path ->
        app(path) {
            val id = addRepository(index)
            install(id, name)
            val asked = CompletableDeferred<Unit>()
            val repaired = CompletableDeferred<Unit>()
            inspecting = {
                inspecting = { true }
                asked.complete(Unit)
                repaired.await()
                false
            }
            coroutineScope {
                val late = async { extensions.code(name, digest(bytes(20))) }
                asked.await()
                install(id, name)
                repaired.complete(Unit)
                assertNull(late.await())
            }
            assertEquals(Standing.Usable, extensions.state.value.of(name)?.standing)
            assertNotNull(extensions.code(name, digest(bytes(20))))

            inspecting = { false }
            assertNull(extensions.code(name, digest(bytes(20))))
            assertEquals(Standing.Damaged, extensions.state.value.of(name)?.standing)
        }
    }

    @Test
    fun aReadThatFailsCountsAgainstItsFileAlsoWhenAnotherWasInstalledMeanwhile() = libraryTest { path ->
        app(path) {
            val id = addRepository(index)
            install(id, name)
            val asked = CompletableDeferred<Unit>()
            val installed = CompletableDeferred<Unit>()
            inspecting = {
                inspecting = { true }
                asked.complete(Unit)
                installed.await()
                false
            }
            coroutineScope {
                val late = async { extensions.code(name, digest(bytes(20))) }
                asked.await()
                install(id, dependent)
                installed.complete(Unit)
                assertNull(late.await())
            }
            assertEquals(Standing.Damaged to Standing.Usable, extensions.state.value.let { it.of(name)?.standing to it.of(dependent)?.standing })
        }
    }

    @Test
    fun anUnreadableRuntimeIsNamedByWhatUsesIt() = libraryTest { path ->
        app(path) {
            install(addRepository(runtimeIndex), RuntimePackage.NAME)
            install(addRepository(index), dependent)
        }
        val file = directory.resolve("${digest(bytes(1, RuntimePackage.NAME))}.apk").toFile()
        if (!file.setReadable(false)) return@libraryTest
        app(path) { assertEquals(RuntimeStatus.Unusable(Standing.Unreadable), extensions.state.value.of(dependent)?.runtime) }
        assertTrue(file.setReadable(true))
    }

    @Test
    fun anUnavailableLibraryOffersNothing() = libraryTest { _ ->
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val network = Network()
        val fetcher = RepositoryFetcher(network)
        val repositories = RepositoryController({ error("closed") }, scope, fetcher, PackageHost.Android)
        val extensions = ExtensionController({ error("closed") }, repositories.state, scope, PackageFiles.android(directory, 1_000), fetcher, inspector, Trial())
        val state = withTimeout(30.seconds) { extensions.state.first { it.loaded } }
        assertEquals(ExtensionsState(loaded = true, available = false), state)
        extensions.install(RepositoryId("any"), name)
        assertNull(extensions.state.value.of(name))
        extensions.close()
        repositories.close()
        scope.cancel()
    }

    @Test
    fun aCheckThatTheLibraryCannotRecordSaysSo() = libraryTest { path ->
        app(path) {
            install(addRepository(index), name)
            libraryFails = true
            extensions.check(name)
            assertEquals(ExtensionProblem.NotSaved, status(name) { it.step == null && it.problem != null }.problem)
            libraryFails = false
        }
    }

    @Test
    fun installingAgainRepairsAVersionThatCouldNotBeReadAtTheStart() = libraryTest { path ->
        var id = RepositoryId("none")
        app(path) {
            id = addRepository(index)
            install(id, name)
        }
        if (!directory.resolve(fileOf(20)).toFile().setReadable(false)) return@libraryTest
        app(path) {
            assertEquals(Standing.Unreadable, extensions.state.value.of(name)?.standing)
            assertNull(extensions.code(name, digest(bytes(20))))
            extensions.install(id, name)
            status(name) { it.standing == Standing.Usable && it.step == null }
            assertNotNull(extensions.code(name, digest(bytes(20))))
            assertEquals(ActivationRecord(active = version(id, 20)), record(name))
        }
    }
}
