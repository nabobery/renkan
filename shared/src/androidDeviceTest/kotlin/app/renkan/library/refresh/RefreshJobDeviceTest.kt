package app.renkan.library.refresh

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.os.Build
import androidx.test.platform.app.InstrumentationRegistry
import app.renkan.activation.ActiveCode
import app.renkan.activation.ActivePackages
import app.renkan.activation.PackageApproval
import app.renkan.activation.PackageCode
import app.renkan.activation.Sha256
import app.renkan.catalog.CatalogPackage
import app.renkan.catalog.CatalogRepository
import app.renkan.catalog.CatalogSource
import app.renkan.catalog.ContentWarning
import app.renkan.catalog.PackageFormat
import app.renkan.catalog.SourceCatalog
import app.renkan.catalog.SourceId
import app.renkan.library.SettingsController
import app.renkan.library.SettingsState
import app.renkan.library.downloads.NetworkKind
import app.renkan.library.storage.DeviceSetting
import app.renkan.library.storage.LibraryDatabase
import app.renkan.library.storage.RefreshInterval
import app.renkan.library.storage.RefreshOutcome
import app.renkan.library.storage.RefreshResult
import app.renkan.library.storage.RefreshTrigger
import app.renkan.library.storage.SourceConfiguration
import app.renkan.library.storage.SourceInstanceId
import app.renkan.library.storage.SourceLabels
import app.renkan.library.storage.SourceOrigin
import app.renkan.source.FixtureSource
import app.renkan.source.KeyStoreCheck
import app.renkan.source.ListedTitle
import app.renkan.source.SignInTestApplication
import app.renkan.source.SourceGateway
import app.renkan.source.SourceSecrets
import app.renkan.source.isolatedSessions
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/**
 * JobScheduler starts [RefreshJobService], which refreshes a title from the fixture source in the real isolated process,
 * finishes the run and marks it notified. The test's own process is already running, so this is not a start in a
 * process made for the job; that one needs the job forced from outside the app.
 */
class RefreshJobDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val application = context.applicationContext as SignInTestApplication
    private val root = File(context.noBackupFilesDir, "refresh-job").apply { deleteRecursively(); mkdirs() }
    private val scheduler = context.getSystemService(JobScheduler::class.java)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val key = Sha256("ab".repeat(32))
    private val extension = "app.example.fixture"

    private val secrets = object : SourceSecrets {
        override suspend fun read(id: SourceInstanceId): String? = null
        override suspend fun write(id: SourceInstanceId, secret: String) = Unit
        override suspend fun delete(id: SourceInstanceId) = Unit
        override suspend fun checkKeyStore() = KeyStoreCheck.Ready
    }

    private class Notices : RefreshNotices {
        val posted = CopyOnWriteArrayList<RefreshNotice>()
        override fun post(notice: RefreshNotice) {
            posted += notice
        }
    }

    /** What the job asked of the runner and what it answered, so a test that waits too long can say where it stopped. */
    private class RecordingRunner(private val runner: RefreshRunner) : RefreshRunner {
        val calls = CopyOnWriteArrayList<String>()

        override suspend fun refresh(trigger: RefreshTrigger): RefreshEnd = record("refresh ${trigger.name}") { runner.refresh(trigger) }

        override suspend fun resume(): RefreshEnd? = record("resume") { runner.resume() }

        private suspend fun <T> record(call: String, block: suspend () -> T): T {
            calls += call
            // An answer names only IDs and fixed words. A failure is told by its class alone, since its message may quote a source.
            return runCatching { block() }
                .also { calls += "$call -> ${it.exceptionOrNull()?.let { failure -> "failed: ${failure::class.java.simpleName}" } ?: it.getOrNull()}" }
                .getOrThrow()
        }
    }

    /** [found] once it is not null, or a failure that [state] explains after two minutes. */
    private fun <T : Any> poll(state: suspend () -> String, found: suspend () -> T?): T = runBlocking {
        withTimeoutOrNull(120.seconds) {
            var value = found()
            while (value == null) {
                delay(200)
                value = found()
            }
            value
        } ?: fail("Timed out after 120 s. ${state()}")
    }

    @BeforeTest
    fun clear() {
        application.refreshJobs = null
        scheduler.cancelAll()
    }

    @AfterTest
    fun stop() {
        scheduler.cancelAll()
        application.refreshJobs = null
        scope.cancel()
        root.deleteRecursively()
    }

    private fun LibraryDatabase.addFixtureSource(): SourceInstanceId = runBlocking {
        write { writer ->
            val repository = writer.catalog.addRepository("https://fixture.example/index.pb")
            val listed = CatalogPackage(
                name = extension, packageName = extension, apkUrl = "https://fixture.example/$extension/1", iconUrl = "", jarUrl = "",
                extensionLibrary = "1.6", versionCode = 1, versionName = "1.6.1", contentWarning = ContentWarning.Safe,
                sources = listOf(CatalogSource(SourceId(FixtureSource.ID), "Fixture", "en", "https://fixture.example", emptyList(), null)),
            )
            writer.catalog.activateCatalog(
                writer.catalog.beginRefresh(repository),
                SourceCatalog(CatalogRepository("Fixture", "", key.hex, "", null, null), listOf(listed), null),
                Instant.fromEpochSeconds(1),
            )
            val version = PackageApproval(repository, extension, key, 1, Sha256("1".padStart(64, '0')), PackageFormat.Apk)
            writer.activation.startProbe(version, checkNotNull(writer.catalog.repository(repository)).snapshot)
            writer.activation.activate(version)
            writer.remote.addSource(SourceConfiguration(extension, SourceId(FixtureSource.ID)), SourceOrigin(repository, key), SourceLabels("Fixture", "en"))
        }
    }

    @Test
    fun changingTheScheduleInSettingsSchedulesAndCancelsThePeriodicJob() = runBlocking {
        val db = LibraryDatabase.open(File(root, "library.db").path, PackageFormat.Apk)
        val runner = object : RefreshRunner {
            override suspend fun refresh(trigger: RefreshTrigger) = error("Unexpected refresh")
            override suspend fun resume() = error("Unexpected resume")
        }
        val job = RefreshJob({ db }, runner, Notices(), MutableStateFlow(NetworkKind.Unmetered), MutableStateFlow(false))
        val jobs = RefreshJobs({ db }, job, RefreshJobScheduler(context)) {}
        val settings = SettingsController({ db }, scope, onRefreshScheduleChanged = refreshScheduleListener(jobs::sync))
        try {
            withTimeout(10.seconds) {
                settings.load()
                settings.state.first { it is SettingsState.Ready }
                settings.set(DeviceSetting.RefreshSchedule, RefreshInterval.Daily)
                settings.state.first { it is SettingsState.Ready && it.interval == RefreshInterval.Daily && it.saving.isEmpty() }
                assertEquals(RefreshJobSync.Scheduled, jobs.lastSync.value)
                val periodic = assertNotNull(scheduler.getPendingJob(RefreshJobScheduler.JOB_ID))
                assertEquals(RefreshInterval.Daily.every!!.inWholeMilliseconds, periodic.intervalMillis)

                settings.set(DeviceSetting.RefreshSchedule, RefreshInterval.Off)
                settings.state.first { it is SettingsState.Ready && it.interval == RefreshInterval.Off && it.saving.isEmpty() }
                assertEquals(RefreshJobSync.Cancelled, jobs.lastSync.value)
                assertNull(scheduler.getPendingJob(RefreshJobScheduler.JOB_ID))
            }
        } finally {
            settings.close()
            db.close()
        }
    }

    @Test
    fun aJobTheSystemStartsFinishesARunAndMarksItNotified() {
        val db = runBlocking { LibraryDatabase.open(File(root, "library.db").path, PackageFormat.Apk) }
        try {
            val sessions = isolatedSessions(context, scope, allowLoopbackHttp = true)
            val code = ActiveCode(PackageCode(File(context.packageCodePath).toPath(), listOf(FixtureSource::class.java.name)), usesRuntime = false)
            val gateway = SourceGateway({ db }, sessions, { ActivePackages { _, _ -> code } }, secrets)
            val network = MutableStateFlow(NetworkKind.Unmetered)
            val batteryLow = MutableStateFlow(false)
            val notices = Notices()
            val refresh = LibraryRefresh({ db }, gateway, network, batteryLow, scope)
            val runner = RecordingRunner(refresh.asRunner())
            val jobs = RefreshJobs({ db }, RefreshJob({ db }, runner, notices, network, batteryLow), RefreshJobScheduler(context)) { sessions.endIdle() }
            application.refreshJobs = jobs

            val source = db.addFixtureSource()
            val edition = runBlocking {
                val added = gateway.add(gateway.chapters(source, ListedTitle("/series", "Seed")), allowSameTitle = false).editionId
                db.write { it.settings[DeviceSetting.RefreshSchedule] = RefreshInterval.Daily }
                sessions.end { true }
                added
            }

            // Expedited, since a deadline no longer makes the system start a job then. Another ID than the periodic
            // job's, which the job schedules after its run and would replace this one.
            val once = JobInfo.Builder(ONCE, ComponentName(context, RefreshJobService::class.java))
                .apply { if (Build.VERSION.SDK_INT >= 31) setExpedited(true) else setOverrideDeadline(0) }
                .build()
            assertEquals(JobScheduler.RESULT_SUCCESS, scheduler.schedule(once))

            suspend fun state(): String {
                val (finished, unfinished) = db.read { it.refresh.latestFinishedRun() to it.refresh.unfinishedRun() }
                val recorded = unfinished?.let { run -> db.read { it.refresh.results(run.id) }.map { it.outcome } }
                val reasons = if (Build.VERSION.SDK_INT >= 36) scheduler.getPendingJobReasons(ONCE).joinToString() else "unknown before API 36"
                return "Service starts: ${RefreshJobService.startCalls.get()}, without jobs: ${RefreshJobService.startsWithoutJobs.get()}; " +
                    "${jobs.describe()}; runner: ${runner.calls}; active: ${refresh.active.value}; " +
                    "latest finished run: $finished; unfinished run: $unfinished, results so far: $recorded; " +
                    "pending: ${scheduler.getPendingJob(ONCE)}; pending reasons: $reasons; notices: ${notices.posted.size}"
            }

            // The job tells of its end only through the library and the scheduler, so this asks them until a deadline.
            val run = poll(::state) { db.read { it.refresh.latestFinishedRun() }?.takeIf { it.notified } }
            assertEquals(listOf(RefreshResult(edition, RefreshOutcome.Refreshed, 0)), runBlocking { db.read { it.refresh.results(run.id) } })
            // Nothing new, so nothing to tell.
            assertEquals(emptyList(), notices.posted)
            val periodic = poll(::state) { scheduler.getPendingJob(RefreshJobScheduler.JOB_ID) }
            assertTrue(periodic.isPeriodic && periodic.isPersisted)
            assertEquals(RefreshInterval.Daily.every!!.inWholeMilliseconds, periodic.intervalMillis)
        } finally {
            runBlocking { db.close() }
        }
    }

    private companion object {
        const val ONCE = RefreshJobScheduler.JOB_ID + 1
    }
}
