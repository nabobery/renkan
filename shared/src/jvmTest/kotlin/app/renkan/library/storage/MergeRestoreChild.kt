package app.renkan.library.storage

import app.renkan.backup.ReviewedMerge
import app.renkan.backup.T
import app.renkan.backup.chapter
import app.renkan.backup.consenting
import app.renkan.backup.komikku
import app.renkan.backup.series
import app.renkan.catalog.PackageFormat
import kotlinx.coroutines.runBlocking

/** Merges a backup into the library at a path in a separate JVM, which [MergeProcessDeathTest] kills. Takes the arguments of [ImportRestoreChild]. */
object MergeRestoreChild {

    /** Large enough to overflow SQLite's default page cache, so uncommitted pages reach the file. */
    const val CHAPTERS = 20_000

    internal suspend fun merge(path: String): ReviewedMerge = reviewed(
        path, komikku { series(7, "s") { chapter("old"); for (at in 1..CHAPTERS) chapter("c$at") } }, consenting(T),
    )

    @JvmStatic
    fun main(args: Array<String>): Unit = runBlocking {
        val (scenario, path) = args
        val merge = merge(path)
        val db = LibraryDatabase.open(path, PackageFormat.Apk)
        db.write {
            (it as SqlLibraryWriter).merge(merge, mergedAt)
            if (scenario == ImportRestoreChild.BEFORE_COMMIT) waitToBeKilled()
        }
        waitToBeKilled()
    }

    private fun waitToBeKilled(): Nothing {
        println(READY_TO_BE_KILLED)
        System.out.flush()
        awaitKill()
    }
}
