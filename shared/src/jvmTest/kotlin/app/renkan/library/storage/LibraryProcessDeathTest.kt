package app.renkan.library.storage

import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit.MINUTES
import kotlin.io.path.Path
import kotlin.io.path.exists
import kotlin.io.path.fileSize
import kotlin.io.path.readBytes
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** Kills a real child JVM at a known point of an import, then reopens the library in this JVM. */
class LibraryProcessDeathTest {

    private val completeSeed = LibraryCounts(series = 2, editions = 2, chapters = 8, pages = 23, bindings = 10)

    @Test
    fun processKilledInsideTheImportTransactionKeepsTheLastCommittedState() = libraryTest { path ->
        withLibrary(path) { db -> db.write { it.importEdition(SyntheticSeed.standard) } }
        val committed = withLibrary(path) { it.contents() }
        val committedSize = Path(path).fileSize()

        val uncommitted = killChildWhenReady(LibraryImportChild.BEFORE_COMMIT, path)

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
        val reported = killChildWhenReady(LibraryImportChild.AFTER_COMMIT, path)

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

    /** Returns the lines the child printed before it signalled that it was ready. */
    private fun killChildWhenReady(scenario: String, path: String): List<String> {
        val directory = Path(path).parent
        val argumentFile = directory.resolve("child-$scenario.args")
        argumentFile.writeText(
            listOf("-cp", System.getProperty("java.class.path"), "-Djava.io.tmpdir=$directory")
                .joinToString("\n", transform = ::argumentFileEntry),
        )
        val java = Path(System.getProperty("java.home"), "bin", if (File.separatorChar == '\\') "java.exe" else "java")
        val errors = directory.resolve("child-$scenario.err").toFile()
        val process = ProcessBuilder(java.toString(), "@$argumentFile", LibraryImportChild::class.java.name, scenario, path)
            .redirectError(errors)
            .start()
        try {
            val output = process.inputStream.bufferedReader()
            val lines = CompletableFuture.supplyAsync {
                generateSequence(output::readLine).takeWhile { it != LibraryImportChild.READY }.toList()
            }.get(2, MINUTES)
            check(process.isAlive) { "The child exited before it was ready. ${errors.readText()}" }

            process.destroyForcibly()

            check(process.waitFor(2, MINUTES)) { "The child survived being killed." }
            assertNotEquals(0, process.exitValue())
            return lines
        } finally {
            process.destroyForcibly().waitFor()
        }
    }

    /** Quotes one argument for a Java argument file, where a backslash escapes the next character. */
    private fun argumentFileEntry(argument: String): String =
        "\"" + argument.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
}
