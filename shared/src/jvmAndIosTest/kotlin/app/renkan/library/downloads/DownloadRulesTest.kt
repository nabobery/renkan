package app.renkan.library.downloads

import app.renkan.library.storage.ChapterId
import app.renkan.library.storage.DownloadOrigin
import app.renkan.library.storage.DownloadRequest
import app.renkan.library.storage.DownloadStatus
import app.renkan.library.storage.EditionId
import app.renkan.library.storage.ImportFixture
import app.renkan.library.storage.ImportedReadingFacts
import app.renkan.library.storage.LibraryDatabase
import app.renkan.library.storage.NewChapterRule
import app.renkan.library.storage.SourceInstanceId
import app.renkan.library.storage.SourceLinkFixture
import app.renkan.library.storage.SourceLinkFixture.book
import app.renkan.library.storage.SourceLinkFixture.linkWrite
import app.renkan.library.storage.SourceLinkFixture.series
import app.renkan.library.storage.integrityProblems
import app.renkan.library.storage.libraryTest
import app.renkan.library.storage.withLibrary
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Instant

/** Rules ask to download the chapters a refresh adds, in the write that stores the listing. See ADR 0035. */
class DownloadRulesTest {
    private val at = Instant.fromEpochSeconds(40_000)

    private class Title(val source: SourceInstanceId, val edition: EditionId)

    /** A title from a source in the library that lists [keys]. */
    private suspend fun added(path: String, vararg keys: String): Title {
        val source = SourceLinkFixture.addSources(path).first()
        val ticket = SourceLinkFixture.ticket(path, source)
        val edition = withLibrary(path) { db ->
            db.write { it.remote.addEdition(ticket, SourceLinkFixture.listing(keys.toList()), ImportFixture.at) }.editionId
        }
        return Title(source, edition)
    }

    /** Stores the source's listing of [keys] and lets the rules ask for what it added, in one write, as a refresh does. */
    private suspend fun LibraryDatabase.refresh(edition: EditionId, vararg keys: String): List<DownloadRequest> = write { writer ->
        val refreshed = writer.remote.refreshEdition(writer.remote.beginOpening(edition), SourceLinkFixture.listing(keys.toList()), at)
        DownloadRules.queueNewChapters(writer, edition, refreshed.newChapterIds, at)
    }

    private suspend fun LibraryDatabase.chapter(edition: EditionId, key: String): ChapterId =
        read { reader -> reader.remote.remoteChapters(edition).first { it.key == key }.chapterId }

    private suspend fun LibraryDatabase.queued(): List<ChapterId> = read { reader -> reader.downloads.requests().map { it.chapterId } }

    @Test
    fun aTitleWithoutARuleAsksForNothing() = libraryTest { path ->
        val title = added(path, "/1")
        withLibrary(path) { db ->
            assertEquals(emptyList(), db.refresh(title.edition, "/1", "/2"))
            assertEquals(emptyList(), db.queued())
            db.write { it.settings.setNewChapters(title.edition, NewChapterRule.Off) }
            assertEquals(emptyList(), db.refresh(title.edition, "/1", "/2", "/3"))
            assertEquals(emptyList(), db.queued())
        }
    }

