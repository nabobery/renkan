package app.renkan.library.storage

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Linking one file to one chapter of a title that came from a backup: what the write stores, and
 * every fact it refuses over. Nothing is matched by name or path, so a link carries the chapter's own
 * identity and the file the person chose.
 */
class LinkedFilesTest {

    /**
     * A title from a backup with two chapters that have no pages, one of them read and bookmarked
     * there, optionally kept outside the library, hidden or removed.
     */
    private fun keepAway(path: String, added: Boolean = true, hidden: Boolean = false, removed: Boolean = false) {
        rawExecute(
            path,
            "INSERT INTO import_collection (id, format) VALUES ('c', 'android')",
            "INSERT INTO imported_source (collection_id, source_key) VALUES ('c', '7')",
            "INSERT INTO series (id, title) VALUES ('s-kept', 'Kept title')",
            "INSERT INTO edition (id, series_id) VALUES ('e-kept', 's-kept')",
            "INSERT INTO chapter (id, edition_id, number) VALUES ('ch-one', 'e-kept', '1'), ('ch-two', 'e-kept', '2')",
            "INSERT INTO imported_edition (edition_id, collection_id, source_key, series_key, added, in_library) " +
                "VALUES ('e-kept', 'c', '7', '/kept', ${if (added) 1 else 0}, ${if (added) 1 else 0})",
            "INSERT INTO imported_chapter (chapter_id, edition_id, chapter_key, position, generation, read, bookmarked, last_page, read_at) " +
                "VALUES ('ch-one', 'e-kept', '/1', 0, 0, 1, 1, 3, 1700000000000), ('ch-two', 'e-kept', '/2', 1, 0, NULL, NULL, NULL, NULL)",
        )
        if (hidden) {
            rawExecute(
                path,
                "INSERT INTO category (id, name, hidden) VALUES ('cat-private', 'Private', 1)",
                "INSERT INTO edition_category (edition_id, category_id) VALUES ('e-kept', 'cat-private')",
            )
        }
        if (removed) rawExecute(path, "UPDATE edition SET removed_at = 1700000000000 WHERE id = 'e-kept'")
    }

    /** A file the person chose, indexed into three pages that all have a digest. */
    private fun file(reference: String = "local/Linked/Chapter.cbz") = LocalChapterImport(
        fileReference = reference,
        number = "1",
        translation = null,
        pages = listOf("1.png", "2.png", "3.png").mapIndexed { ordinal, name ->
            LocalPageImport(name, ordinal, DIGEST, size = PageSize(800, 1200, 1_200))
        },
        grantReference = "grant-linked",
        displayName = "Chapter.cbz",
        kind = ChapterKind.Archive,
    )

    /** Every row a link could write, to show that a refused one stored nothing. */
    private fun snapshot(path: String): List<String> = withRawConnection(path) { connection ->
        listOf(
            "import_collection", "imported_source", "imported_edition", "imported_chapter", "category", "edition_category",
            "series", "edition", "chapter", "reading_progress", "chapter_completion", "reading_history",
            "manifest_revision", "page", "local_file_binding",
        ).flatMap { table -> connection.rows("SELECT * FROM $table ORDER BY rowid").map { "$table $it" } }
    }

    /** The same rows [snapshot] returns, without the three tables a link writes. */
    private fun withoutLinkedRows(rows: List<String>): List<String> =
        rows.filterNot { row -> LINKED_TABLES.any { row.startsWith("$it ") } }

    @Test
    fun aHiddenTitleRefusesALinkWithoutItsRevealedCategory() = libraryTest { path ->
        withLibrary(path) {}
        keepAway(path, hidden = true)
        rawExecute(path, "INSERT INTO category (id, name, hidden) VALUES ('other', 'Other private', 1)")
        val before = snapshot(path)
        withLibrary(path) { db ->
            for (category in listOf(null, CategoryId("other"))) {
                assertFailsWith<LibraryStaleStateException> {
                    db.write { it.linkChapter(ChapterLink(ChapterId("ch-two"), 0, file(), category)) }
                }
            }
        }
        assertEquals(before, snapshot(path))
    }

    @Test
    fun aHiddenTitleLinksWithItsOwnRevealedCategory() = libraryTest { path ->
        withLibrary(path) {}
        keepAway(path, hidden = true)
        withLibrary(path) { db ->
            db.write { it.linkChapter(ChapterLink(ChapterId("ch-two"), 0, file(), CategoryId("cat-private"))) }
            assertNotNull(db.read { it.chapterBinding(ChapterId("ch-two")) })
        }
    }

