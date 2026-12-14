package app.renkan.library.storage

import app.renkan.library.storage.ChapterImportOutcome.Created
import app.renkan.library.storage.ChapterImportOutcome.Revised
import app.renkan.library.storage.ChapterImportOutcome.Unchanged
import app.renkan.library.storage.PageFailure.ChecksumMismatch
import app.renkan.library.storage.PageFailure.DamagedImage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Instant

class LibraryContentRevisionTest {

    private val august2021 = Instant.fromEpochMilliseconds(1_629_115_200_000)
    private val later = Instant.fromEpochMilliseconds(1_797_155_011_303)

    private fun digest(fill: Char) = fill.toString().repeat(64)

    private val pages = listOf(
        LocalPageImport("page-1.png", 2, digest('a')),
        LocalPageImport("page-2.png", 0, digest('b'), ChecksumMismatch),
        LocalPageImport("page-3.png", 1, null, DamagedImage),
    )
    private val chapter = LocalChapterImport(
        fileReference = "chapters/Ch. 2.cbz",
        number = "2",
        translation = null,
        pages = pages,
        publicationDate = PublicationDate(2003, 2, 5),
        fileModifiedAt = august2021,
    )

    private fun edition(chapter: LocalChapterImport) = LocalEditionImport("Dates", null, "chapters", listOf(chapter))

    @Test
    fun pagePositionsDigestsFailuresAndDatesRoundTrip() = libraryTest { path ->
        val created = withLibrary(path) { db -> db.write { it.importEdition(edition(chapter)) }.chapters.single() }

        withLibrary(path) { db ->
            val revision = db.read { it.manifestRevisions(created.chapterId) }.single()
            assertEquals(Created, created.outcome)
            assertEquals(PublicationDate(2003, 2, 5), revision.publicationDate)
            assertEquals(pages, revision.pages.map { LocalPageImport(it.entryName, it.sourceOrdinal!!, it.contentSha256, it.failure) })
            assertEquals(listOf(0, 1, 2), revision.pages.map { it.ordinal })
            assertEquals(august2021, db.read { it.localFileBinding(chapter.fileReference) }?.fileModifiedAt)
        }
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun sameContentWithANewFileTimeKeepsEveryIdentity() = libraryTest { path ->
        withLibrary(path) { db ->
            val first = db.write { it.importEdition(edition(chapter)) }
            val before = db.contents()

            val touched = db.write { it.importEdition(edition(chapter.copy(fileModifiedAt = later))) }
            val unknownTime = db.write { it.importEdition(edition(chapter.copy(fileModifiedAt = null))) }

            assertEquals(first.copy(chapters = first.chapters.map { it.copy(outcome = Unchanged) }), touched)
            assertEquals(touched, unknownTime)
            val after = db.contents()
            assertEquals(before.filterNot { it.startsWith("binding") }, after.filterNot { it.startsWith("binding") })
            assertEquals(later, db.read { it.localFileBinding(chapter.fileReference) }?.fileModifiedAt)
        }
    }

    @Test
    fun replacedBytesUnderTheSameNamesAddARevision() = libraryTest { path ->
        val replaced = chapter.copy(pages = pages.map { if (it.entryName == "page-1.png") it.copy(contentSha256 = digest('c')) else it })
        withLibrary(path) { db ->
            val first = db.write { it.importEdition(edition(chapter)) }.chapters.single()
            val original = db.read { it.manifestRevisions(first.chapterId) }

            val second = db.write { it.importEdition(edition(replaced)) }.chapters.single()
            val repeated = db.write { it.importEdition(edition(replaced)) }.chapters.single()

            assertEquals(first.chapterId, second.chapterId)
            assertEquals(Revised, second.outcome)
            assertEquals(second.copy(outcome = Unchanged), repeated)
            val revisions = db.read { it.manifestRevisions(first.chapterId) }
            assertEquals(original, revisions.take(1))
            assertEquals(listOf(digest('c'), digest('b'), null), revisions[1].pages.map { it.contentSha256 })
        }
    }

    @Test
    fun anyChangeToPagesOrDateAddsARevision() = libraryTest { path ->
        val changes = listOf(
            "source positions" to chapter.copy(pages = pages.mapIndexed { i, page -> page.copy(sourceOrdinal = 10 + i) }),
            "failure cleared" to chapter.copy(pages = pages.map { it.copy(failure = null) }),
            "date removed" to chapter.copy(publicationDate = null),
            "date changed" to chapter.copy(publicationDate = PublicationDate(2003, 2, 6)),
            "order changed" to chapter.copy(pages = pages.reversed()),
        )
        withLibrary(path) { db ->
            val chapterId = db.write { it.importEdition(edition(chapter)) }.chapters.single().chapterId
            for ((case, changed) in changes) {
                assertEquals(Revised, db.write { it.importEdition(edition(changed)) }.chapters.single().outcome, case)
                assertEquals(Unchanged, db.write { it.importEdition(edition(changed)) }.chapters.single().outcome, case)
            }
            val dates = db.read { it.manifestRevisions(chapterId) }.map { it.publicationDate?.toString() }
            assertEquals(listOf("2003-02-05", "2003-02-05", "2003-02-05", null, "2003-02-06", "2003-02-05"), dates)
        }
    }
}