    @Test
    fun aTitleThatQueuesAsksForItsNewChaptersInTheSourcesOrder() = libraryTest { path ->
        val title = added(path, "/1")
        withLibrary(path) { db ->
            db.write { it.settings.setNewChapters(title.edition, NewChapterRule.Queue) }
            assertEquals(emptyList(), db.refresh(title.edition, "/1"))

            val requests = db.refresh(title.edition, "/3", "/1", "/2")

            val (three, two) = listOf(db.chapter(title.edition, "/3"), db.chapter(title.edition, "/2"))
            assertEquals(listOf(three, two), requests.map { it.chapterId })
            assertTrue(requests.all { it.origin == DownloadOrigin.Rule && it.requestedAt == at && it.status == DownloadStatus.Queued() })
            assertEquals(listOf(three, two), db.queued())
        }
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun aRemovedEditionAsksForNothingAndAsksAgainOnceRestored() = libraryTest { path ->
        val title = added(path, "/1")
        withLibrary(path) { db ->
            db.write { it.settings.setNewChapters(title.edition, NewChapterRule.Queue) }
            db.write { it.removeEdition(title.edition, at) }

            assertEquals(emptyList(), db.refresh(title.edition, "/1", "/2"))
            assertEquals(2, db.read { it.remote.remoteChapters(title.edition).size })
            assertEquals(emptyList(), db.queued())

            db.write { it.restoreEdition(title.edition) }
            val requests = db.refresh(title.edition, "/1", "/2", "/3")
            assertEquals(listOf(db.chapter(title.edition, "/3")), requests.map { it.chapterId })
        }
    }

    @Test
    fun aTitleOnlyReadFromItsSourceAsksForNothing() = libraryTest { path ->
        val source = SourceLinkFixture.addSources(path).first()
        val ticket = SourceLinkFixture.ticket(path, source)
        withLibrary(path) { db ->
            val read = db.write { it.remote.keepForReading(ticket, SourceLinkFixture.listing(listOf("/1")), ImportFixture.at) }

            assertEquals(emptyList(), db.refresh(read, "/1", "/2"))
            assertEquals(emptyList(), db.queued())
        }
    }

    @Test
    fun aHiddenTitleAsksOnlyOnceEveryHiddenCategoryOfItsIsIncluded() = libraryTest { path ->
        val title = added(path, "/1")
        withLibrary(path) { db ->
            val (shelf, box) = db.write { writer ->
                listOf("Shelf", "Box").map { name ->
                    writer.createCategory(name).also {
                        writer.setCategoryHidden(it, true)
                        writer.setCategoryMembership(title.edition, it, true)
                    }
                }
            }
            db.write { it.settings.setNewChapters(title.edition, NewChapterRule.Queue) }

            assertEquals(emptyList(), db.refresh(title.edition, "/1", "/2"))
            db.write { it.refresh.setHiddenCategoryIncluded(shelf, true) }
            assertEquals(emptyList(), db.refresh(title.edition, "/1", "/2", "/3"))
            assertEquals(emptyList(), db.queued())

            db.write { it.refresh.setHiddenCategoryIncluded(box, true) }
            val requests = db.refresh(title.edition, "/1", "/2", "/3", "/4")
            assertEquals(listOf(db.chapter(title.edition, "/4")), requests.map { it.chapterId })
        }
    }

    @Test
    fun aChapterAskedForBeforeKeepsItsRequestAndIsNotAskedForAgain() = libraryTest { path ->
        val title = added(path, "/1")
        withLibrary(path) { db ->
            db.write { it.settings.setNewChapters(title.edition, NewChapterRule.Queue) }
            val (asked, other) = db.write { writer ->
                val refreshed = writer.remote.refreshEdition(writer.remote.beginOpening(title.edition), SourceLinkFixture.listing(listOf("/1", "/2", "/3")), at)
                writer.downloads.enqueue(refreshed.newChapterIds.take(1), DownloadOrigin.Person, at).single() to refreshed.newChapterIds[1]
            }

            val again = db.write { writer -> DownloadRules.queueNewChapters(writer, title.edition, listOf(asked.chapterId, other), at) }

            assertEquals(listOf(other), again.map { it.chapterId })
            assertEquals(asked, db.read { it.downloads.requestFor(asked.chapterId) })
        }
    }

    @Test
    fun aChapterCompletedHereIsNotAskedFor() = libraryTest { path ->
        val title = added(path, "/1", "/2")
        val ticket = SourceLinkFixture.ticket(path, title.source)
        withLibrary(path) { db ->
            db.write { it.settings.setNewChapters(title.edition, NewChapterRule.Queue) }
            val (read, unread) = listOf(db.chapter(title.edition, "/1"), db.chapter(title.edition, "/2"))
            db.write { writer ->
                listOf(read, unread).forEach { writer.remote.storePages(ticket, it, replacing = null, pageCount = 3) }
                writer.markRead(read, writer.manifestRevisions(read).single().id, expectedGeneration = 0)
            }

            val requests = db.write { writer -> DownloadRules.queueNewChapters(writer, title.edition, listOf(read, unread), at) }

            assertEquals(listOf(unread), requests.map { it.chapterId })
        }
    }

    /**
     * A title from a backup, linked to a source that lists only its chapter B2. The backup says B1 was read and
     * leaves B3 unread, so B1 has an active claim.
     */
    private suspend fun linked(path: String): EditionId {
        val chapters = listOf(
            SourceLinkFixture.chapter(book("B1"), reading = ImportedReadingFacts(isRead = true)),
            SourceLinkFixture.chapter(book("B2")),
            SourceLinkFixture.chapter(book("B3"), reading = ImportedReadingFacts(isRead = false, lastPage = 0)),
        )
        val edition = SourceLinkFixture.restore(path, listOf(SourceLinkFixture.title(chapters = chapters))).getValue(series)
        val source = SourceLinkFixture.addSources(path).first()
        val ticket = SourceLinkFixture.ticket(path, source)
        withLibrary(path) { db ->
            db.write { it.remote.linkImportedEdition(it.linkWrite(ticket, edition, ImportFixture.collection, SourceLinkFixture.listing(listOf(book("B2"))))) }
            db.write { it.settings.setNewChapters(edition, NewChapterRule.Queue) }
        }
        return edition
    }

    private suspend fun LibraryDatabase.imported(edition: EditionId, key: String): ChapterId =
        read { reader -> reader.imports.chapters(edition).first { it.facts.key == key }.chapterId }

    @Test
    fun aChapterTheBackupSaysWasReadIsNotAskedFor() = libraryTest { path ->
        val edition = linked(path)
        withLibrary(path) { db ->
            val (one, three) = listOf(db.imported(edition, book("B1")), db.imported(edition, book("B3")))
            val refreshed = db.write { writer ->
                writer.remote.refreshEdition(writer.remote.beginOpening(edition), SourceLinkFixture.listing(listOf(book("B2"), book("B1"), book("B3"), book("B4"))), at)
            }
            // Chapters only the backup had until now are new to the source and keep their IDs.
            val four = db.chapter(edition, book("B4"))
            assertEquals(listOf(one, three, four), refreshed.newChapterIds)

            val requests = db.write { writer -> DownloadRules.queueNewChapters(writer, edition, refreshed.newChapterIds, at) }

            assertEquals(listOf(three, four), requests.map { it.chapterId })
        }
    }

    @Test
    fun aClaimDiscardedBeforeTheRefreshNoLongerHoldsTheChapterBack() = libraryTest { path ->
        val edition = linked(path)
        withLibrary(path) { db ->
            val one = db.imported(edition, book("B1"))
            db.write { it.imports.discardReading(one, expectedGeneration = 0) }

            assertEquals(listOf(one), db.refresh(edition, book("B2"), book("B1")).map { it.chapterId })
        }
    }
}
