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
)

internal interface RestoreActions : BackupPreviews {
    fun review()
    fun confirm()
}

internal interface RestoreVisit {
    fun actions(displayed: RestoreFrame): RestoreActions
    fun back(displayed: RestoreFrame): Boolean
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
