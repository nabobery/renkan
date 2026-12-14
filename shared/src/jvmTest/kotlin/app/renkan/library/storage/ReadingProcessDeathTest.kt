package app.renkan.library.storage

import kotlin.test.Test
import kotlin.test.assertEquals

/** Kills a real child JVM while it saves a reading position, then reopens the library in this JVM. */
class ReadingProcessDeathTest {

    private val pages = (1..3).map { LocalPageImport("$it.png", it - 1, it.toString().repeat(64), size = PageSize(1200, 30_000, 1000)) }

    /** Imports one chapter and commits a position halfway into its first page. Returns that progress. */
    private suspend fun prepare(path: String): ReadingProgress = withLibrary(path) { db ->
        val chapter = db.write {
            it.importEdition(LocalEditionImport("Strip", null, null, listOf(LocalChapterImport("local/Strip.cbz", "1", null, pages))))
        }.chapters.single()
        val revision = db.read { it.manifestRevisions(chapter.chapterId).last() }
        val position = ReadingPosition(PageAnchor(revision.pages.first().id, 0.5), ReadingMode.Continuous, ReadingDirection.TopToBottom)
        db.write { it.saveReadingPosition(ReadingPositionUpdate(chapter.chapterId, 0, revision.id, position)) }
    }

    private suspend fun progress(path: String): ReadingProgress = withLibrary(path) { db ->
        val chapterId = db.read { reader -> reader.series().flatMap { reader.editions(it.id) }.flatMap { reader.chapters(it.id) } }.single().id
        db.read { it.readingProgress(chapterId) }
    }

    @Test
    fun processKilledBeforeThePositionCommitsKeepsThePreviousPosition() = libraryTest { path ->
        val committed = prepare(path)
        val history = history(path)

        val seen = killChildWhenReady(ReadingPositionChild::class.java, ReadingPositionChild.BEFORE_COMMIT, path)

        assertEquals(1, seen.count { it.contains("offset=${ReadingPositionChild.OFFSET}") && it.contains("position=ReadingPosition") })
        assertEquals(committed, progress(path))
        assertEquals(1, history.size)
        assertEquals(history, history(path))
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun processKilledAfterThePositionCommitsKeepsTheNewPosition() = libraryTest { path ->
        val committed = prepare(path)

        val seen = killChildWhenReady(ReadingPositionChild::class.java, ReadingPositionChild.AFTER_COMMIT, path)

        val restored = progress(path)
        assertEquals(listOf(restored.toString()), seen)
        val lastPage = withLibrary(path) { db -> db.read { it.manifestRevisions(restored.chapterId).last() }.pages.last() }
        assertEquals(PageAnchor(lastPage.id, ReadingPositionChild.OFFSET), restored.position?.anchor)
        assertEquals(ReadingMode.TwoPages to ReadingDirection.RightToLeft, restored.position?.let { it.mode to it.direction })
        assertEquals(restored.position?.anchor, restored.furthest)
        assertEquals(committed.generation, restored.generation)
        assertEquals(listOf("${restored.chapterId.value}|${ReadingPositionChild.READ_AT.toEpochMilliseconds()}"), history(path))
        assertEquals(emptyList(), integrityProblems(path))
    }

    /** Imports one chapter, saves a position and completes it. Returns that progress. */
    private suspend fun prepareCompleted(path: String): ReadingProgress {
        val positioned = prepare(path)
        return withLibrary(path) { db ->
            val revision = db.read { it.manifestRevisions(positioned.chapterId).last() }
            db.write { it.saveReadingPosition(ReadingPositionUpdate(positioned.chapterId, 0, revision.id, positioned.position!!, completed = true)) }
        }
    }

    /** The chapter's history rows, as `chapter|read_at`. */
    private fun history(path: String): List<String> = withRawConnection(path) { it.rows("SELECT chapter_id, read_at FROM reading_history") }

    private fun completions(path: String): Long = withRawConnection(path) { it.long("SELECT count(*) FROM chapter_completion") }

    @Test
    fun processKilledBeforeTheCompletionCommitsLeavesPositionFurthestAndCompletionAllOld() = libraryTest { path ->
        val committed = prepare(path)
        val history = history(path)

        val seen = killChildWhenReady(ReadingPositionChild::class.java, ReadingPositionChild.COMPLETION_BEFORE_COMMIT, path)

        assertEquals(1, seen.count { it.contains("completed=true") })
        assertEquals(committed, progress(path))
        assertEquals(false, committed.completed)
        assertEquals(0, completions(path))
        assertEquals(history, history(path))
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun processKilledAfterTheCompletionCommitsLeavesPositionFurthestAndCompletionAllNew() = libraryTest { path ->
        val committed = prepare(path)

        val seen = killChildWhenReady(ReadingPositionChild::class.java, ReadingPositionChild.COMPLETION_AFTER_COMMIT, path)

        val restored = progress(path)
        assertEquals(listOf(restored.toString()), seen)
        val lastPage = withLibrary(path) { db -> db.read { it.manifestRevisions(restored.chapterId).last() }.pages.last() }
        assertEquals(PageAnchor(lastPage.id, ReadingPositionChild.OFFSET), restored.position?.anchor)
        assertEquals(restored.position?.anchor, restored.furthest)
        assertEquals(true, restored.completed)
        assertEquals(committed.generation, restored.generation)
        assertEquals(1, completions(path))
        assertEquals(listOf("${restored.chapterId.value}|${ReadingPositionChild.READ_AT.toEpochMilliseconds()}"), history(path))
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun processKilledBeforeTheResetCommitsKeepsTheCompletedGeneration() = libraryTest { path ->
        val committed = prepareCompleted(path)
        val history = history(path)

        val seen = killChildWhenReady(ReadingPositionChild::class.java, ReadingPositionChild.RESET_BEFORE_COMMIT, path)

        assertEquals(1, seen.count { it.contains("generation=1") })
        assertEquals(committed, progress(path))
        assertEquals(history, history(path))
        assertEquals(true, committed.completed)
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun processKilledAfterTheResetCommitsHasTheNewGenerationAndKeepsTheOldCompletion() = libraryTest { path ->
        val committed = prepareCompleted(path)
        val history = history(path)

        val seen = killChildWhenReady(ReadingPositionChild::class.java, ReadingPositionChild.RESET_AFTER_COMMIT, path)

        val restored = progress(path)
        assertEquals(listOf(restored.toString()), seen)
        assertEquals(ReadingProgress(committed.chapterId, committed.generation + 1, null, null, null, completed = false), restored)
        assertEquals(1, completions(path))
        assertEquals(1, history.size)
        assertEquals(history, history(path), "Starting over keeps the history.")
        assertEquals(emptyList(), integrityProblems(path))
    }
}
