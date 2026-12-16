package app.renkan.activation

import app.renkan.catalog.CatalogAddress
import app.renkan.catalog.CatalogFixtures
import app.renkan.catalog.CatalogFixtures.extension
import app.renkan.catalog.CatalogFixtures.source
import app.renkan.catalog.CatalogResponse
import app.renkan.catalog.CatalogTransport
import app.renkan.catalog.ContentWarning
import app.renkan.catalog.OriginUse
import app.renkan.catalog.RepositoriesState
import app.renkan.catalog.RepositoryController
import app.renkan.catalog.RepositoryFetcher
import app.renkan.catalog.gzip
import app.renkan.library.storage.LibraryDatabase
import app.renkan.library.storage.RepositoryId
import app.renkan.library.storage.libraryTest
import app.renkan.library.storage.withLibrary
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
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
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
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

    /** The bytes of version [code] of [packageName], which the scripted inspector reads back. */
    private fun bytes(code: Long, packageName: String = name) = "$packageName $code".encodeToByteArray()

    private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").result(bytes)
    private fun MessageDigest.result(bytes: ByteArray): Sha256 = apply { update(bytes) }.result()

    private fun version(repository: RepositoryId?, code: Long) = PackageApproval(repository, name, key, code, digest(bytes(code)))

    @AfterTest
    fun deleteFiles() {
        directory.toFile().walkBottomUp().forEach {
            it.setWritable(true)
            it.delete()
        }
    }

    private val inspector = PackageInspector { file ->
        val (packageName, code) = Files.readAllBytes(file).decodeToString().split(' ')
        InspectedPackage(packageName, code.toLong(), "1.6", setOf(key), digestOf(file), ContentWarning.Safe, listOf("$packageName.Main"))
    }

    /** Serves both packages in version [listed], each from [packageOrigin]. */
    private inner class Network : CatalogTransport {
        @Volatile
        var listed = 20L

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
                if (address.text == index) {
                    gzip(
                        CatalogFixtures.store(
                            listOf(name, other).map { extension(it, listOf(source(it.hashCode().toLong())), apkUrl = "$packageOrigin/$it-$listed", versionCode = listed) },
                            signingKey = key.hex,
                        ),
                    )
                } else {
                    bytes(address.text.substringAfterLast('-').toLong(), packageName)
                },
            )
        }
    }

    private class Trial : PackageTrial {
        val runs = ConcurrentLinkedQueue<String>()

        @Volatile
        var answer: suspend (String) -> TrialOutcome = { TrialOutcome.Started }

        override suspend fun run(file: Path, entryClasses: List<String>): TrialOutcome {
            val ran = "${Files.readAllBytes(file).decodeToString()} ${entryClasses.joinToString()}"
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
            return withTimeout(30.seconds) { repositories.state.first { state -> state.repositories.any { it.published != null && !it.refreshing } } }.repositories.first().id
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
    private suspend fun app(path: String, network: Network = Network(), trial: Trial = Trial(), body: suspend App.() -> Unit) = withLibrary(path) { db ->
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val fetcher = RepositoryFetcher(network)
        val repositories = RepositoryController({ db }, scope, fetcher)
        val extensions = ExtensionController({ db }, repositories.state, scope, PackageFiles(directory, 1_000), fetcher, inspector, trial)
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
                TrialOutcome.Started
            }
            extensions.answer(name, question, allow = true)

            assertEquals(ExtensionStatus(name, active = version(id, 20)), status(name) { it.active != null && it.step == null })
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
    fun aFailedUpdateLeavesTheWorkingVersionAsItWas() = libraryTest { path ->
        app(path) {
            val id = addRepository(index)
            install(id, name)
            network.listed = 21
            refresh(id)
            val outcomes = listOf(TrialOutcome.Incompatible("a.B"), TrialOutcome.Failed("no"), TrialOutcome.Died, TrialOutcome.TimedOut, TrialOutcome.Unavailable)
            for (outcome in outcomes) {
                trial.answer = { outcome }
                extensions.install(id, name)
                val status = status(name) { it.step == null && (it.problem as? ExtensionProblem.TrialFailed)?.outcome == outcome }
                assertEquals(ExtensionStatus(name, active = version(id, 20), problem = ExtensionProblem.TrialFailed(21, outcome)), status)
                assertEquals(ActivationRecord(active = version(id, 20)), record(name))
                assertContentEquals(bytes(20), Files.readAllBytes(directory.resolve(fileOf(20))))
            }
            // A failure is not retried by itself.
            assertEquals(1 + outcomes.size, trial.runs.size)

            trial.answer = { TrialOutcome.Started }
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
            assertEquals(ExtensionQuestion.ContactOrigin(id, "Example", OriginUse.Package, "https://files.example"), question)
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
            assertEquals(question, status(name) { it.question != null && it.step == null }.question)
            db.write { it.catalog.activateCatalog(it.catalog.beginRefresh(id), checkNotNull(it.catalog.catalog(id)), Instant.fromEpochSeconds(1)) }
            extensions.answer(name, question, allow = true)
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
            val answer = CompletableDeferred<TrialOutcome>()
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
            answer.complete(TrialOutcome.Started)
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
            val extensions = ExtensionController(once, MutableStateFlow(RepositoriesState()), scope, PackageFiles(directory, 1_000), RepositoryFetcher(Network()), inspector, Trial())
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
            val answer = CompletableDeferred<TrialOutcome>()
            trial.answer = {
                started.complete(Unit)
                withContext(NonCancellable) { answer.await() }
            }
            extensions.install(id, name)
            withTimeout(30.seconds) { started.await() }
            extensions.cancel(name)
            answer.complete(TrialOutcome.Started)

            assertEquals(ExtensionStatus(name, active = version(id, 20)), status(name) { it.step == null })
            assertEquals(ActivationRecord(active = version(id, 20)), record(name))
        }
    }

    @Test
    fun aTrialThatDidNotFinishCountsAsFailedAndIsNotRepeated() = libraryTest { path ->
        var id = RepositoryId("none")
        app(path) {
            id = addRepository(index)
            install(id, name)
            PackageFiles(directory, 1_000).add { bytes(21).inputStream() }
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
        app(path, trial = Trial().apply { answer = { TrialOutcome.Died } }) {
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
    fun anUnavailableLibraryOffersNothing() = libraryTest { _ ->
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val network = Network()
        val fetcher = RepositoryFetcher(network)
        val repositories = RepositoryController({ error("closed") }, scope, fetcher)
        val extensions = ExtensionController({ error("closed") }, repositories.state, scope, PackageFiles(directory, 1_000), fetcher, inspector, Trial())
        val state = withTimeout(30.seconds) { extensions.state.first { it.loaded } }
        assertEquals(ExtensionsState(loaded = true, available = false), state)
        extensions.install(RepositoryId("any"), name)
        assertNull(extensions.state.value.of(name))
        extensions.close()
        repositories.close()
        scope.cancel()
    }
}
