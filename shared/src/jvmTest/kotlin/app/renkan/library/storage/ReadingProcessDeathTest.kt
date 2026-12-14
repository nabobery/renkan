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

        val seen = killChildWhenReady(ReadingPositionChild::class.java, ReadingPositionChild.BEFORE_COMMIT, path)

        assertEquals(1, seen.count { it.contains("offset=${ReadingPositionChild.OFFSET}") && it.contains("position=ReadingPosition") })
        assertEquals(committed, progress(path))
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
        assertEquals(restored.position?.anchor, restored.furthest)
        assertEquals(committed.generation, restored.generation)
        assertEquals(emptyList(), integrityProblems(path))
    }
}
