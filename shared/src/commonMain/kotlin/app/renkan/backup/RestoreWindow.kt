package app.renkan.backup

import app.renkan.library.LocalLibrary
import app.renkan.library.storage.ImportCounts
import app.renkan.library.storage.ImportGroup
import kotlin.time.Instant
import kotlinx.coroutines.flow.StateFlow

internal sealed interface RestoreStatus {
    object Loading : RestoreStatus
    object Empty : RestoreStatus
    object Finishing : RestoreStatus
    object Unknown : RestoreStatus
    object Unavailable : RestoreStatus
    object Conflict : RestoreStatus
    object NotApplied : RestoreStatus
    class Imported(val at: Instant, val groups: Set<ImportGroup>, val counts: ImportCounts, val discrepancy: Boolean) : RestoreStatus
}

internal enum class RestoreStep { Preview, Checking, Confirm, Preparing, Refused }

internal class RestoreFrame(
    val state: BackupState = BackupState.Idle(),
    val step: RestoreStep = RestoreStep.Preview,
    val revision: Long = 0,
    val canReview: Boolean = false,
    val consent: Any? = null,
    val listingVersion: Long? = null,
    val merge: MergeFrame? = null,
)

internal interface RestoreActions : BackupPreviews {
    val merge: MergeActions
    fun review()
    fun confirm()
}

/** An accepted Back. [cleanup] still has to end before leaving. It is null when nothing is left or a write has started. */
internal class RestoreDeparture(val cleanup: PreviewWork?)

internal interface RestoreVisit {
    fun actions(displayed: RestoreFrame): RestoreActions
    /** Ends this visit at once. Returns null when it had already ended or shows something else. */
    fun back(displayed: RestoreFrame): RestoreDeparture?
    fun leave()
    fun checkAgain()
    fun refresh(version: Long)
}

internal interface RestoreWindow : BackupPreviews {
    fun visit(): RestoreVisit
    val frame: StateFlow<RestoreFrame>
    val status: StateFlow<RestoreStatus>
    fun detachView(replaced: Boolean)
    fun belongsTo(library: LocalLibrary?): Boolean
    fun actions(displayed: RestoreFrame): RestoreActions
    fun checkAgain()
    fun dispose()
}
