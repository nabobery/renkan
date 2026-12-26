package app.renkan.library.storage

import app.renkan.backup.CopyLimits
import app.renkan.backup.RenkanCopy
import app.renkan.backup.RenkanFormat
import app.renkan.backup.TestDecisionHash
import app.renkan.backup.bytesOf
import app.renkan.backup.manual
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

class OfflineCopyStorageTest {
    private val at = Instant.fromEpochSeconds(1_000)
    private val first = "a".repeat(64)
    private val second = "b".repeat(64)
    private val book = LocalEditionImport(
        seriesTitle = "Downloads",
        editionName = null,
        containerReference = "offline-book",
        chapters = listOf(LocalChapterImport("offline-book/chapter.cbz", "1", null, pagesNamed("1.png", "2.png"))),
    )

    private class Chapter(val id: ChapterId, val revision: ManifestRevisionId, val pages: List<PageId>)

    /** A chapter with two pages whose digests were set, the second without a recorded size. */
    private suspend fun chapter(path: String): Chapter {
        val chapter = withLibrary(path) { db ->
            val id = db.write { it.importEdition(book) }.chapters.single().chapterId
            val revision = db.read { it.manifestRevisions(id).single() }
            Chapter(id, revision.id, revision.pages.map { it.id })
        }
        rawExecute(
            path,
            "UPDATE page SET content_sha256 = '$first', width = 1, height = 1, byte_count = 10 WHERE id = '${chapter.pages[0].value}'",
            "UPDATE page SET content_sha256 = '$second' WHERE id = '${chapter.pages[1].value}'",
        )
        return chapter
    }

