package app.renkan.library.storage

import app.renkan.catalog.PackageFormat
import kotlin.time.Instant
import kotlinx.coroutines.runBlocking

/**
 * Saves a reading position, completes the chapter or starts it over in a separate JVM for
 * [ReadingProcessDeathTest], in a library that holds one chapter. The process prints the progress it sees and then [READY_TO_BE_KILLED], and
 * waits until the test kills it. Arguments: the scenario and the library path.
 */
object ReadingPositionChild {

    const val BEFORE_COMMIT = "position-before-commit"
    const val AFTER_COMMIT = "position-after-commit"
    const val COMPLETION_BEFORE_COMMIT = "completion-before-commit"
    const val COMPLETION_AFTER_COMMIT = "completion-after-commit"
    const val RESET_BEFORE_COMMIT = "reset-before-commit"
    const val RESET_AFTER_COMMIT = "reset-after-commit"

    /** The position the child saves: a quarter into the last page. */
    const val OFFSET = 0.25

    /** When the child's saves say the chapter was read, later than any time the test itself records. */
    val READ_AT: Instant = Instant.fromEpochMilliseconds(4_000_000_000_000)

    @JvmStatic
    fun main(args: Array<String>): Unit = runBlocking {
        val (scenario, path) = args
        val db = LibraryDatabase.open(path, PackageFormat.Apk)
        val chapterId = db.read { reader -> reader.series().flatMap { reader.editions(it.id) }.flatMap { reader.chapters(it.id) } }.single().id
        val revision = db.read { it.manifestRevisions(chapterId).last() }
        val update = ReadingPositionUpdate(
            chapterId,
            generation = 0,
            revisionId = revision.id,
            position = ReadingPosition(PageAnchor(revision.pages.last().id, OFFSET), ReadingMode.TwoPages, ReadingDirection.RightToLeft),
            readAt = READ_AT,
        )
        val generation = db.read { it.readingProgress(chapterId) }.generation
        val completion = update.copy(generation = generation, completed = true)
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
            COMPLETION_BEFORE_COMMIT -> db.write { writer ->
                report(writer.saveReadingPosition(completion))
                awaitKill()
            }
            COMPLETION_AFTER_COMMIT -> {
                db.write { it.saveReadingPosition(completion) }
                report(db.read { it.readingProgress(chapterId) })
                awaitKill()
            }
            RESET_BEFORE_COMMIT -> db.write { writer ->
                report(writer.resetReading(chapterId, generation))
                awaitKill()
            }
            RESET_AFTER_COMMIT -> {
                db.write { it.resetReading(chapterId, generation) }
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
