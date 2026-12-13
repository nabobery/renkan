package app.renkan.library.storage

import kotlinx.coroutines.runBlocking

/**
 * Imports the seed in a separate JVM for [LibraryProcessDeathTest].
 *
 * The process prints the library contents it sees and then a marker, and waits on standard input
 * until the test kills it. Arguments: the scenario and the library path.
 */
object LibraryImportChild {

    const val BEFORE_COMMIT = "before-commit"
    const val AFTER_COMMIT = "after-commit"
    const val READY = "ready-to-be-killed"

    /** Large enough to overflow SQLite's default page cache, so uncommitted pages reach the file. */
    val LARGE_EDITION = LocalEditionImport(
        seriesTitle = "Large uncommitted import",
        editionName = null,
        containerReference = null,
        chapters = listOf(LocalChapterImport("large/chapter.cbz", null, null, (1..50_000).map { "page-$it.png" }.asPages())),
    )

    @JvmStatic
    fun main(args: Array<String>): Unit = runBlocking {
        val (scenario, path) = args
        val db = LibraryDatabase.open(path)
        when (scenario) {
            BEFORE_COMMIT -> db.write { writer ->
                writer.importEdition(SyntheticSeed.collector)
                writer.importEdition(standardWithAnExtraPage())
                writer.importEdition(LARGE_EDITION)
                report(writer)
                awaitKill()
            }
            AFTER_COMMIT -> {
                db.write { writer -> SyntheticSeed.editions.forEach { writer.importEdition(it) } }
                db.read { reader -> report(reader) }
                awaitKill()
            }
            else -> error("Unknown scenario $scenario")
        }
    }

    private fun standardWithAnExtraPage(): LocalEditionImport {
        val standard = SyntheticSeed.standard
        val first = standard.chapters[0]
        return standard.copy(chapters = listOf(first.copy(pages = (first.pageNames + "4.png").asPages())) + standard.chapters.drop(1))
    }

    private fun report(reader: LibraryReader) {
        reader.describe(withIds = true).forEach(::println)
        println(READY)
        System.out.flush()
    }

    private fun awaitKill(): Nothing {
        System.`in`.read()
        error("Standard input closed before the test killed this process.")
    }
}
