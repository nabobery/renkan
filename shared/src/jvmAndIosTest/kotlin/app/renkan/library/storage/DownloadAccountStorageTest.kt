package app.renkan.library.storage

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

/** How the queue's rows follow a source's new account, the changes that may end a wait, and removed editions. */
class DownloadAccountStorageTest {
    private val at = Instant.fromEpochSeconds(1_000)
    private val digest = "c".repeat(64)
    private val held = DownloadStatus.Waiting(DownloadWait.AccountChanged)
    private val before = AccountToken.random()
    private val after = AccountToken.random()

    private class Source(val id: SourceInstanceId, val edition: EditionId, val chapters: List<ChapterId>)

    /** [count] sources, each with an edition in the library of four chapters of two pages with digests. */
    private suspend fun sources(path: String, count: Int = 2): List<Source> {
        val ids = SourceLinkFixture.addSources(path, profiles = count - 1)
        val sources = withLibrary(path) { db ->
            ids.mapIndexed { index, source ->
                val keys = List(4) { "/s$index/c$it" }
                val ticket = db.read { it.remote.sourceTicket(source) }
                val edition = db.write { it.remote.addEdition(ticket, SourceLinkFixture.listing(keys, seriesKey = "/s$index"), at) }.editionId
                val chapters = db.read { reader -> keys.map { key -> reader.remote.remoteChapters(edition).single { it.key == key }.chapterId } }
                db.write { writer -> chapters.forEach { writer.remote.storePages(ticket, it, null, 2) } }
                Source(source, edition, chapters)
            }
        }
        rawExecute(path, "UPDATE page SET content_sha256 = '$digest', width = 1, height = 1, byte_count = 10")
        return sources
    }

    /** Begins the copy of [chapter]'s pages and keeps its first page as [token] when [kept]. */
    private suspend fun LibraryDatabase.copy(chapter: ChapterId, kept: Boolean = true, token: AccountToken = before) = write { writer ->
        val revision = writer.manifestRevisions(chapter).last()
        val copy = writer.offline.begin(chapter, revision.id, at)
        if (kept) writer.offline.keepPage(copy.id, revision.pages[0].id, digest, 10, at, token)
    }

    private suspend fun LibraryDatabase.tokenOf(chapter: ChapterId): AccountToken? = read { reader ->
        reader.offline.copyOf(chapter, reader.manifestRevisions(chapter).last().id)?.accountToken
    }

    private suspend fun LibraryDatabase.status(chapter: ChapterId): DownloadStatus? = read { it.downloads.requestFor(chapter)?.status }

    /** Changes the request of [chapter] by its ID as it is now. */
    private suspend fun <T> LibraryDatabase.change(chapter: ChapterId, action: DownloadRequestsWriter.(DownloadRequestId) -> T): T {
        val id = read { it.downloads.requestFor(chapter)!!.id }
        return write { it.downloads.action(id) }
    }

