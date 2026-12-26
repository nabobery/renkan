package app.renkan.library.offline

import android.app.job.JobScheduler
import android.content.Context
import android.os.FileObserver
import android.os.Process
import app.renkan.library.downloads.DownloadExecution
import app.renkan.library.downloads.DownloadJobScheduler
import app.renkan.library.downloads.DownloadJobs
import app.renkan.library.storage.DeviceSetting
import app.renkan.library.storage.DownloadOrigin
import app.renkan.library.storage.LibraryDatabase
import app.renkan.library.storage.OfflineCopyState
import app.renkan.source.isolatedSessions
import java.io.File
import kotlin.test.Test
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** Only the test manifest puts the service in a process of its own. It has no activity and must reopen the queue. */
class DownloadJobDeviceTest : DownloadFixture() {
    @Test
    fun theSystemStartsTheQueueInAnotherProcessAndFinishesTheRequest() = runBlocking {
        var stage = "seeding"
        val scheduler = context.getSystemService(JobScheduler::class.java)
        val completed = CompletableDeferred<Unit>()
        @Suppress("DEPRECATION")
        val observer = object : FileObserver(root.path, FileObserver.CLOSE_WRITE) {
            override fun onEvent(event: Int, path: String?) {
                if (path == "ended") completed.complete(Unit)
            }
        }
        try {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val db = LibraryDatabase.open(File(root, "library.db").path)
            val sessions = isolatedSessions(context, scope, allowLoopbackHttp = true)
            val chapter = try {
                val chapter = seed(db, fixtureGateway(context, db, sessions))
                db.write {
                    it.settings[DeviceSetting.UnmeteredOnly] = false
                    it.downloads.enqueue(listOf(chapter), DownloadOrigin.Rule, NOW)
                }
                chapter
            } finally {
                sessions.end { true }
                scope.cancel()
                db.close()
            }
            stage = "scheduling"
            observer.startWatching()
            check(DownloadJobScheduler(context).backgroundStarted(unmeteredOnly = false))
            stage = "waiting for service"
            withTimeout(120.seconds) { completed.await() }
            stage = "checking process"
            check(File(root, "pid").readText().toInt() != Process.myPid())
            stage = "checking request"
            val reopened = LibraryDatabase.open(File(root, "library.db").path)
            try {
                val stored = reopened.read {
                    check(it.downloads.requestFor(chapter) == null)
                    stage = "checking copy"
                    val revision = it.manifestRevisions(chapter).single()
                    val copy = checkNotNull(it.offline.copyOf(chapter, revision.id))
                    check(copy.state == OfflineCopyState.Complete)
                    check(it.offline.copy(copy.id)!!.pages.single().byteCount == image.size.toLong())
                    copy.id
                }
                check(File(root, "offline/${stored.value}/0").readBytes().contentEquals(image))
                check(served.get() == 1)
            } finally {
                reopened.close()
            }
        } catch (failure: Throwable) {
            val last = File(root, "stage").takeIf { it.isFile }?.readText() ?: "not started"
            fail("$stage, service $last, responses ${served.get()}, ${failure.javaClass.simpleName}")
        } finally {
            observer.stopWatching()
            scheduler.cancel(DownloadJobScheduler.JOB_ID)
            scheduler.cancel(DownloadJobScheduler.CONTINUATION_ID)
        }
    }
}

/** Called only in the service process. Signal the test after the queue releases its files. */
internal fun fixtureJobs(context: Context): DownloadJobs {
    val root = File(context.cacheDir, "download-device")
    val execution = DownloadExecution()
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val sessions = isolatedSessions(context, scope, allowLoopbackHttp = true)
    var database: LibraryDatabase? = null
    var store: OfflineStore? = null
    var running: Job? = null
    fun report(stage: String) = File(root, "stage").writeText(stage)
    return DownloadJobs(
        execution,
        queue = {
            try {
                File(root, "pid").writeText(Process.myPid().toString())
                report("opening database")
                val db = LibraryDatabase.open(File(root, "library.db").path).also { database = it }
                val gateway = fixtureGateway(context, db, sessions)
                report("opening store")
                val files = OfflineStore.open(File(root, "offline").toPath(), db).also { store = it }
                report("starting queue")
                DownloadQueue(db, gateway, ChapterDownloader(gateway, files, db), files, execution.mayRun, loopback).also {
                    running = it.start(scope)
                }
            } catch (failure: Throwable) {
                report(failure.javaClass.simpleName)
                throw failure
            }
        },
        database = { checkNotNull(database) },
        release = {
            try {
                running?.cancelAndJoin()
                val status = database?.read { it.downloads.requests().firstOrNull()?.status?.state }
                if (running != null) report(status?.name ?: "empty")
                sessions.end { true }
                scope.cancel()
                store?.close()
                database?.close()
            } catch (failure: Throwable) {
                report(failure.javaClass.simpleName)
            } finally {
                File(root, "ended").writeText("done")
            }
        },
    )
}
