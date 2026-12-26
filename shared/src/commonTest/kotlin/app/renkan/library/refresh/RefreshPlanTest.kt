package app.renkan.library.refresh

import app.renkan.library.storage.CategoryId
import app.renkan.library.storage.EditionId
import app.renkan.library.storage.SourceInstanceId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RefreshPlanTest {
    private val first = SourceInstanceId("instance-a")
    private val second = SourceInstanceId("instance-b")
    private val shelf = CategoryId("hidden-shelf")
    private val box = CategoryId("hidden-box")

    private fun title(
        id: String,
        instance: SourceInstanceId = first,
        added: Boolean = true,
        removed: Boolean = false,
        excluded: Boolean = false,
        hidden: Set<CategoryId> = emptySet(),
    ) = RefreshCandidate(EditionId(id), instance, added, removed, excluded, hidden)

    private fun ids(groups: List<RefreshGroup>) = groups.map { group -> group.sourceInstance.value to group.editions.map { it.value } }

    @Test
    fun onlyAddedTitlesThatAreNeitherRemovedNorExcludedAreRefreshed() {
        val plan = planRefresh(
            listOf(
                title("kept"),
                title("only-read", added = false),
                title("removed", removed = true),
                title("excluded", excluded = true),
            ),
            includedHidden = emptySet(),
        )

        assertEquals(listOf("instance-a" to listOf("kept")), ids(plan))
    }

    @Test
    fun hiddenTitlesNeedEveryHiddenCategoryOfTheirsIncluded() {
        val candidates = listOf(
            title("visible"),
            title("on-shelf", hidden = setOf(shelf)),
            title("on-both", hidden = setOf(shelf, box)),
        )

        assertEquals(listOf("instance-a" to listOf("visible")), ids(planRefresh(candidates, includedHidden = emptySet())))
        assertEquals(listOf("instance-a" to listOf("on-shelf", "visible")), ids(planRefresh(candidates, includedHidden = setOf(shelf))))
        assertEquals(
            listOf("instance-a" to listOf("on-both", "on-shelf", "visible")),
            ids(planRefresh(candidates, includedHidden = setOf(shelf, box))),
        )
    }

    @Test
    fun anIncludedCategoryTheTitleIsNotInChangesNothing() {
        val plan = planRefresh(listOf(title("on-box", hidden = setOf(box))), includedHidden = setOf(shelf, CategoryId("deleted")))

        assertEquals(emptyList(), plan)
    }

    @Test
    fun titlesAreGroupedBySourceInstanceInAStableOrder() {
        val candidates = listOf(
            title("e3", instance = second),
            title("e2"),
            title("e1", instance = second),
            title("e0"),
        )

        val plan = planRefresh(candidates, includedHidden = emptySet())

        assertEquals(listOf("instance-a" to listOf("e0", "e2"), "instance-b" to listOf("e1", "e3")), ids(plan))
        assertEquals(plan, planRefresh(candidates.reversed(), includedHidden = emptySet()))
    }

    @Test
    fun aResumedRunLeavesOutRecordedTitlesAndEmptyGroups() {
        val candidates = listOf(title("e1"), title("e2"), title("e3", instance = second))

        val plan = planRefresh(candidates, includedHidden = emptySet(), recorded = setOf(EditionId("e1"), EditionId("e3")))

        assertEquals(listOf("instance-a" to listOf("e2")), ids(plan))
    }

    @Test
    fun aTitleListedTwiceIsRefused() {
        assertFailsWith<IllegalArgumentException> {
            planRefresh(listOf(title("e1"), title("e1", instance = second)), includedHidden = emptySet())
        }
    }

    @Test
    fun aTitleIsEligibleExactlyWhenThePlanWouldRefreshIt() {
        val candidates = listOf(
            title("kept"),
            title("only-read", added = false),
            title("removed", removed = true),
            title("excluded", excluded = true),
            title("on-shelf", hidden = setOf(shelf)),
            title("on-both", hidden = setOf(shelf, box)),
        )
        val planned = planRefresh(candidates, includedHidden = setOf(shelf)).flatMap { it.editions }.toSet()

        for (candidate in candidates) assertEquals(candidate.editionId in planned, candidate.isEligible(setOf(shelf)), candidate.editionId.value)
        assertTrue(title("on-both", hidden = setOf(shelf, box)).isEligible(setOf(shelf, box)))
        assertFalse(title("on-both", hidden = setOf(shelf, box)).isEligible(setOf(box)))
    }

    @Test
    fun nothingToRefreshGivesNoGroups() {
        assertEquals(emptyList(), planRefresh(emptyList(), includedHidden = setOf(shelf)))
    }
}
