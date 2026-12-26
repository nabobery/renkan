package app.renkan.library.refresh

import app.renkan.library.downloads.NetworkKind
import app.renkan.library.storage.DeviceSetting
import app.renkan.library.storage.LibraryDatabase
import app.renkan.library.storage.RefreshTrigger
import kotlin.time.Clock
import kotlinx.coroutines.flow.StateFlow

/** What a platform job asks of [LibraryRefresh]. */
interface RefreshRunner {
    suspend fun refresh(trigger: RefreshTrigger): RefreshEnd

    suspend fun resume(): RefreshEnd?
}

fun LibraryRefresh.asRunner(): RefreshRunner = object : RefreshRunner {
    override suspend fun refresh(trigger: RefreshTrigger): RefreshEnd = this@asRunner.refresh(trigger)

    override suspend fun resume(): RefreshEnd? = this@asRunner.resume()
}

/** Shows the notice of a finished run, always under one notification, so a notice posted again replaces the one before. */
interface RefreshNotices {
    /** Posts [notice], or nothing when the person does not let the app post notices. */
    fun post(notice: RefreshNotice)
}

/**
 * One start of the platform's job that refreshes the library on a schedule. See ADR 0035.
 *
 * It first posts the notice of a finished run that has none yet. Then, when [refreshDue] says a run is due or
 * unfinished, it refreshes or resumes through [runner], which checks the conditions again before each title, and
 * posts that run's notice. A notice is posted before its run is marked notified, so a job stopped between the two
 * posts it again under the same notification.
 */
class RefreshJob(
    private val database: suspend () -> LibraryDatabase,
    private val runner: RefreshRunner,
    private val notices: RefreshNotices,
    private val network: StateFlow<NetworkKind>,
    private val batteryLow: StateFlow<Boolean>,
    private val clock: Clock = Clock.System,
) {
    /**
     * Runs the job once, and returns whether it should run again soon: when its run is left unfinished, as when it
     * waits for its conditions. [retry] hears the answer a stop would get at each moment: whether the run would be
     * left unfinished then. It hears the answer [run] returns last.
     */
    suspend fun run(retry: (Boolean) -> Unit = {}): Boolean {
        val library = database()
        notify(library)
        val (due, unfinished) = library.read { reader ->
            val unfinished = reader.refresh.unfinishedRun() != null
            refreshDue(
                interval = reader.settings[DeviceSetting.RefreshSchedule],
                lastFinishedAt = reader.refresh.latestFinishedRun()?.finishedAt,
                runUnfinished = unfinished,
                now = clock.now(),
                network = network.value,
                unmeteredOnly = reader.settings[DeviceSetting.RefreshUnmeteredOnly],
                batteryLow = batteryLow.value,
                batteryNotLow = reader.settings[DeviceSetting.RefreshBatteryNotLow],
            ) to unfinished
        }
        val end = when (due) {
            RefreshDue.Off, is RefreshDue.NotYet -> return false.also(retry)
            is RefreshDue.Waiting -> return unfinished.also(retry)
            RefreshDue.Running -> {
                retry(true)
                runner.resume()
            }
            RefreshDue.DueNow -> {
                retry(true)
                runner.refresh(RefreshTrigger.Scheduled)
            }
        }
        retry(!settled(end))
        notify(library)
        return (!settled(end) && library.read { it.refresh.unfinishedRun() != null }).also(retry)
    }

    /** Whether [end] leaves nothing for the job to do before its next period. Any other end with a run unfinished asks to run again. */
    private fun settled(end: RefreshEnd?): Boolean =
        end == null || end is RefreshEnd.Finished || end is RefreshEnd.NotDue || end == RefreshEnd.Off

    /** Posts the notice of the latest finished run unless it has one, then marks it notified. */
    private suspend fun notify(library: LibraryDatabase) {
        val (run, notice) = library.read { reader ->
            val run = reader.refresh.latestFinishedRun()?.takeUnless { it.notified } ?: return@read null
            val results = reader.refresh.results(run.id)
            val hidden = results.map { it.editionId }.filterTo(HashSet()) { reader.editionHidden(it) }
            run.id to refreshNotice(results, hidden)
        } ?: return
        notice?.let(notices::post)
        library.write { it.refresh.markNotified(run) }
    }
}
