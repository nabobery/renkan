package app.renkan.library.storage

import kotlin.io.path.Path
import kotlin.io.path.exists
import kotlin.io.path.fileSize
import kotlin.io.path.readBytes
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Kills a real child JVM at a known point of an import, then reopens the library in this JVM. */
class LibraryProcessDeathTest {

    private val completeSeed = LibraryCounts(series = 2, editions = 2, chapters = 8, pages = 23, bindings = 10)

    @Test
    fun processKilledInsideTheImportTransactionKeepsTheLastCommittedState() = libraryTest { path ->
        withLibrary(path) { db -> db.write { it.importEdition(SyntheticSeed.standard) } }
        val committed = withLibrary(path) { it.contents() }
        val committedSize = Path(path).fileSize()

        val uncommitted = killChildWhenReady(LibraryImportChild::class.java, LibraryImportChild.BEFORE_COMMIT, path)

        assertTrue(uncommitted.containsAll(committed))
        assertTrue(uncommitted.any { it.contains(SyntheticSeed.collector.seriesTitle) })
        assertTrue(uncommitted.any { it.contains(LibraryImportChild.LARGE_EDITION.seriesTitle) })
        assertEquals(1, uncommitted.count { it.matches(Regex(" *revision \\S+ 2 date=null")) })
        assertTrue(Path(path).fileSize() > committedSize, "Uncommitted pages should have reached the library file")
        assertContentEquals(hotJournalMagic, journal(path).readBytes().copyOf(hotJournalMagic.size))

        withLibrary(path) { db -> assertEquals(committed, db.contents()) }
        assertFalse(journal(path).exists())
        assertEquals(emptyList(), integrityProblems(path))

        withLibrary(path) { db ->
            db.write { writer -> SyntheticSeed.editions.forEach { writer.importEdition(it) } }
            assertEquals(completeSeed, db.counts())
            assertTrue(db.contents().containsAll(committed))
        }
    }

    @Test
    fun processKilledAfterCommitKeepsTheWholeImport() = libraryTest { path ->
        val reported = killChildWhenReady(LibraryImportChild::class.java, LibraryImportChild.AFTER_COMMIT, path)

        assertFalse(journal(path).exists())
        withLibrary(path) { db ->
            assertEquals(reported, db.contents())
            assertEquals(SyntheticSeed.expectedShape(), db.shape())
            assertEquals(completeSeed, db.counts())
        }
        assertEquals(emptyList(), integrityProblems(path))
    }

    private fun journal(path: String) = Path("$path-journal")

    /** The header SQLite writes once a rollback journal must be played back before the file is read. */
    private val hotJournalMagic = intArrayOf(0xd9, 0xd5, 0x05, 0xf9, 0x20, 0xa1, 0x63, 0xd7).map { it.toByte() }.toByteArray()
}
