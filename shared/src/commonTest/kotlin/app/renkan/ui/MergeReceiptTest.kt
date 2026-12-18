package app.renkan.ui

import app.renkan.backup.RestoreStatus
import app.renkan.library.storage.ImportCounts
import app.renkan.library.storage.ImportGroup
import app.renkan.library.storage.ImportOutcome
import app.renkan.library.storage.ImportRecord
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Instant

class MergeReceiptTest {
    private fun merged(counts: ImportCounts) = RestoreStatus.Imported(Instant.fromEpochMilliseconds(0), setOf(ImportGroup.Titles), counts, discrepancy = false, isMerge = true)

    @Test
    fun titlesThatWereRemovedHereAreLeftAloneAndChangeNothing() {
        assertEquals(
            listOf(
                "Merged into your library.",
                "Only source names were updated or allowed to show.",
                "Titles · 2 left alone because you removed them here",
            ),
            merged(mapOf(ImportRecord.Title to mapOf(ImportOutcome.Removed to 2))).mergeLines(),
        )
    }

    @Test
    fun aMergeThatStoresTitlesSaysNothingOfSourceNames() {
        assertEquals(
            listOf("Merged into your library.", "Titles · 1 stored, 1 left alone because you removed them here"),
            merged(mapOf(ImportRecord.Title to mapOf(ImportOutcome.Stored to 1, ImportOutcome.Removed to 1))).mergeLines(),
        )
    }

    @Test
    fun textThatCanNotBeKeptSafelyIsNamedSoWhateverItsLength() {
        assertEquals(
            "Details of chapters · 1 stored, 1 with text that can't be kept safely",
            merged(mapOf(ImportRecord.ChapterField to mapOf(ImportOutcome.Stored to 1, ImportOutcome.Unstorable to 1))).mergeLines().last(),
        )
    }
}
