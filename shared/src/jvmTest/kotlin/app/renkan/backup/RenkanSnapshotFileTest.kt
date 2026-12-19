package app.renkan.backup

import app.renkan.library.storage.BackupSelection
import app.renkan.library.storage.ImportFixture
import app.renkan.library.storage.SnapshotLimits
import app.renkan.library.storage.libraryTest
import app.renkan.library.storage.rawExecute
import app.renkan.library.storage.singleChapterEdition
import app.renkan.library.storage.withLibrary
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class RenkanSnapshotFileTest {
    @Test
    fun onlyChosenFieldsReachTheFileAndAllRowsDecode() = libraryTest { path ->
        val limits = SnapshotLimits(500, 50_000)
        val format = RenkanFormat(CopyLimits(100_000, 2_000, limits), ::JavaDecisionHash)
        withLibrary(path) { db ->
            db.write {
                it.imports.restoreFresh(ImportFixture.attempt(), ImportFixture.restore(), ImportFixture.at)
                it.importEdition(singleChapterEdition("Local", "content://private-document"))
            }
        }
        rawExecute(
            path,
            "INSERT INTO imported_source (collection_id, source_key, label) VALUES ('library-1','42','Search only label')",
            "INSERT INTO imported_saved_search VALUES ('search','library-1','42',1,'Secret search','Query','Filters')",
            "UPDATE imported_chapter SET chapter_key = 'private-key-' || chapter_id",
        )
        withLibrary(path) { db ->
            for (notes in listOf(false, true)) for (searches in listOf(false, true)) {
                val copy = RenkanCopy(manual, db.backupSnapshot(limits, BackupSelection(notes, searches)))
                val bytes = format.bytesOf(copy)
                val text = bytes.decodeToString()
                assertEquals(notes, "A note" in text)
                assertEquals(searches, "Secret search" in text)
                assertEquals(searches, "Search only label" in text)
                for (secret in listOf("content://private-document", "private-key-", "漫画?a=1", "-9223372036854775808")) {
                    assertFalse(secret in text)
                }
                assertEquals(copy, format.read(ByteInput(bytes, step = 7)))
            }
        }
    }
}
