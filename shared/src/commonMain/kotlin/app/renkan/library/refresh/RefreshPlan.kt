package app.renkan.library.refresh

import app.renkan.library.storage.CategoryId
import app.renkan.library.storage.EditionId
import app.renkan.library.storage.SourceInstanceId

/**
 * What a refresh needs to know about one title from a source. [hiddenCategories] are the hidden categories it
 * belongs to; a title in any hidden category is hidden.
 */
data class RefreshCandidate(
    val editionId: EditionId,
    val sourceInstance: SourceInstanceId,
    val added: Boolean,
    val removed: Boolean,
    val excluded: Boolean,
    val hiddenCategories: Set<CategoryId> = emptySet(),
) {
    /** Whether a run refreshes the title: added, not removed, not excluded, and every hidden category of it in [includedHidden]. */
    fun isEligible(includedHidden: Set<CategoryId>): Boolean =
        added && !removed && !excluded && includedHidden.containsAll(hiddenCategories)
}

/** Titles of one source instance, refreshed one after another. */
data class RefreshGroup(val sourceInstance: SourceInstanceId, val editions: List<EditionId>)

/**
 * Chooses the titles a run refreshes, grouped by source instance. A title is eligible when it is added, not
 * removed, not excluded, and every hidden category it belongs to is in [includedHidden]. Titles in [recorded]
 * already have a result in the run being resumed and are left out. Groups are in order of instance ID and titles
 * in order of edition ID, so a resumed run goes on in the same order.
 *
 * @throws IllegalArgumentException when two candidates name one edition.
 */
fun planRefresh(
    candidates: List<RefreshCandidate>,
    includedHidden: Set<CategoryId>,
    recorded: Set<EditionId> = emptySet(),
): List<RefreshGroup> {
    require(candidates.map { it.editionId }.toSet().size == candidates.size) { "Each title is a candidate once." }
    return candidates
        .filter { it.isEligible(includedHidden) && it.editionId !in recorded }
        .groupBy { it.sourceInstance }
        .map { (instance, titles) -> RefreshGroup(instance, titles.map { it.editionId }.sortedBy { it.value }) }
        .sortedBy { it.sourceInstance.value }
}
