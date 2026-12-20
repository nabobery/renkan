package app.renkan.library.storage

import androidx.sqlite.SQLiteException
import app.renkan.activation.Sha256
import app.renkan.backup.ByteInput
import app.renkan.backup.CopyLimits
import app.renkan.backup.RenkanCopy
import app.renkan.backup.RenkanFormat
import app.renkan.backup.TestDecisionHash
import app.renkan.backup.bytesOf
import app.renkan.backup.manual
import app.renkan.source.SourceQuery
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class RecoveryStorageTest {
    private val limits = SnapshotLimits(500, 50_000)
    private val all = BackupSelection(notes = true, searches = true)
    private val attempt = RecoveryAttempt("recover", Sha256("a".repeat(64)))

    @Test
    fun everySelectionRoundTripsWithReceiptsAndInactiveSearches() = libraryTest { path ->
        withLibrary(path) { db ->
            db.write {
                it.imports.restoreFresh(ImportFixture.attempt(), ImportFixture.restore(), ImportFixture.at)
                it.importEdition(singleChapterEdition("Local", "private", SourceReference("site", "key")))
            }
        }
        SourceLinkFixture.addSecondCollection(path)
        rawExecute(
            path,
            "INSERT INTO imported_saved_search VALUES ('search','library-1','7',1,'Secret','Query','Filters')",
            "UPDATE import_receipt SET applied_at = -1 WHERE attempt_id = 'second'",
        )
        val format = RenkanFormat(CopyLimits(100_000, 10_000, limits), ::TestDecisionHash)
        for (notes in listOf(false, true)) for (searches in listOf(false, true)) {
            val selection = BackupSelection(notes, searches)
            val rows = withLibrary(path) { it.backupSnapshot(limits, selection) }
            val copy = format.read(ByteInput(format.bytesOf(RenkanCopy(manual, rows))))
            val target = "$path-$notes-$searches"
            withLibrary(target) { db ->
                assertEquals(RecoveryResult.Applied, db.recover(attempt, copy, limits, ImportFixture.at))
            }
            withLibrary(target) { db ->
                assertEquals(RecoveryResult.Applied, db.recoveryResult(attempt))
                assertEquals(RecoveryResult.Applied, db.recover(attempt, copy, limits, ImportFixture.at))
                assertEquals(RecoveryResult.Conflict, db.recoveryResult(attempt.copy(digest = Sha256("b".repeat(64)))))
                assertEquals(RecoveryResult.Occupied, db.recover(attempt.copy(id = "later"), copy, limits, ImportFixture.at))
                assertEquals(rows, db.backupSnapshot(limits, all))
                assertEquals(withLibrary(path) { it.backupSnapshot(limits) }, db.backupSnapshot(limits))
            }
            withRawConnection(target) { db ->
                for (table in listOf("local_file_binding", "source_instance", "imported_source", "imported_saved_search")) {
                    assertEquals(0, db.long("SELECT count(*) FROM $table"), table)
                }
                assertEquals(1, db.long("SELECT count(*) FROM recovery_receipt"))
            }
            assertEquals(emptyList(), integrityProblems(target))
        }
    }

    @Test
    fun localSearchAndRecoveredSearchNeverShareAnOriginOrBecomeActiveTogether() = libraryTest { path ->
        val source = SourceLinkFixture.addSources(path).first()
        val incoming = BackupRow(BackupTable.Search, listOf("old", 1L, "Title", "restored"))
        withLibrary(path) { db ->
            db.write { it.remote.saveSearch(source, "Title", SourceQuery.Search("live")) }
            val local = db.backupSnapshot(limits, all).single { it.kind == BackupTable.Search }
            val conflicting = BackupRow(BackupTable.Search, listOf(local["id"], 1L, "Title", "restored"))
            assertEquals(RecoveryResult.Occupied, db.recover(attempt, RenkanCopy(manual, listOf(conflicting)), limits, ImportFixture.at))
            assertEquals(null, db.recoveryResult(attempt))
            assertEquals(RecoveryResult.Applied, db.recover(attempt, RenkanCopy(manual, listOf(incoming)), limits, ImportFixture.at))
            val searches = db.backupSnapshot(limits, all).filter { it.kind == BackupTable.Search }
            assertEquals(listOf("restored", "live"), searches.map { it["query"] })
            assertEquals(2, searches.map { it["origin"] }.distinct().size)
        }
        assertEquals(listOf("live"), query(path, "SELECT query FROM saved_search"))
    }

    @Test
    fun hiddenImportedMembersStayOutOfSameTitleWarningsAfterRecovery() = libraryTest { path ->
        val titles = listOf(
            ImportFixture.title("hidden", mustStayHidden = true, categories = setOf(1)),
            ImportFixture.title("visible"),
            ImportFixture.hiddenNonmember,
        )
        val counts = mapOf(
            ImportRecord.Title to 2, ImportRecord.Nonmember to 1, ImportRecord.Category to 3,
            ImportRecord.Assignment to 3, ImportRecord.Chapter to 1, ImportRecord.Reading to 1,
        ).mapValues { mapOf(ImportOutcome.Stored to it.value) }
        val rows = withLibrary(path) { db ->
            db.write { it.imports.restoreFresh(ImportFixture.attempt(), ImportFixture.restore(titles, counts), ImportFixture.at) }
            db.backupSnapshot(limits)
        }
        val editions = rows.filter { it.kind == BackupTable.ImportedEdition }.map { EditionId(it["edition_id"] as String) }
        withLibrary("$path-target") { db ->
            assertEquals(RecoveryResult.Applied, db.recover(attempt, RenkanCopy(manual, rows), limits, ImportFixture.at))
            db.read { reader ->
                assertEquals(listOf(true, true, false), editions.map { reader.edition(it)?.added })
                assertEquals(listOf(true, false, true), editions.map { reader.editionHidden(it) })
                assertEquals(listOf(editions[1]), reader.remote.editionsTitled("  SAME title "))
            }
        }
    }

    @Test
    fun aSearchOnlyRecoveryBlocksAnotherAttemptBeforeReadingItsFile() = libraryTest { path ->
        val incoming = BackupRow(BackupTable.Search, listOf("old", 1L, "Title", "restored"))
        withLibrary(path) { db ->
            assertEquals(RecoveryResult.Applied, db.recover(attempt, RenkanCopy(manual, listOf(incoming)), limits, ImportFixture.at))
            assertEquals(RecoveryResult.Applied, db.checkRecovery(attempt))
            assertEquals(RecoveryResult.Occupied, db.checkRecovery(attempt.copy(id = "later")))
        }
    }

    @Test
    fun oversizedTextIsRefusedBeforeTheFirstInsert() = libraryTest { path ->
        val copy = RenkanCopy(manual, listOf(BackupRow(BackupTable.Series, listOf("s", "本📖", null))))
        withLibrary(path) {}
        rawExecute(path, "CREATE TRIGGER no_insert BEFORE INSERT ON series BEGIN SELECT RAISE(ABORT, 'unexpected write'); END")
        withLibrary(path) { db ->
            assertFailsWith<SnapshotTooLargeException> { db.recover(attempt, copy, SnapshotLimits(1, 7), ImportFixture.at) }
            assertEquals(null, db.recoveryResult(attempt))
        }
        rawExecute(path, "DROP TRIGGER no_insert")
        withLibrary(path) { db ->
            assertEquals(RecoveryResult.Applied, db.recover(attempt, copy, SnapshotLimits(1, 8), ImportFixture.at))
        }
    }

    @Test
    fun occupiedTargetOrChangedReadBackLeavesNoReceipt() = libraryTest { path ->
        val copy = RenkanCopy(manual, listOf(BackupRow(BackupTable.Series, listOf("series", "Book", null))))
        withLibrary(path) { db -> assertEquals(null, db.recoveryResult(attempt)) }
        rawExecute(path, "CREATE TRIGGER change_title AFTER INSERT ON series BEGIN UPDATE series SET title = 'Changed'; END")
        withLibrary(path) { db ->
            assertFailsWith<IllegalStateException> { db.recover(attempt, copy, limits, ImportFixture.at) }
            assertEquals(null, db.recoveryResult(attempt))
            assertEquals(emptyList(), db.backupSnapshot(limits))
        }
        rawExecute(path, "DROP TRIGGER change_title", "CREATE TRIGGER no_receipt BEFORE INSERT ON recovery_receipt BEGIN SELECT RAISE(ABORT, 'stop'); END")
        withLibrary(path) { db ->
            assertFailsWith<SQLiteException> { db.recover(attempt, copy, limits, ImportFixture.at) }
            assertEquals(null, db.recoveryResult(attempt))
            assertEquals(emptyList(), db.backupSnapshot(limits))
            db.write { it.importEdition(singleChapterEdition("Concurrent", "other")) }
            val before = db.backupSnapshot(limits)
            assertEquals(RecoveryResult.Occupied, db.recover(attempt, copy, limits, ImportFixture.at))
            assertEquals(null, db.recoveryResult(attempt))
            assertEquals(before, db.backupSnapshot(limits))
        }
    }
}
