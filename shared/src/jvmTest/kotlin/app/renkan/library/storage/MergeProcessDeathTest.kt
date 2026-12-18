package app.renkan.library.storage

import app.renkan.backup.chapter
import app.renkan.backup.series
import kotlin.io.path.Path
import kotlin.io.path.exists
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Kills a real child JVM during or after a merge. The library then has all of it or none, and tells which by the attempt. */
class MergeProcessDeathTest {
    private suspend fun seeded(path: String) = seed(path) { series(7, "s") { chapter("old") } }

    private fun chapters(path: String) = query(path, "SELECT count(*) FROM imported_chapter").single().toInt()

    @Test
    fun aMergeKilledBeforeItsCommitLeavesTheLibraryAndCanBeMadeAgain() = libraryTest { path ->
        seeded(path)
        val before = libraryRows(path)
        val merge = MergeRestoreChild.merge(path)
        killChildWhenReady(MergeRestoreChild::class.java, ImportRestoreChild.BEFORE_COMMIT, path)
        assertTrue(Path("$path-journal").exists())
        withLibrary(path) { db -> assertEquals(null, db.read { it.imports.receipt(merge.attempt.id) }) }
        assertEquals(before, libraryRows(path))
        written(path, merge)
        assertEquals(1 + MergeRestoreChild.CHAPTERS, chapters(path))
    }

    @Test
    fun aMergeKilledAfterItsCommitIsFoundByItsAttemptAndNotMadeTwice() = libraryTest { path ->
        seeded(path)
        val merge = MergeRestoreChild.merge(path)
        killChildWhenReady(MergeRestoreChild::class.java, ImportRestoreChild.AFTER_COMMIT, path)
        val receipt = assertNotNull(withLibrary(path) { db -> db.read { it.imports.receipt(merge.attempt.id) } })
        assertEquals(merge.attempt to merge.counts, receipt.attempt to receipt.counts)
        val stored = libraryRows(path)
        assertEquals(1 + MergeRestoreChild.CHAPTERS, chapters(path))
        assertEquals(receipt, withLibrary(path) { it.writeMerge(merge, ImportFixture.at) })
        assertEquals(stored, libraryRows(path))
        assertEquals(emptyList(), integrityProblems(path))
    }
}