    @Test
    fun linkingAFileGivesAnImportedChapterItsFirstRevision() = libraryTest { path ->
        withLibrary(path) {}
        keepAway(path)
        val before = snapshot(path)

        withLibrary(path) { db -> db.write { writer -> writer.linkChapter(ChapterLink(ChapterId("ch-two"), 0, file())) } }

        // Read back in a new transaction, which shows what the library holds.
        withLibrary(path) { db ->
            val binding = db.read { it.localFileBinding("local/Linked/Chapter.cbz") }
            assertNotNull(binding)
            assertEquals(ChapterId("ch-two"), binding.chapterId)
            assertEquals(null, binding.editionId)
            assertEquals("grant-linked", binding.grantReference)
            assertEquals("Chapter.cbz", binding.displayName)
            assertEquals(ChapterKind.Archive, binding.kind)
            assertTrue(db.read { it.chapterBinding(ChapterId("ch-one")) } == null, "The other chapter stays without a file")

            val revisions = db.read { it.manifestRevisions(ChapterId("ch-two")) }
            assertEquals(1, revisions.single().revision)
            assertEquals(listOf("1.png", "2.png", "3.png"), revisions.single().pages.map { it.entryName })
            assertEquals(listOf(DIGEST, DIGEST, DIGEST), revisions.single().pages.map { it.contentSha256 })
            assertEquals(listOf(0, 1, 2), revisions.single().pages.map { it.ordinal })
            assertNull(revisions.single().publicationDate)

            // Every imported fact, the membership, the identities and the reading state stay as they were.
            val title = assertNotNull(db.read { it.imports.title(EditionId("e-kept")) })
            assertEquals("/kept", title.facts.seriesKey)
            assertEquals("7", title.facts.sourceKey)
            assertTrue(title.added)
            assertEquals(true, title.facts.isInLibrary)
            val chapters = db.read { it.imports.chapters(EditionId("e-kept")) }
            assertEquals(listOf(ChapterId("ch-one"), ChapterId("ch-two")), chapters.map { it.chapterId })
            assertEquals(listOf(true, false), chapters.map { it.hasActiveClaim })
            assertEquals(ReadingProgress(ChapterId("ch-two"), 0, null, null, null), db.read { it.readingProgress(ChapterId("ch-two")) })
            assertEquals(
                ReadingProgress(ChapterId("ch-one"), 0, null, null, null),
                db.read { it.readingProgress(ChapterId("ch-one")) },
            )
        }

        assertEquals(withoutLinkedRows(before), withoutLinkedRows(snapshot(path)))
        assertEquals(1, snapshot(path).count { it.startsWith("local_file_binding ") })
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun aSecondChapterOfTheSameEditionCanBeLinkedLater() = libraryTest { path ->
        withLibrary(path) {}
        keepAway(path)

        withLibrary(path) { db -> db.write { writer -> writer.linkChapter(ChapterLink(ChapterId("ch-one"), 0, file("local/Linked/One.cbz"))) } }
        withLibrary(path) { db -> db.write { writer -> writer.linkChapter(ChapterLink(ChapterId("ch-two"), 0, file("local/Linked/Two.cbz"))) } }

        withLibrary(path) { db ->
            val bindings = db.read { it.localFileBindings() }
            assertEquals(listOf("local/Linked/One.cbz", "local/Linked/Two.cbz"), bindings.map { it.accessReference })
            assertEquals(listOf(ChapterId("ch-one"), ChapterId("ch-two")), bindings.map { it.chapterId })
            // The first link is left as it was by the second.
            val first = db.read { it.manifestRevisions(ChapterId("ch-one")) }
            assertEquals(1, first.single().revision)
            val second = db.read { it.manifestRevisions(ChapterId("ch-two")) }
            assertEquals(1, second.single().revision)
            assertTrue(first.single().id != second.single().id)
            assertEquals(2, db.read { it.chapters(EditionId("e-kept")) }.size)
            assertEquals(ReadingProgress(ChapterId("ch-one"), 0, null, null, null), db.read { it.readingProgress(ChapterId("ch-one")) })
        }

        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun linkingIsRefusedWhenTheChapterHasPages() = libraryTest { path ->
        withLibrary(path) {}
        keepAway(path)
        // Pages without a file, as a chapter linked before this write would have.
        rawExecute(path, "INSERT INTO manifest_revision (id, chapter_id, revision) VALUES ('rev-two', 'ch-two', 1)")
        val before = snapshot(path)

        withLibrary(path) { db ->
            assertFailsWith<LibraryStaleStateException> {
                db.write { writer -> writer.linkChapter(ChapterLink(ChapterId("ch-two"), 0, file())) }
            }
        }

        assertEquals(before, snapshot(path))
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun linkingIsRefusedWhenTheChapterHasAFile() = libraryTest { path ->
        withLibrary(path) {}
        keepAway(path)
        rawExecute(path, "INSERT INTO local_file_binding (id, access_reference, chapter_id) VALUES ('b-two', 'local/Elsewhere.cbz', 'ch-two')")
        val before = snapshot(path)

        withLibrary(path) { db ->
            assertFailsWith<LibraryStaleStateException> {
                db.write { writer -> writer.linkChapter(ChapterLink(ChapterId("ch-two"), 0, file())) }
            }
        }

        assertEquals(before, snapshot(path))
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun linkingIsRefusedWhenTheEditionHasASource() = libraryTest { path ->
        withLibrary(path) {}
        keepAway(path)
        rawExecute(
            path,
            "INSERT INTO source_instance (id, package_name, source_id, profile_id, repository_address, signer, language) " +
                "VALUES ('i1', 'app.one', 7, 'default', 'https://one.example/index.pb', '${"ab".repeat(32)}', 'en')",
            "INSERT INTO remote_edition VALUES ('e-kept', 'i1', '/kept', NULL, 0, 0, 1)",
        )
        val before = snapshot(path)

        withLibrary(path) { db ->
            assertFailsWith<LibraryStaleStateException> {
                db.write { writer -> writer.linkChapter(ChapterLink(ChapterId("ch-two"), 0, file())) }
            }
        }

        assertEquals(before, snapshot(path))
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun linkingIsRefusedWhenTheEditionWasRemoved() = libraryTest { path ->
        withLibrary(path) {}
        keepAway(path, removed = true)
        val before = snapshot(path)

        withLibrary(path) { db ->
            assertFailsWith<LibraryStaleStateException> {
                db.write { writer -> writer.linkChapter(ChapterLink(ChapterId("ch-two"), 0, file())) }
            }
        }

        assertEquals(before, snapshot(path))
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun linkingIsRefusedWhenTheFileIsBoundToAChapter() = libraryTest { path ->
        withLibrary(path) {}
        keepAway(path)
        rawExecute(
            path,
            "INSERT INTO edition (id, series_id) VALUES ('e-other', 's-kept')",
            "INSERT INTO chapter (id, edition_id) VALUES ('ch-other', 'e-other')",
            "INSERT INTO local_file_binding (id, access_reference, chapter_id) VALUES ('b-other', 'local/Linked/Chapter.cbz', 'ch-other')",
        )
        val before = snapshot(path)

        withLibrary(path) { db ->
            assertFailsWith<LibraryImportConflictException> {
                db.write { writer -> writer.linkChapter(ChapterLink(ChapterId("ch-two"), 0, file())) }
            }
        }

        assertEquals(before, snapshot(path))
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun linkingIsRefusedWhenTheFileIsBoundToAnEdition() = libraryTest { path ->
        withLibrary(path) {}
        keepAway(path)
        // A container reference counts as bound, although no chapter points at it.
        rawExecute(
            path,
            "INSERT INTO local_file_binding (id, access_reference, edition_id) VALUES ('b-container', 'local/Linked/Chapter.cbz', 'e-kept')",
        )
        val before = snapshot(path)

        withLibrary(path) { db ->
            assertFailsWith<LibraryImportConflictException> {
                db.write { writer -> writer.linkChapter(ChapterLink(ChapterId("ch-two"), 0, file())) }
            }
        }

        assertEquals(before, snapshot(path))
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun linkingIsRefusedWhenTheGenerationMovedOn() = libraryTest { path ->
        withLibrary(path) {}
        keepAway(path)
        rawExecute(path, "INSERT INTO reading_progress (chapter_id, generation) VALUES ('ch-two', 1)")
        val before = snapshot(path)

        withLibrary(path) { db ->
            assertFailsWith<LibraryStaleStateException> {
                db.write { writer -> writer.linkChapter(ChapterLink(ChapterId("ch-two"), 0, file())) }
            }
        }

        assertEquals(before, snapshot(path))
        assertEquals(emptyList(), integrityProblems(path))
    }

    private companion object {
        /** 64 lowercase hex digits, as a page digest is stored. */
        const val DIGEST = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"

        val LINKED_TABLES = listOf("local_file_binding", "manifest_revision", "page")
    }
}
