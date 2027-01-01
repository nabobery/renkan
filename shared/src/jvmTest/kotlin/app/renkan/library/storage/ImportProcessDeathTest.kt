package app.renkan.library.storage

import kotlin.io.path.Path
import kotlin.io.path.exists
import kotlin.io.path.fileSize
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Kills a real child JVM during or after an import, then makes the same attempt again in this JVM. */
class ImportProcessDeathTest {

    @Test
    fun processKilledInsideTheImportLeavesNothingAndTheAttemptCanBeMadeAgain() = libraryTest { path ->
        withLibrary(path) {}
        val emptySize = Path(path).fileSize()

        killChildWhenReady(ImportRestoreChild::class.java, ImportRestoreChild.BEFORE_COMMIT, path)
        assertTrue(Path(path).fileSize() > emptySize, "Uncommitted pages should have reached the library file")
        assertTrue(Path("$path-journal").exists())

        withLibrary(path) { db ->
            assertEquals(true to emptyList(), db.read { it.imports.isFresh() to it.imports.receipts() })
            assertEquals(emptyList(), libraryRows(path))
            db.restore()
            assertEquals(20_006, libraryRows(path).count { it.startsWith("imported_chapter|") })
        }
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun aChildWhoseInputEndsBeforeTheKillLandsLeavesItsUncommittedPagesInTheFile() = libraryTest { path ->
        withLibrary(path) {}
        val emptySize = Path(path).fileSize()

        val exit = endInputWhenReady(ImportRestoreChild::class.java, ImportRestoreChild.BEFORE_COMMIT, path)
        assertTrue(Path(path).fileSize() > emptySize, "Uncommitted pages should have stayed in the library file")
        assertTrue(Path("$path-journal").exists())
        assertEquals(INPUT_ENDED, exit)

        withLibrary(path) { db ->
            assertEquals(true to emptyList(), db.read { it.imports.isFresh() to it.imports.receipts() })
            assertEquals(emptyList(), libraryRows(path))
        }
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun processKilledAfterTheCommitKeepsTheImportAndItsReceipt() = libraryTest { path ->
        withLibrary(path) {}
        killChildWhenReady(ImportRestoreChild::class.java, ImportRestoreChild.AFTER_COMMIT, path)

        val receipt = withLibrary(path) { db -> db.read { it.imports.receipts().single() } }
        val stored = libraryRows(path)
        assertEquals(ImportReceipt(ImportFixture.attempt(), ImportFixture.at, ImportRestoreChild.restore().counts), receipt)
        assertEquals(20_006, stored.count { it.startsWith("imported_chapter|") })

        assertEquals(receipt, withLibrary(path) { it.restore() })
        assertEquals(stored, libraryRows(path))
        assertEquals(emptyList(), integrityProblems(path))
    }

    private suspend fun LibraryDatabase.restore() =
        write { it.imports.restoreFresh(ImportFixture.attempt(), ImportRestoreChild.restore(), ImportFixture.at) }
}