    @Test
    fun aNewAccountHoldsEveryRequestThatWouldContinueAPartialCopy() = libraryTest { path ->
        val (one, other) = sources(path)
        withLibrary(path) { db ->
            val (queued, paused, failed, waiting) = one.chapters
            db.write { it.downloads.enqueue(one.chapters + other.chapters.take(1), DownloadOrigin.Person, at) }
            for (chapter in one.chapters + other.chapters.take(1)) db.copy(chapter)
            db.change(paused) { pause(it, DownloadState.Queued) }
            db.change(failed) { finish(it, DownloadState.Queued, DownloadOutcome.Fail(DownloadFailure.PagesChanged)) }
            db.change(waiting) { finish(it, DownloadState.Queued, DownloadOutcome.Wait(DownloadWait.SignInNeeded)) }

            assertEquals(4, db.write { it.downloads.awaitAccount(one.id, after) })

            for (chapter in listOf(queued, paused, failed, waiting)) assertEquals(DownloadStatus.Waiting(DownloadWait.AccountChanged), db.status(chapter), "$chapter")
            assertEquals(DownloadStatus.Queued(), db.status(other.chapters[0]))
            assertNull(db.read { it.downloads.next(at) }?.takeIf { it.chapterId in one.chapters })
            assertEquals(0, db.write { it.downloads.awaitAccount(one.id, after) })
            assertEquals(0, db.write { it.downloads.resumeWaiting() })
        }
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun aNewAccountLeavesRequestsWithoutAKeptPageAlone() = libraryTest { path ->
        val (one) = sources(path)
        withLibrary(path) { db ->
            val (none, empty, complete) = one.chapters
            db.write { it.downloads.enqueue(listOf(none, empty, complete), DownloadOrigin.Person, at) }
            db.copy(empty, kept = false)
            db.copy(complete)
            db.write { writer ->
                val revision = writer.manifestRevisions(complete).last()
                writer.offline.keepPage(writer.offline.copyOf(complete, revision.id)!!.id, revision.pages[1].id, digest, 10, at, before)
            }
            db.write { it.downloads.enqueue(listOf(one.chapters[3]), DownloadOrigin.Person, at) }
            db.copy(one.chapters[3], token = after)

            assertEquals(0, db.write { it.downloads.awaitAccount(one.id, after) })

            for (chapter in listOf(none, empty, complete, one.chapters[3])) assertEquals(DownloadStatus.Queued(), db.status(chapter))
        }
    }

    @Test
    fun aRuleAsksForAChapterWhoseCopyKeptAPageAsAnyOtherAndConfirmsNothing() = libraryTest { path ->
        val (one) = sources(path)
        withLibrary(path) { db ->
            val (cancelled, ruleHeld) = one.chapters
            db.write { it.downloads.enqueue(listOf(cancelled), DownloadOrigin.Person, at) }
            db.copy(cancelled)
            db.copy(ruleHeld)
            assertTrue(db.change(cancelled) { cancel(it, DownloadState.Queued) })
            db.write { it.downloads.enqueue(listOf(ruleHeld), DownloadOrigin.Rule, at) }
            db.change(ruleHeld) { finish(it, DownloadState.Queued, DownloadOutcome.Wait(DownloadWait.AccountChanged)) }

            val asked = db.write { it.downloads.enqueue(listOf(cancelled, ruleHeld), DownloadOrigin.Rule, at) }

            assertEquals(listOf(DownloadStatus.Queued(), held), asked.map { it.status })
            assertEquals(listOf(before, before), listOf(cancelled, ruleHeld).map { db.tokenOf(it) })
            assertEquals(0, db.write { it.downloads.resumeWaiting() })
            assertFailsWith<IllegalArgumentException> {
                db.write { it.downloads.enqueue(listOf(ruleHeld), DownloadOrigin.Rule, at, AccountConfirmation(one.id, after)) }
            }
            assertEquals(held, db.status(ruleHeld))
        }
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun aPersonAskingForAChapterAsTheAccountTheySawConfirmsItsCopy() = libraryTest { path ->
        val (one, other) = sources(path)
        withLibrary(path) { db ->
            val (cancelled, ruleHeld, empty, unasked) = one.chapters
            db.write { it.downloads.enqueue(listOf(cancelled), DownloadOrigin.Person, at) }
            db.write { it.downloads.enqueue(listOf(ruleHeld), DownloadOrigin.Rule, at) }
            db.copy(cancelled)
            db.copy(ruleHeld)
            db.copy(empty, kept = false)
            db.copy(unasked)
            assertTrue(db.change(cancelled) { cancel(it, DownloadState.Queued) })
            db.change(ruleHeld) { finish(it, DownloadState.Queued, DownloadOutcome.Wait(DownloadWait.AccountChanged)) }

            val asked = db.write { it.downloads.enqueue(listOf(cancelled, ruleHeld, empty), DownloadOrigin.Person, at, AccountConfirmation(one.id, after)) }

            assertEquals(List(3) { DownloadStatus.Queued() }, asked.map { it.status })
            assertEquals(List(3) { DownloadOrigin.Person }, asked.map { it.origin })
            assertEquals(listOf(after, after, null, before), one.chapters.map { db.tokenOf(it) })
            assertFailsWith<DownloadRequestStaleException> {
                db.write { it.downloads.enqueue(listOf(unasked, other.chapters[0]), DownloadOrigin.Person, at, AccountConfirmation(one.id, after)) }
            }
            assertEquals(before, db.tokenOf(unasked), "nothing is stored when a chapter is of another source")
            assertNull(db.status(unasked))
        }
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun confirmingAnAccountQueuesTheRequestAndGivesItsCopyThatAccountInOneWrite() = libraryTest { path ->
        val (one, other) = sources(path)
        withLibrary(path) { db ->
            val (chapter, queued) = one.chapters
            db.write { it.downloads.enqueue(listOf(chapter, queued, other.chapters[0]), DownloadOrigin.Rule, at) }
            db.copy(chapter)
            db.copy(queued)
            db.copy(other.chapters[0])
            db.change(chapter) { finish(it, DownloadState.Queued, DownloadOutcome.Wait(DownloadWait.AccountChanged)) }
            db.change(other.chapters[0]) { finish(it, DownloadState.Queued, DownloadOutcome.Wait(DownloadWait.AccountChanged)) }

            assertFalse(db.change(queued) { confirm(it, AccountConfirmation(one.id, after)) }, "only a request that waits for the person is confirmed")
            assertEquals(before, db.tokenOf(queued))
            assertFailsWith<DownloadRequestStaleException> { db.change(other.chapters[0]) { confirm(it, AccountConfirmation(one.id, after)) } }
            assertEquals(before, db.tokenOf(other.chapters[0]))
            assertEquals(held, db.status(other.chapters[0]))
            runCatching {
                db.write { writer ->
                    writer.downloads.confirm(writer.downloads.requestFor(chapter)!!.id, AccountConfirmation(one.id, after))
                    error("rolled back")
                }
            }
            assertEquals(before, db.tokenOf(chapter))
            assertEquals(held, db.status(chapter))

            assertTrue(db.change(chapter) { confirm(it, AccountConfirmation(one.id, after)) })

            assertEquals(DownloadStatus.Queued(), db.status(chapter))
            assertEquals(after, db.tokenOf(chapter))
            assertEquals(DownloadOrigin.Rule, db.read { it.downloads.requestFor(chapter)?.origin })
            assertFalse(db.change(chapter) { confirm(it, AccountConfirmation(one.id, AccountToken.random())) })
            assertEquals(after, db.tokenOf(chapter))
        }
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun resumingAnotherWaitThanTheOneTheRequestHasNowLeavesItWaitingForTheNewAccount() = libraryTest { path ->
        val (one) = sources(path)
        withLibrary(path) { db ->
            val chapter = one.chapters[0]
            db.write { it.downloads.enqueue(listOf(chapter), DownloadOrigin.Person, at) }
            db.copy(chapter)
            db.change(chapter) { finish(it, DownloadState.Queued, DownloadOutcome.Wait(DownloadWait.SignInNeeded)) }
            assertEquals(1, db.write { it.downloads.awaitAccount(one.id, after) })

            assertFalse(db.change(chapter) { resume(it, DownloadStatus.Waiting(DownloadWait.SignInNeeded)) }, "the person saw the wait before")
            assertEquals(held, db.status(chapter))
            assertFalse(db.change(chapter) { resume(it, held) }, "only a confirmation ends it")
            assertEquals(held, db.status(chapter))
            assertTrue(db.change(chapter) { confirm(it, AccountConfirmation(one.id, after)) })
            assertEquals(DownloadStatus.Queued(), db.status(chapter))
        }
    }

    @Test
    fun theNextRequestSkipsOneWhoseCopyIsBeingDeleted() = libraryTest { path ->
        val (one) = sources(path)
        withLibrary(path) { db ->
            val (deleting, other) = one.chapters
            db.write { it.downloads.enqueue(listOf(deleting, other), DownloadOrigin.Person, at) }
            db.copy(deleting)
            db.write { writer -> assertTrue(writer.offline.markReleasing(writer.offline.copyOf(deleting, writer.manifestRevisions(deleting).last().id)!!.id)) }

            assertEquals(other, db.read { it.downloads.next(at) }?.chapterId)
            assertEquals(DownloadStatus.Queued(), db.status(deleting))
        }
    }

    @Test
    fun aRemovedEditionsHeldRequestStaysHeldAndCanBeConfirmedOnceRestored() = libraryTest { path ->
        val (one) = sources(path)
        withLibrary(path) { db ->
            val chapter = one.chapters[0]
            db.write { it.downloads.enqueue(listOf(chapter), DownloadOrigin.Person, at) }
            db.copy(chapter)
            db.write { it.removeEdition(one.edition, at) }
            assertEquals(DownloadStatus.Paused(DownloadPause.EditionRemoved), db.status(chapter))

            assertEquals(1, db.write { it.downloads.awaitAccount(one.id, after) })
            assertEquals(held, db.status(chapter))
            assertFalse(db.change(chapter) { confirm(it, AccountConfirmation(one.id, after)) })
            assertEquals(before, db.tokenOf(chapter), "nothing is confirmed of a removed edition")

            db.write { it.restoreEdition(one.edition) }
            assertTrue(db.change(chapter) { confirm(it, AccountConfirmation(one.id, after)) })
            assertEquals(chapter, db.read { it.downloads.next(at) }?.chapterId)
        }
    }

    @Test
    fun removingAnEditionPausesItsRequestsInTheSameWrite() = libraryTest { path ->
        val (one, other) = sources(path)
        withLibrary(path) { db ->
            db.write { it.downloads.enqueue(one.chapters.take(2) + other.chapters.take(1), DownloadOrigin.Person, at) }
            db.change(one.chapters[1]) { finish(it, DownloadState.Queued, DownloadOutcome.Wait(DownloadWait.SiteNotApproved)) }

            db.write { it.removeEdition(one.edition, at) }

            for (chapter in one.chapters.take(2)) assertEquals(DownloadStatus.Paused(DownloadPause.EditionRemoved), db.status(chapter))
            assertEquals(DownloadStatus.Queued(), db.status(other.chapters[0]))

            runCatching { db.write { it.removeEdition(other.edition, at); error("rolled back") } }
            assertEquals(DownloadStatus.Queued(), db.status(other.chapters[0]))
        }
    }

    @Test
    fun aChangeOfTheSourcesQueuesEveryWaitButANewAccount() = libraryTest { path ->
        val (one, other) = sources(path)
        withLibrary(path) { db ->
            val waits = DownloadWait.entries
            val chapters = one.chapters + other.chapters
            db.write { it.downloads.enqueue(chapters, DownloadOrigin.Person, at) }
            waits.forEachIndexed { index, reason ->
                db.change(chapters[index]) { finish(it, DownloadState.Queued, DownloadOutcome.Wait(reason)) }
            }
            db.change(chapters[6]) { pause(it, DownloadState.Queued) }
            db.write { it.removeEdition(other.edition, at) }

            assertEquals(4, db.write { it.downloads.resumeWaiting() })

            for (index in 0..3) assertEquals(DownloadStatus.Queued(), db.status(chapters[index]), "${waits[index]}")
            assertEquals(DownloadStatus.Paused(DownloadPause.EditionRemoved), db.status(chapters[4]))
            assertEquals(DownloadStatus.Waiting(DownloadWait.AccountChanged), db.status(chapters[5]))
            assertEquals(DownloadStatus.Paused(DownloadPause.EditionRemoved), db.status(chapters[6]))
        }
    }

    @Test
    fun theNextRequestSkipsTheSourcesThatWait() = libraryTest { path ->
        val (one, other) = sources(path)
        withLibrary(path) { db ->
            db.write { it.downloads.enqueue(listOf(one.chapters[0], other.chapters[0], one.chapters[1]), DownloadOrigin.Person, at) }

            assertEquals(one.chapters[0], db.read { it.downloads.next(at, skipping = emptySet()) }?.chapterId)
            assertEquals(other.chapters[0], db.read { it.downloads.next(at, skipping = setOf(one.id)) }?.chapterId)
            assertNull(db.read { it.downloads.next(at, skipping = setOf(one.id, other.id)) })
        }
    }
}
