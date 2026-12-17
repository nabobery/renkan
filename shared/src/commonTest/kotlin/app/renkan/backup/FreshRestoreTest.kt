package app.renkan.backup

import app.renkan.library.storage.FreshRestore
import app.renkan.library.storage.ImportGroup
import app.renkan.library.storage.ImportOutcome
import app.renkan.library.storage.ImportOutcome.*
import app.renkan.library.storage.ImportRecord.*
import app.renkan.library.storage.ImportedHistoryFacts
import app.renkan.library.storage.ImportedReadingFacts
import app.renkan.library.storage.NothingToImportException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class FreshRestoreTest {
    @Test
    fun receiptOutcomesCoverEveryReasonExactlyOnce() {
        val ofMergesOnly = setOf(
            ImportOutcome.Changed, ImportOutcome.Unchanged, ImportOutcome.KeptLocal, ImportOutcome.Partial, ImportOutcome.Linked, ImportOutcome.Removed, ImportOutcome.SourceExcluded,
        )
        assertEquals(ImportOutcome.entries.toSet() - Stored - ofMergesOnly, Omission.entries.map { it.outcome }.toSet())
        Omission.entries.forEach { assertEquals(it.name, it.outcome.name) }
    }

    @Test
    fun mappingDoesNotBorrowThePreparationsJobOrItsSelection() = decoding {
        val contents = sample()
        val groups = SupportedGroups.toMutableSet()
        val shown = previewOf(contents, PreviewSelection(groups), emptyList()).copy(selection = PreviewSelection(groups))
        val prepared = CompletableDeferred<FreshRestore>()
        launch {
            prepared.complete(freshRestoreOf(contents, shown, BackupLimits()))
            cancel()
            assertFailsWith<CancellationException> { freshRestoreOf(contents, shown, BackupLimits()) }
        }.join()
        groups.clear()
        assertEquals(2, prepared.await().titles.single().chapters.count { it.facts.reading != null })
    }

    @Test
    fun onlyAdmittedFactsContributeLabels() = decoding {
        val contents = androidContents(decoded {
            source(1, "Used"); source(2, "Unused"); source(3, "Search")
            series(1, "included")
            series(2, "blocked") { varint(17, 404) }
            generatedSearch(3)
        })
        val shown = previewOf(contents, PreviewSelection(DefaultGroups), emptyList())
        val restore = freshRestoreOf(contents, shown, BackupLimits())
        assertEquals(mapOf("1" to "Used"), restore.sourceLabels)
    }

    @Test
    fun everyReadBookmarkAndPageCombinationPreservesItsWrittenValues() = decoding {
        val flags = listOf(null, false, true)
        val cases = buildList {
            for (read in flags) for (bookmark in flags) for (page in listOf(null, -1L, 0L, 1L)) {
                add(ImportedReadingFacts(read, bookmark, page))
            }
        }
        val contents = androidContents(decoded {
            series(1, "a") {
                cases.forEachIndexed { i, fields ->
                    chapter("$i") {
                        fields.isRead?.let { varint(4, if (it) 1 else 0) }
                        fields.isBookmarked?.let { varint(5, if (it) 1 else 0) }
                        fields.lastPage?.let { varint(6, it) }
                    }
                }
            }
        })
        for (selected in listOf(true, false)) {
            val groups = if (selected) DefaultGroups else DefaultGroups - PreviewGroup.Reading
            val shown = previewOf(contents, PreviewSelection(groups), emptyList())
            val restore = freshRestoreOf(contents, shown, BackupLimits())
            val rows = restore.titles.single().chapters
            assertEquals(36, rows.size)
            assertEquals(mapOf((if (selected) Stored else NotSelected) to 24), restore.counts[Reading])
            assertEquals(if (selected) null else mapOf(NotSelected to 20), restore.counts[ChapterField])
            cases.forEachIndexed { i, fields ->
                assertEquals(fields.takeIf { selected && it != ImportedReadingFacts() }, rows[i].facts.reading)
            }
        }
    }

    private suspend fun sample(limits: BackupLimits = BackupLimits()) = androidContents(decoded(AndroidBackupApp.Komikku) {
        category("A", 0)
        series(7, "t") {
            varint(17, 0); varint(17, 0); varint(109, 0)
            chapter("a") { varint(4, 0); varint(5, 0); varint(6, 0); varint(12, 0) }
            chapter("b") { varint(5, 1) }
            message(104) { text(1, "a"); varint(2, 0) }
            message(104) { text(1, "b"); varint(2, 31); varint(3, 0) }
        }
    }, limits = limits)

    @Test
    fun defaultsHavePresenceButDoNotAddAReadingRecord() = decoding {
        val contents = sample()
        val shown = previewOf(contents, PreviewSelection(SupportedGroups), emptyList())
        val expected = mapOf(
            Title to mapOf(Stored to 1),
            TitleField to mapOf(Unsupported to 1),
            Category to mapOf(Stored to 1),
            Assignment to mapOf(Stored to 1, Repeated to 1),
            Chapter to mapOf(Stored to 2),
            ChapterField to mapOf(Unsupported to 1),
            Reading to mapOf(Stored to 1),
            History to mapOf(Stored to 1, UnknownTime to 1),
        )
        assertEquals(expected, shown.importCounts())
        assertEquals(ImportGroup.entries.toSet(), shown.importGroups())
        val restore = freshRestoreOf(contents, shown, BackupLimits())
        assertEquals(expected, restore.counts)
        val title = restore.titles.single()
        assertNull(title.facts.isInLibrary)
        assertTrue(title.added)
        val (a, b) = title.chapters.map { it.facts }
        assertEquals(ImportedReadingFacts(false, false, 0), a.reading)
        assertNull(a.history)
        assertEquals(ImportedReadingFacts(isBookmarked = true), b.reading)
        assertEquals(ImportedHistoryFacts(31, 0), b.history)
        assertFailsWith<IllegalStateException> { restore.titles.iterator() }
    }

    @Test
    fun aDifferentOmissionWithTheSameStoredTotalsIsRefused() = decoding {
        val contents = sample()
        val shown = previewOf(contents, PreviewSelection(DefaultGroups), emptyList())
        val changed = shown.copy(assignments = RecordCount(2, 1, mapOf(Omission.NeedsChoice to 1)))
        assertFailsWith<IllegalStateException> { freshRestoreOf(contents, changed, BackupLimits()) }
    }

    @Test
    fun rowBudgetIsCheckedBeforeMappingEvenForPreviouslyDecodedContents() = decoding {
        suspend fun prepare(limit: Int): FreshRestore {
            val limits = BackupLimits(maxRecords = limit)
            val contents = sample(limits)
            val shown = previewOf(contents, PreviewSelection(DefaultGroups), emptyList())
            return freshRestoreOf(contents, shown, limits)
        }
        assertEquals(BackupProblem.TooManyRecords(7), assertFailsWith<BackupRejection> { prepare(7) }.problem)
        assertEquals(1, prepare(8).titles.count())
    }

    @Test
    fun preparationRequiresTheLimitsUsedForSearchValidationEvenWhenAllRowsFit() = decoding {
        val limits = BackupLimits(maxRecords = 10)
        val decoded = decoded(AndroidBackupApp.Komikku, limits) {
            category("A", 0)
            generatedSearch(3, query = "Q", filters = "[]")
        }
        val smaller = limits.copy(maxRecords = 2)
        assertEquals(BackupProblem.TooManyRecords(2), assertFailsWith<BackupRejection> {
            androidContents(decoded, limits = smaller)
        }.problem)
        val contents = androidContents(decoded, limits = limits)
        val shown = previewOf(contents, PreviewSelection(SupportedGroups), emptyList())
        assertEquals(1, freshRestoreOf(contents, shown, limits.copy()).searches.size)
        assertFailsWith<IllegalArgumentException> { freshRestoreOf(contents, shown, smaller) }
        assertFailsWith<IllegalArgumentException> { freshRestoreOf(contents, shown, limits.copy(maxTextBytes = 1)) }
    }

    @Test
    fun unsafeSourceDefinitionsAreReportedEvenWithoutReferences() = decoding {
        val contents = androidContents(decoded {
            category("A", 0)
            source(1, "bad\u0000name")
            source(2, "a".repeat(257))
            source(3, "Unused")
        })
        val shown = previewOf(contents, PreviewSelection(DefaultGroups), emptyList())
        assertEquals(0, shown.unnamedReferences)
        assertEquals(listOf(BackupLoss(BackupGroup.Sources, "name", LossReason.MissingLabel, 2)), shown.losses)
        assertFalse("bad" in shown.toString())
    }

    @Test
    fun unselectedReadingCountsOnlyExplicitDefaultsOutsideActionableTuples() = decoding {
        val contents = sample()
        val groups = (DefaultGroups - PreviewGroup.Reading).toMutableSet()
        val shown = previewOf(contents, PreviewSelection(groups), null)
        val restore = freshRestoreOf(contents, shown, BackupLimits())
        groups.add(PreviewGroup.Reading)
        assertEquals(mapOf(NotSelected to 3, Unsupported to 1), restore.counts[ChapterField])
        assertEquals(mapOf(NotSelected to 1), restore.counts[Reading])
        assertTrue(restore.titles.single().chapters.all { it.facts.reading == null })
    }

    @Test
    fun omittedParentsHaveNoFieldCountsAndSearchesCannotStandAlone() = decoding {
        val contents = androidContents(decoded {
            series(1, "t") { varint(17, 99); text(3, "bad\u0000"); chapter("c") { varint(6, 0) } }
            message(600) { text(1, "s") }
        })
        val shown = previewOf(contents, PreviewSelection(SupportedGroups), emptyList())
        assertFalse(shown.hasFreshContent)
        assertTrue(shown.titleFields.isEmpty() && shown.chapterFields.isEmpty())
        assertEquals(mapOf(Omission.Unclear to 1), shown.chapters.omitted)
        assertEquals(mapOf(Stored to 1), shown.importCounts()[SavedSearch])
        assertFailsWith<NothingToImportException> { freshRestoreOf(contents, shown, BackupLimits()) }
    }
}
