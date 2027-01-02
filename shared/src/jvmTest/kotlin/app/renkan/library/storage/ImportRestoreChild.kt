package app.renkan.library.storage

import app.renkan.catalog.PackageFormat
import app.renkan.library.storage.ImportOutcome.Stored
import kotlin.io.path.Path
import kotlin.io.path.fileSize
import kotlin.system.exitProcess
import kotlinx.coroutines.runBlocking

/**
 * Imports a backup in a separate JVM for [ImportProcessDeathTest], which kills it inside the write or
 * right after the commit. Arguments: the scenario and the library path.
 */
object ImportRestoreChild {

    const val BEFORE_COMMIT = "before-commit"
    const val AFTER_COMMIT = "after-commit"

    /** What the child reports instead of being ready when none of its uncommitted pages reached the library file. */
    const val PAGES_KEPT_IN_MEMORY = "SQLite kept the uncommitted pages in memory (another process held a read lock?)"

    /** Large enough to overflow SQLite's default page cache, so uncommitted pages reach the file. */
    private const val CHAPTERS = 20_000

    fun restore(): FreshRestore {
        val large = ImportFixture.title("/large", chapters = (1..CHAPTERS).map { ImportFixture.chapter("/chapter/$it") })
        fun more(record: ImportRecord, by: Int) = record to ImportFixture.counts.getValue(record) + (Stored to ImportFixture.counts.getValue(record).getValue(Stored) + by)
        return ImportFixture.restore(ImportFixture.titles + large, ImportFixture.counts + more(ImportRecord.Title, 1) + more(ImportRecord.Chapter, CHAPTERS))
    }

    @JvmStatic
    fun main(args: Array<String>): Unit = runBlocking {
        val (scenario, path) = args
        val db = LibraryDatabase.open(path, PackageFormat.Apk)
        val committed = Path(path).fileSize()
        db.write {
            it.imports.restoreFresh(ImportFixture.attempt(), restore(), ImportFixture.at)
            if (scenario == BEFORE_COMMIT) {
                // SQLite writes uncommitted pages out only when it can lock the file for itself, and otherwise keeps them.
                if (Path(path).fileSize() <= committed) {
                    System.err.println(PAGES_KEPT_IN_MEMORY)
                    exitProcess(1)
                }
                waitToBeKilled()
            }
        }
        waitToBeKilled()
    }

    private fun waitToBeKilled(): Nothing {
        println(READY_TO_BE_KILLED)
        System.out.flush()
        awaitKill()
    }
}
