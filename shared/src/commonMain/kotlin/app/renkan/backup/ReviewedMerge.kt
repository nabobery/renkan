package app.renkan.backup

import app.renkan.activation.Sha256
import app.renkan.library.storage.ImportAttempt
import app.renkan.library.storage.ImportAttemptId
import app.renkan.library.storage.ImportCollectionId
import app.renkan.library.storage.ImportCounts
import app.renkan.library.storage.ImportFormat
import app.renkan.library.storage.ImportOutcome
import app.renkan.library.storage.ImportReceipt
import app.renkan.library.storage.MergeBudget
import app.renkan.library.storage.MergeDecisionDigest
import app.renkan.library.storage.MergeLimits
import app.renkan.library.storage.StoredLibrary
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** What [LibraryDatabase.checkMerge][app.renkan.library.storage.LibraryDatabase.checkMerge] found without writing. */
internal sealed interface MergeCheck {
    /** The attempt was made before, with this result. */
    data class Applied(val receipt: ImportReceipt) : MergeCheck

    /** Another import used the attempt's ID. */
    data object Conflict : MergeCheck

    /** The library is not what the person decided about. */
    data object Stale : MergeCheck

    /** Nothing has changed, and there is something to write. */
    data object Ready : MergeCheck

    /** Nothing has changed, and nothing is to be written because of [result]. */
    data class Nothing(val result: MergeResult) : MergeCheck
}

/**
 * A merge as a person confirmed it. It keeps the decoded file and what the decision rests on until it is written, but no
 * callback. [attempt] and [counts] can be kept without it.
 */
internal class ReviewedMerge private constructor(
    val attempt: ImportAttempt,
    val counts: ImportCounts,
    val result: MergeResult,
    val limits: MergeLimits,
    private val incoming: IncomingRecords,
    private val choices: MergeChoices,
    private val basis: MergeBasis,
    private val hidden: HiddenCounts,
) {
    val contents: BackupContents get() = incoming.contents
    val isSeparate: Boolean get() = incoming.scope.destination == MergeDestination.Separate
    val effects: List<MergeEffect> get() = basis.effects

    /** Compares again within an open transaction. Null when anything the decision rests on is different now. */
    fun recheck(library: StoredLibrary, budget: MergeBudget): MergeFacts? {
        // A collection of its own has to be new still.
        if (isSeparate && library.hasFormat(attempt.collection, attempt.format) != null) return null
        val read = incoming.read(library, budget) as? IncomingRecords.Read ?: return null
        val plan = MergePlan(MergeFacts(incoming, read, budget.ensureActive), choices, budget.ensureActive)
        return plan.facts.takeIf { plan.basis == basis && plan.hidden == hidden && plan.importCounts() == counts }
    }

    override fun toString() = "ReviewedMerge"

    companion object {
        /**
         * Freezes [plan] as attempt [id] on the file with the digest [sha256], read as a backup of [app]. A separate
         * import needs the ID of its [newCollection]. [limits] hold for the comparison that the write repeats.
         */
        suspend fun of(
            plan: MergePlan,
            sha256: Sha256,
            app: String?,
            id: ImportAttemptId,
            newCollection: ImportCollectionId?,
            limits: MergeLimits,
            hash: DecisionHash,
        ): ReviewedMerge {
            val context = currentCoroutineContext()
            val destination = plan.facts.incoming.scope.destination
            require((destination == MergeDestination.Separate) == (newCollection != null)) { "Only a separate import starts a collection." }
            require(plan.choices.categories.keys.all { it in plan.facts.contents.snapshot.categories.indices }) { "A choice is about a category that the file lacks." }
            val collection = (destination as? MergeDestination.Existing)?.collection ?: checkNotNull(newCollection)
            val groups = plan.choices.groups.intersect(SupportedGroups).mapTo(LinkedHashSet()) { it.importGroup() }
            val undecided = ImportAttempt(id, collection, ImportFormat.Android, sha256, ANDROID_RESTORE_VERSION, app, groups)
            writeDecisions(undecided, plan, hash) { context.ensureActive() }
            return ReviewedMerge(
                undecided.copy(decisions = MergeDecisionDigest(MERGE_VERSION, hash.finish())), plan.importCounts(), plan.result, limits, plan.facts.incoming, plan.choices, plan.basis, plan.hidden,
            )
        }
    }
}

private fun MergePlan.importCounts(): ImportCounts = counts.mapValues { (_, outcomes) -> outcomes.mapKeys { it.key.stored } }

private val MergeOutcome.stored: ImportOutcome get() = when (this) {
    MergeOutcome.Stored -> ImportOutcome.Stored
    MergeOutcome.Changed -> ImportOutcome.Changed
    MergeOutcome.Unchanged -> ImportOutcome.Unchanged
    MergeOutcome.KeptLocal -> ImportOutcome.KeptLocal
    MergeOutcome.Partial -> ImportOutcome.Partial
    MergeOutcome.Linked -> ImportOutcome.Linked
    MergeOutcome.Removed -> ImportOutcome.Removed
    MergeOutcome.SourceExcluded -> ImportOutcome.SourceExcluded
    MergeOutcome.Unsupported -> ImportOutcome.Unsupported
    MergeOutcome.NotSelected -> ImportOutcome.NotSelected
    MergeOutcome.Unclear -> ImportOutcome.Unclear
    MergeOutcome.NoReadingSelected -> ImportOutcome.NoReadingSelected
    MergeOutcome.NeedsTitle -> ImportOutcome.NeedsTitle
    MergeOutcome.NeedsCategories -> ImportOutcome.NeedsCategories
    MergeOutcome.NeedsMember -> ImportOutcome.NeedsMember
    MergeOutcome.MissingRecord -> ImportOutcome.MissingRecord
    MergeOutcome.UnknownTime -> ImportOutcome.UnknownTime
    MergeOutcome.NeedsChoice -> ImportOutcome.NeedsChoice
    MergeOutcome.Unstorable -> ImportOutcome.Unstorable
    MergeOutcome.Repeated -> ImportOutcome.Repeated
}
