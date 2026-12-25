package app.renkan.library.refresh

import android.app.job.JobParameters
import android.app.job.JobService
import app.renkan.library.storage.LibraryDatabase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The application that holds the scheduled refresh of the library. */
interface HasRefreshJobs {
    val refreshJobs: RefreshJobs
}

/**
 * What [RefreshJobService] runs, for the whole process. [release] ends the source process that the job may have
 * started, unless the person uses it, once the job ends or is stopped. [scheduler] keeps the periodic job as the
 * settings say, after each start and whenever [sync] is called, as after the settings change.
 */
class RefreshJobs(
    private val database: suspend () -> LibraryDatabase,
    private val job: RefreshJob,
    private val scheduler: RefreshJobScheduler,
    private val release: suspend () -> Unit,
) {
    val inRun: Boolean get() = job.inRun

    suspend fun run(): Boolean = try {
        job.run()
    } finally {
        withContext(NonCancellable) {
            release()
            sync()
        }
    }

    /** Schedules or cancels the periodic job as the settings say now. */
    suspend fun sync() = scheduler.apply(database().read(RefreshJobScheduler::specOf))
}

/**
 * Runs a scheduled refresh when Android starts the periodic job. Android may start it in a process made for it,
 * batch it, or stop it at any time, also in Doze or after its time is up. A stopped run is left unfinished, and the
 * job asks to run again only then.
 */
class RefreshJobService : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var running: Job? = null

    private val jobs: RefreshJobs? get() = (application as? HasRefreshJobs)?.refreshJobs

    override fun onStartJob(params: JobParameters): Boolean {
        val jobs = jobs ?: return false
        running = scope.launch {
            val again = try {
                jobs.run()
            } catch (stopped: CancellationException) {
                throw stopped
            } catch (_: Exception) {
                // The library could not be read or written. The next period tries again.
                false
            }
            jobFinished(params, again)
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        val unfinished = jobs?.inRun == true
        running?.cancel()
        return unfinished
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
