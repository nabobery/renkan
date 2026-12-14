package app.renkan.library.storage

import kotlinx.coroutines.runBlocking

/**
 * Saves a reading position in a separate JVM for [ReadingProcessDeathTest], into a library that
 * holds one chapter. The process prints the progress it sees and then [READY_TO_BE_KILLED], and
 * waits until the test kills it. Arguments: the scenario and the library path.
 */
object ReadingPositionChild {

    const val BEFORE_COMMIT = "position-before-commit"
    const val AFTER_COMMIT = "position-after-commit"

    /** The position the child saves: a quarter into the last page. */
    const val OFFSET = 0.25

    @JvmStatic
    fun main(args: Array<String>): Unit = runBlocking {
        val (scenario, path) = args
        val db = LibraryDatabase.open(path)
        val chapterId = db.read { reader -> reader.series().flatMap { reader.editions(it.id) }.flatMap { reader.chapters(it.id) } }.single().id
        val revision = db.read { it.manifestRevisions(chapterId).last() }
        val update = ReadingPositionUpdate(
            chapterId,
            generation = 0,
            revisionId = revision.id,
            position = ReadingPosition(PageAnchor(revision.pages.last().id, OFFSET), ReadingMode.Continuous, ReadingDirection.TopToBottom),
        )
        when (scenario) {
            BEFORE_COMMIT -> db.write { writer ->
                report(writer.saveReadingPosition(update))
                awaitKill()
            }
            AFTER_COMMIT -> {
                db.write { it.saveReadingPosition(update) }
                report(db.read { it.readingProgress(chapterId) })
                awaitKill()
            }
            else -> error("Unknown scenario $scenario")
        }
    }

    private fun report(progress: ReadingProgress) {
        println(progress)
        println(READY_TO_BE_KILLED)
        System.out.flush()
    }
}
