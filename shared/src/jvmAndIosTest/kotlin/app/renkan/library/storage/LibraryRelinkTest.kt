package app.renkan.library.storage

import app.renkan.library.storage.ChapterImportOutcome.Created
import app.renkan.library.storage.ChapterImportOutcome.Revised
import app.renkan.library.storage.ChapterImportOutcome.Unchanged
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class LibraryRelinkTest {

    private fun digest(fill: Char) = fill.toString().repeat(64)

    private val pages = listOf(LocalPageImport("1.png", 0, digest('a')), LocalPageImport("2.png", 1, digest('b')))
    private val replacementPages = listOf(LocalPageImport("1.png", 0, digest('c')), LocalPageImport("2.png", 1, digest('d')))

    private fun chapter(reference: String, pages: List<LocalPageImport> = this.pages, grant: String? = "grant:$reference") =
        LocalChapterImport(
            fileReference = reference,
            number = "42",
            translation = null,
            pages = pages,
            grantReference = grant,
            displayName = reference.substringAfterLast('/'),
            kind = ChapterKind.Archive,
        )

    private fun edition(vararg chapters: LocalChapterImport) = LocalEditionImport("Series", null, null, chapters.toList())

    private suspend fun LibraryDatabase.importOne(chapter: LocalChapterImport): ChapterImportResult =
        write { it.importEdition(edition(chapter)) }.chapters.single()

    private fun relink(
        imported: ChapterImportResult,
        expectedReference: String,
        chapter: LocalChapterImport,
        allowNewRevision: Boolean = false,
    ) = ChapterRelink(imported.chapterId, expectedReference, imported.manifestRevisionId, chapter, allowNewRevision)

    @Test
    fun accessDetailsAreStoredWithTheBinding() = libraryTest { path ->
        withLibrary(path) { db -> db.importOne(chapter("old/Chapter 42.cbz")) }

        val binding = withLibrary(path) { db -> db.read { it.localFileBinding("old/Chapter 42.cbz") } }

        assertEquals("grant:old/Chapter 42.cbz", binding?.grantReference)
        assertEquals("Chapter 42.cbz", binding?.displayName)
        assertEquals(ChapterKind.Archive, binding?.kind)
    }

    @Test
    fun reimportingAKnownFileUpdatesItsGrantWithoutANewIdentity() = libraryTest { path ->
        withLibrary(path) { db ->
            val first = db.importOne(chapter("old/Chapter 42.cbz"))
            val again = db.importOne(chapter("old/Chapter 42.cbz", grant = "grant:tree"))

            assertEquals(first.chapterId, again.chapterId)
            assertEquals(Unchanged, again.outcome)
            assertEquals("grant:tree", db.read { it.localFileBinding("old/Chapter 42.cbz") }?.grantReference)
        }
    }

    @Test
    fun movedChapterIsRelinkedInPlaceKeepingEveryIdentity() = libraryTest { path ->
        withLibrary(path) { db ->
            val imported = db.importOne(chapter("old/Chapter 42.cbz"))
            val before = db.contents()
            val bindingId = db.read { it.localFileBinding("old/Chapter 42.cbz") }!!.id

            val result = db.write { it.relinkChapter(relink(imported, "old/Chapter 42.cbz", chapter("moved/Chapter 42.cbz"))) }

            assertEquals(Unchanged, result.outcome)
            assertEquals(imported.chapterId, result.chapterId)
            assertEquals(imported.manifestRevisionId, result.manifestRevisionId)
            val moved = db.read { it.localFileBinding("moved/Chapter 42.cbz") }!!
            assertEquals(bindingId, moved.id)
            assertEquals(imported.chapterId, moved.chapterId)
            assertEquals("grant:moved/Chapter 42.cbz", moved.grantReference)
            assertNull(db.read { it.localFileBinding("old/Chapter 42.cbz") })
            assertEquals(
                before.map { it.replace("old/Chapter 42.cbz", "moved/Chapter 42.cbz") },
                db.contents(),
            )
        }
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun relinkToDifferentPagesNeedsExplicitApprovalAndThenAddsARevision() = libraryTest { path ->
        withLibrary(path) { db ->
            val imported = db.importOne(chapter("old/Chapter 42.cbz"))
            val before = db.contents()
            val replacement = chapter("new/Chapter 42.cbz", replacementPages)

            assertFailsWith<LibraryImportConflictException> {
                db.write { it.relinkChapter(relink(imported, "old/Chapter 42.cbz", replacement)) }
            }
            assertEquals(before, db.contents())

            val result = db.write { it.relinkChapter(relink(imported, "old/Chapter 42.cbz", replacement, allowNewRevision = true)) }

            assertEquals(Revised, result.outcome)
            assertEquals(imported.chapterId, result.chapterId)
            val revisions = db.read { it.manifestRevisions(imported.chapterId) }
            assertEquals(listOf(imported.manifestRevisionId, result.manifestRevisionId), revisions.map { it.id })
            assertEquals(listOf(digest('c'), digest('d')), revisions.last().pages.map { it.contentSha256 })
            assertEquals(imported.chapterId, db.read { it.localFileBinding("new/Chapter 42.cbz") }?.chapterId)
        }
    }

    @Test
    fun relinkOntoAFileThatBelongsToAnotherChapterIsRejected() = libraryTest { path ->
        withLibrary(path) { db ->
            val first = db.importOne(chapter("a/Chapter 42.cbz"))
            db.importOne(chapter("b/Chapter 42.cbz"))
            val before = db.contents()

            assertFailsWith<LibraryImportConflictException> {
                db.write { it.relinkChapter(relink(first, "a/Chapter 42.cbz", chapter("b/Chapter 42.cbz"))) }
            }

            assertEquals(before, db.contents())
        }
    }

    @Test
    fun relinkIsRejectedWhenTheBindingOrRevisionChangedSinceTheCallerLooked() = libraryTest { path ->
        withLibrary(path) { db ->
            val imported = db.importOne(chapter("old/Chapter 42.cbz"))
            val revised = db.write { it.relinkChapter(relink(imported, "old/Chapter 42.cbz", chapter("old/Chapter 42.cbz", replacementPages), true)) }
            val before = db.contents()

            assertFailsWith<LibraryStaleStateException>("an older revision") {
                db.write { it.relinkChapter(relink(imported, "old/Chapter 42.cbz", chapter("moved/Chapter 42.cbz", replacementPages))) }
            }
            assertFailsWith<LibraryStaleStateException>("another reference") {
                db.write { it.relinkChapter(relink(revised, "elsewhere/Chapter 42.cbz", chapter("moved/Chapter 42.cbz", replacementPages))) }
            }

            assertEquals(before, db.contents())
        }
    }

    @Test
    fun guardedImportAppliesOnlyWhatTheCallerCompared() = libraryTest { path ->
        withLibrary(path) { db ->
            val imported = db.importOne(chapter("old/Chapter 42.cbz"))
            val changed = chapter("old/Chapter 42.cbz", replacementPages)
            val fresh = chapter("new/Chapter 43.cbz")

            val result = db.write {
                it.importEdition(edition(changed, fresh), expectedRevisions = mapOf(changed.fileReference to imported.manifestRevisionId, fresh.fileReference to null))
            }

            assertEquals(listOf(Revised, Created), result.chapters.map { it.outcome })
            val before = db.contents()
            assertFailsWith<LibraryStaleStateException>("a revision the caller did not see") {
                db.write { it.importEdition(edition(chapter("old/Chapter 42.cbz")), mapOf("old/Chapter 42.cbz" to imported.manifestRevisionId)) }
            }
            assertFailsWith<LibraryStaleStateException>("a file the caller thought was new") {
                db.write { it.importEdition(edition(chapter("new/Chapter 43.cbz")), mapOf("new/Chapter 43.cbz" to null)) }
            }
            assertFailsWith<IllegalArgumentException>("a chapter the caller did not compare") {
                db.write { it.importEdition(edition(chapter("other/Chapter 44.cbz")), emptyMap()) }
            }
            assertEquals(before, db.contents())
        }
    }
}