    @Test
    fun aCopyIsMadeOncePerRevisionAndCompletesWithItsLastPage() = libraryTest { path ->
        val chapter = chapter(path)
        withLibrary(path) { db ->
            val copy = db.write { it.offline.begin(chapter.id, chapter.revision, at) }
            assertEquals(OfflineCopy(copy.id, chapter.id, chapter.revision, OfflineCopyState.Partial, kept = false, createdAt = at), copy)
            assertEquals(copy, db.write { it.offline.begin(chapter.id, chapter.revision, Instant.fromEpochSeconds(2_000)) })

            assertEquals(OfflineCopyState.Partial, db.write { it.offline.keepPage(copy.id, chapter.pages[1], second, 7, at) })
            assertEquals(OfflineCopyState.Complete, db.write { it.offline.keepPage(copy.id, chapter.pages[0], first, 10, at) })
            assertEquals(OfflineCopyState.Complete, db.write { it.offline.keepPage(copy.id, chapter.pages[1], second, 8, at) })

            val stored = db.read { it.offline.copy(copy.id) }
            assertEquals(
                listOf(OfflinePage(chapter.pages[0], 0, 10, first), OfflinePage(chapter.pages[1], 1, 8, second)),
                stored?.pages,
            )
            assertEquals(listOf(stored), db.read { it.offline.all() })
            assertEquals(OfflineCopyState.Complete, db.read { it.offline.copyOf(chapter.id, chapter.revision) }?.state)
        }
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun pagesOfASupersededRevisionAreRefused() = libraryTest { path ->
        val chapter = chapter(path)
        withLibrary(path) { db ->
            val copy = db.write { it.offline.begin(chapter.id, chapter.revision, at) }
            db.write { it.importEdition(book.copy(chapters = listOf(book.chapters.single().copy(pages = pagesNamed("next.png"))))) }
            val next = db.read { it.manifestRevisions(chapter.id).last() }

            assertFailsWith<OfflineCopyStaleException> { db.write { it.offline.keepPage(copy.id, chapter.pages[0], first, 10, at) } }
            assertFailsWith<OfflineCopyStaleException> { db.write { it.offline.begin(chapter.id, chapter.revision, at) } }
            assertFailsWith<OfflineCopyStaleException> { db.write { it.offline.keepPage(copy.id, next.pages.single().id, first, 10, at) } }

            assertEquals(emptyList(), db.read { it.offline.copy(copy.id) }?.pages)
            assertEquals(OfflineCopyState.Partial, db.read { it.offline.copy(copy.id) }?.copy?.state)
        }
    }

    @Test
    fun pagesOfAnotherRevisionOrNotYetReadAreRefused() = libraryTest { path ->
        val chapter = chapter(path)
        withLibrary(path) { db ->
            val old = db.write { it.offline.begin(chapter.id, chapter.revision, at) }
            db.write { it.importEdition(book.copy(chapters = listOf(book.chapters.single().copy(pages = pagesNamed("next.png", "last.png"))))) }
            val next = db.read { it.manifestRevisions(chapter.id).last() }
            val copy = db.write { it.offline.begin(chapter.id, next.id, at) }
            assertTrue(copy.id != old.id)

            assertFailsWith<OfflineCopyStaleException>("page of the old revision") {
                db.write { it.offline.keepPage(copy.id, chapter.pages[0], first, 10, at) }
            }
            assertFailsWith<OfflineCopyStaleException>("page without a digest") {
                db.write { it.offline.keepPage(copy.id, next.pages[0].id, first, 10, at) }
            }
            assertFailsWith<OfflineCopyStaleException>("missing copy") {
                db.write { it.offline.keepPage(OfflineCopyId.random(), next.pages[0].id, first, 10, at) }
            }
            assertEquals(emptyList(), db.read { it.offline.copy(copy.id) }?.pages)
            assertNull(db.read { it.offline.pageToKeep(copy.id, chapter.pages[0]) }, "page of the old revision")
            assertNull(db.read { it.offline.pageToKeep(copy.id, next.pages[0].id) }, "page without a digest")
            assertEquals(PageToKeep(chapter.pages[1], 1, second), db.read { it.offline.pageToKeep(old.id, chapter.pages[1]) })
        }
        rawExecute(path, "UPDATE page SET content_sha256 = '$first', width = 1, height = 1, byte_count = 10 WHERE entry_name = 'next.png'")
        withLibrary(path) { db ->
            val copy = db.read { it.offline.all() }.single { it.copy.revisionId != chapter.revision }.copy
            val page = db.read { it.manifestRevisions(chapter.id).last() }.pages[0].id
            assertFailsWith<OfflineCopyStaleException>("another size") { db.write { it.offline.keepPage(copy.id, page, first, 11, at) } }
            assertFailsWith<IllegalArgumentException>("no bytes") { db.write { it.offline.keepPage(copy.id, page, first, 0, at) } }
            assertFailsWith<OfflineCopyStaleException>("another digest") { db.write { it.offline.keepPage(copy.id, page, second, 10, at) } }
            assertEquals(PageToKeep(page, 0, first), db.read { it.offline.pageToKeep(copy.id, page) })
            assertEquals(OfflineCopyState.Partial, db.write { it.offline.keepPage(copy.id, page, first, 10, at) })
        }
    }

    @Test
    fun aPageIsPlacedInItsCopyBeforeItHasADigestButNotInAnotherCopyOrOnceItFailed() = libraryTest { path ->
        val chapter = chapter(path)
        val (copy, unread) = withLibrary(path) { db ->
            val old = db.write { it.offline.begin(chapter.id, chapter.revision, at) }
            db.write { it.importEdition(book.copy(chapters = listOf(book.chapters.single().copy(pages = pagesNamed("next.png", "last.png"))))) }
            val next = db.read { it.manifestRevisions(chapter.id).last() }
            val copy = db.write { it.offline.begin(chapter.id, next.id, at) }

            assertEquals(1, db.read { it.offline.ordinalOf(copy.id, next.pages[1].id) }, "page without a digest")
            assertEquals(1, db.read { it.offline.ordinalOf(old.id, chapter.pages[1]) }, "page with a digest")
            assertNull(db.read { it.offline.ordinalOf(copy.id, chapter.pages[0]) }, "page of another copy's revision")
            assertNull(db.read { it.offline.ordinalOf(old.id, next.pages[0].id) }, "page of a later revision")
            assertNull(db.read { it.offline.ordinalOf(OfflineCopyId.random(), next.pages[0].id) }, "no such copy")
            copy to next.pages[0].id
        }
        rawExecute(path, "UPDATE page SET failure = 'Undecodable' WHERE id = '${unread.value}'")
        withLibrary(path) { db -> assertNull(db.read { it.offline.ordinalOf(copy.id, unread) }, "failed page") }
    }

    @Test
    fun aCopyBeingDeletedTakesNoPagesUntilItsRowsAreForgotten() = libraryTest { path ->
        val chapter = chapter(path)
        withLibrary(path) { db ->
            val copy = db.write { it.offline.begin(chapter.id, chapter.revision, at) }
            db.write { it.offline.keepPage(copy.id, chapter.pages[0], first, 10, at) }
            assertFailsWith<IllegalStateException> { db.write { it.offline.forget(copy.id) } }

            assertTrue(db.write { it.offline.markReleasing(copy.id) })
            assertEquals(OfflineCopyState.Releasing, db.read { it.offline.copy(copy.id) }?.copy?.state)
            assertFailsWith<OfflineCopyStaleException> { db.write { it.offline.keepPage(copy.id, chapter.pages[1], second, 7, at) } }
            assertFailsWith<OfflineCopyStaleException> { db.write { it.offline.begin(chapter.id, chapter.revision, at) } }
            db.write { it.offline.dropPages(copy.id, listOf(chapter.pages[0])) }
            assertEquals(OfflineCopyState.Releasing, db.read { it.offline.copy(copy.id) }?.copy?.state)

            db.write { it.offline.forget(copy.id) }
            assertNull(db.read { it.offline.copy(copy.id) })
            db.write { it.offline.forget(copy.id) }
            assertFalse(db.write { it.offline.markReleasing(copy.id) })
            val again = db.write { it.offline.begin(chapter.id, chapter.revision, at) }
            assertTrue(again.id != copy.id)
        }
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun droppingAMissingPageMakesACompleteCopyPartial() = libraryTest { path ->
        val chapter = chapter(path)
        withLibrary(path) { db ->
            val copy = db.write { it.offline.begin(chapter.id, chapter.revision, at) }
            db.write { writer -> chapter.pages.zip(listOf(first, second)).forEach { (page, sha) -> writer.offline.keepPage(copy.id, page, sha, 10, at) } }
            assertEquals(OfflineCopyState.Complete, db.read { it.offline.copy(copy.id) }?.copy?.state)

            db.write { it.offline.dropPages(copy.id, listOf(chapter.pages[1])) }

            val stored = db.read { it.offline.copy(copy.id) }
            assertEquals(OfflineCopyState.Partial, stored?.copy?.state)
            assertEquals(listOf(chapter.pages[0]), stored?.pages?.map { it.pageId })
            db.write { it.offline.dropPages(OfflineCopyId.random(), chapter.pages) }
        }
    }

    @Test
    fun theFirstKeptPageGivesACopyItsAccountWhichItKeepsWhileItHasAPage() = libraryTest { path ->
        val chapter = chapter(path)
        val one = AccountToken.random()
        val other = AccountToken.random()
        withLibrary(path) { db ->
            val copy = db.write { it.offline.begin(chapter.id, chapter.revision, at) }
            assertNull(copy.accountToken)

            db.write { it.offline.keepPage(copy.id, chapter.pages[0], first, 10, at, one) }
            assertEquals(one, db.read { it.offline.copy(copy.id) }?.copy?.accountToken)
            assertEquals(one, db.read { it.offline.copyOf(chapter.id, chapter.revision) }?.accountToken)
            assertEquals(one, db.read { it.offline.all() }.single().copy.accountToken)

            assertFailsWith<OfflineCopyStaleException> { db.write { it.offline.keepPage(copy.id, chapter.pages[1], second, 10, at, other) } }
            assertEquals(listOf(chapter.pages[0]), db.read { it.offline.copy(copy.id) }?.pages?.map { it.pageId })

            db.write { it.offline.keepPage(copy.id, chapter.pages[1], second, 10, at, one) }
            db.write { it.offline.dropPages(copy.id, listOf(chapter.pages[1])) }
            assertEquals(one, db.read { it.offline.copy(copy.id) }?.copy?.accountToken, "a copy that lost some pages keeps its account")

            db.write { it.offline.dropPages(copy.id, listOf(chapter.pages[0])) }
            assertNull(db.read { it.offline.copy(copy.id) }?.copy?.accountToken, "a copy that lost every page has none")

            db.write { it.offline.keepPage(copy.id, chapter.pages[0], first, 10, at, other) }
            assertEquals(other, db.read { it.offline.copy(copy.id) }?.copy?.accountToken)
        }
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun backupsAndCopiesLeaveDownloadsOut() = libraryTest { path ->
        val chapter = chapter(path)
        val limits = SnapshotLimits(rows = 500, textBytes = 50_000)
        withLibrary(path) { db ->
            val copy = db.write { it.offline.begin(chapter.id, chapter.revision, at) }
            db.write { writer -> chapter.pages.zip(listOf(first, second)).forEach { (page, sha) -> writer.offline.keepPage(copy.id, page, sha, 10, at) } }

            val rows = db.backupSnapshot(limits, BackupSelection(notes = true, searches = true))
            assertTrue(rows.isNotEmpty())
            assertTrue(rows.none { it.kind.table.startsWith("offline") })
            assertTrue(rows.none { row -> row.values.any { it == copy.id.value } })
            val bytes = RenkanFormat(CopyLimits(100_000, 2_000, limits), ::TestDecisionHash).bytesOf(RenkanCopy(manual, rows))
            assertFalse(copy.id.value.encodeToByteArray().let { id -> bytes.indices.any { start -> bytes.matchesAt(start, id) } })
        }
    }

    @Test
    fun anExtremeObservationCannotBeMistakenForAReread() = libraryTest { path ->
        val chapter = chapter(path)
        withLibrary(path) { db ->
            db.write {
                val copy = it.offline.begin(chapter.id, chapter.revision, at)
                it.offline.observeCompletion(copy.id, Instant.fromEpochMilliseconds(Long.MAX_VALUE))
            }
            val row = db.read { it.offline.inventory().single() }
            assertFalse(row.rereading)
            assertEquals(Long.MAX_VALUE - 1, row.eligibleSince?.toEpochMilliseconds())
        }
    }

    @Test
    fun missingPagesAndNewCopiesCarryOnlyRereadingProtection() = libraryTest { path ->
        val chapter = chapter(path)
        withLibrary(path) { db ->
            val copy = db.write {
                val copy = it.offline.begin(chapter.id, chapter.revision, at)
                it.offline.keepPage(copy.id, chapter.pages[0], first, 10, at)
                it.offline.keepPage(copy.id, chapter.pages[1], second, 7, at)
                it.markRead(chapter.id, chapter.revision, 0)
                it.offline.observeCompletion(copy.id, at)
                it.offline.begin(chapter.id, chapter.revision, at)
            }
            assertEquals(at, db.read { it.offline.inventory().single().eligibleSince })
            db.write { it.offline.dropPages(copy.id, listOf(chapter.pages[0])) }
            assertNull(db.read { it.offline.inventory().single().eligibleSince })
            db.write {
                it.offline.keepPage(copy.id, chapter.pages[0], first, 10, at)
                it.offline.rereading(chapter.id, 0)
                it.offline.dropPages(copy.id, listOf(chapter.pages[0]))
            }
            assertTrue(db.read { it.offline.inventory().single().rereading })
            db.write { it.importEdition(book.copy(chapters = listOf(book.chapters.single().copy(pages = pagesNamed("next.png"))))) }
            val next = db.read { it.manifestRevisions(chapter.id).last() }
            db.write { it.offline.begin(chapter.id, next.id, at) }
            assertTrue(db.read { it.offline.inventory().single { row -> row.download.current }.rereading })
        }
    }

    @Test
    fun aNewRevisionDoesNotInheritThePreviousDelay() = libraryTest { path ->
        val chapter = chapter(path)
        withLibrary(path) { db ->
            db.write {
                val copy = it.offline.begin(chapter.id, chapter.revision, at)
                it.offline.keepPage(copy.id, chapter.pages[0], first, 10, at)
                it.offline.keepPage(copy.id, chapter.pages[1], second, 7, at)
                it.markRead(chapter.id, chapter.revision, 0)
                it.offline.observeCompletion(copy.id, at)
                it.importEdition(book.copy(chapters = listOf(book.chapters.single().copy(pages = pagesNamed("next.png")))))
            }
            val next = db.read { it.manifestRevisions(chapter.id).last() }
            db.write { it.offline.begin(chapter.id, next.id, at) }
            val rows = db.read { it.offline.inventory() }
            assertEquals(at, rows.single { !it.download.current }.eligibleSince)
            assertNull(rows.single { it.download.current }.eligibleSince)
            assertFalse(rows.single { it.download.current }.rereading)
        }
    }

    private fun ByteArray.matchesAt(start: Int, other: ByteArray): Boolean =
        start + other.size <= size && other.indices.all { this[start + it] == other[it] }
}
