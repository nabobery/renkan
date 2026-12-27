package app.renkan.library.refresh

import android.app.job.JobParameters
import android.app.job.JobService
import android.util.Log
import app.renkan.library.storage.LibraryDatabase
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** The application that holds the scheduled refresh of the library. A job that starts while it holds none does nothing. */
interface HasRefreshJobs {
    val refreshJobs: RefreshJobs?
}

/**
 * What [RefreshJobService] runs, for the whole process. [prepare] runs as each start begins, as to read the battery
 * again. [release] ends the source process that the job may have started, when nothing uses it, once a start ends
 * or is stopped. [syncSchedule] keeps the periodic job as the settings say, after each start and whenever [sync] is
 * called, as after the settings change.
 */
class RefreshJobs internal constructor(
    private val runJob: suspend ((Boolean) -> Unit) -> Boolean,
    private val syncSchedule: suspend () -> RefreshJobSync,
    private val prepare: () -> Unit,
    private val release: suspend () -> Unit,
) {
    constructor(
        database: suspend () -> LibraryDatabase,
        job: RefreshJob,
        scheduler: RefreshJobScheduler,
        prepare: () -> Unit = {},
        release: suspend () -> Unit,
    ) : this(job::run, { scheduler.apply(database().read(RefreshJobScheduler::specOf)) }, prepare, release)

    private val mutableStarts = MutableStateFlow(0)

    /** How many times the job started in this process. */
    val starts: StateFlow<Int> = mutableStarts.asStateFlow()

    private val mutableLastEnd = MutableStateFlow<RefreshJobEnd?>(null)

    /** How the latest start ended. Null while none ended. */
    val lastEnd: StateFlow<RefreshJobEnd?> = mutableLastEnd.asStateFlow()

    private val scheduling = Mutex()
    private val mutableLastSync = MutableStateFlow<RefreshJobSync?>(null)

    /** What the latest [sync] did. Null before the first. */
    val lastSync: StateFlow<RefreshJobSync?> = mutableLastSync.asStateFlow()

    /**
     * Runs one start of the job and returns whether it asks to run again, which [retry] hears at each moment, as
     * [RefreshJob.run] says. A failure to read or write the library returns false, so the next period tries again.
     */
    suspend fun run(retry: (Boolean) -> Unit = {}): Boolean {
        mutableStarts.update { it + 1 }
        val end = try {
            attempt(RUN_FAILED) {
                prepare()
                runJob(retry)
            }.onFailure { retry(false) }
        } finally {
            withContext(NonCancellable) {
                attempt(RELEASE_FAILED) { release() }
                sync()
            }
        }
        mutableLastEnd.value = refreshJobEnd(end)
        return end.getOrDefault(false)
    }

    /** What the job did in this process, in words that name nothing of the library or a source. */
    fun describe(): String = refreshJobReport(starts.value, lastEnd.value, lastSync.value)

    /** Schedules or cancels the periodic job as the settings say now, and returns what it did. */
    suspend fun sync(): RefreshJobSync = scheduling.withLock {
        val synced = attempt(SYNC_FAILED, syncSchedule).getOrDefault(RefreshJobSync.Failed)
        if (synced == RefreshJobSync.Rejected) Log.w(TAG, SYNC_REFUSED)
        mutableLastSync.value = synced
        synced
    }

    private companion object {
        const val TAG = "RenkanRefresh"

        // What the log says, which is all it says: a failure may quote a source or the library.
        const val RUN_FAILED = "A scheduled refresh failed"
        const val RELEASE_FAILED = "Ending the source process after a scheduled refresh failed"
        const val SYNC_FAILED = "Setting the scheduled refresh job failed"
        const val SYNC_REFUSED = "The system refused the scheduled refresh job"

        /** [block]'s result, or its failure, which is logged as [failed] says and no more. */
        suspend fun <T> attempt(failed: String, block: suspend () -> T): Result<T> = try {
            Result.success(block())
        } catch (stopped: CancellationException) {
            throw stopped
        } catch (failure: Exception) {
            Log.w(TAG, failed)
            Result.failure(failure)
        }
    }
}

/** How one start of the job ended. */
enum class RefreshJobEnd { RunAgain, Done, RunFailed }

/** How a start that returned [end] ended, which keeps nothing of a failure but that it failed. */
fun refreshJobEnd(end: Result<Boolean>): RefreshJobEnd = when (end.getOrNull()) {
    true -> RefreshJobEnd.RunAgain
    false -> RefreshJobEnd.Done
    null -> RefreshJobEnd.RunFailed
}

/** What the job did in this process: how often it started, and how its latest start and sync ended. */
fun refreshJobReport(starts: Int, lastEnd: RefreshJobEnd?, lastSync: RefreshJobSync?): String =
    "job starts: $starts; last end: ${lastEnd ?: "none"}; last sync: ${lastSync ?: "none"}"

/**
 * Runs a scheduled refresh when Android starts the periodic job. Android may start it in a process made for it,
 * batch it, or stop it at any time, also in Doze or after its time is up. A stopped run is left unfinished, and the
 * job asks to run again only then. A start that was stopped does not report that it finished.
 */
class RefreshJobService : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** Set by the first start that finds what the application runs. Android calls starts and stops on the main thread. */
    private var starts: RefreshJobStarts<Int>? = null

    override fun onStartJob(params: JobParameters): Boolean {
        startCalls.incrementAndGet()
        val starts = starts ?: (application as? HasRefreshJobs)?.refreshJobs?.let { jobs -> RefreshJobStarts<Int>(scope) { retry -> jobs.run(retry) } }?.also { starts = it }
        if (starts == null) {
            startsWithoutJobs.incrementAndGet()
            return false
        }
        starts.start(params.jobId) { again -> jobFinished(params, again) }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean = starts?.stop(params.jobId) ?: false

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    internal companion object {
        /** How often Android started the job in this process, and how often the application held nothing to run then. */
        val startCalls = AtomicInteger()
        val startsWithoutJobs = AtomicInteger()
    }
}
