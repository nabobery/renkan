package app.renkan.library.storage

import app.renkan.backup.AndroidBackupApp
import app.renkan.backup.ExportChoices
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

class DownloadQueueStorageTest {
    private val at = Instant.fromEpochSeconds(1_000)
    private val later = at + 5.minutes

    private fun book(name: String, chapters: Int) = LocalEditionImport(
        seriesTitle = name,
        editionName = null,
        containerReference = name,
        chapters = List(chapters) { LocalChapterImport("$name/$it.cbz", "$it", null, pagesNamed("1.png")) },
    )

    private class Book(val edition: EditionId, val chapters: List<ChapterId>)

    private suspend fun LibraryDatabase.add(name: String = "Queue", chapters: Int = 4): Book {
        val result = write { it.importEdition(book(name, chapters)) }
        return Book(result.editionId, result.chapters.map { it.chapterId })
    }

    private suspend fun LibraryDatabase.queue(): List<ChapterId> = read { reader -> reader.downloads.requests().map { it.chapterId } }

    private suspend fun LibraryDatabase.request(chapter: ChapterId): DownloadRequest = read { it.downloads.requestFor(chapter) }!!

    /** Changes the request of [chapter] by its ID as it is now. */
    private suspend fun <T> LibraryDatabase.change(chapter: ChapterId, action: DownloadRequestsWriter.(DownloadRequestId) -> T): T {
        val id = request(chapter).id
        return write { it.downloads.action(id) }
    }

    @Test
    fun skippingASourceOnMeteredAllowsAnExplicitlyUnrestrictedTitle() = libraryTest { path ->
        val skipped = SourceLinkFixture.addSources(path).first()
        val ticket = SourceLinkFixture.ticket(path, skipped)
        withLibrary(path) { db ->
            val remote = db.write { it.remote.addEdition(ticket, SourceLinkFixture.listing(listOf("/one")), ImportFixture.at) }
            val first = db.read { it.chapters(remote.editionId).single().id }
            val allowed = db.add("Allowed", 1)
            val (a, b) = db.write {
                it.settings.setOnlyUnmetered(allowed.edition, false)
                it.downloads.enqueue(listOf(first, allowed.chapters.single()), DownloadOrigin.Person, at)
            }
            assertEquals(a, db.read { it.downloads.next(at, metered = true) })
            assertEquals(b, db.read { it.downloads.next(at, skipping = setOf(skipped), metered = true) })
        }
    }

    @Test
    fun aMeteredNetworkSkipsOnlyTheTitlesThatRequireUnmetered() = libraryTest { path ->
        withLibrary(path) { db ->
            val strict = db.add("Strict", 1)
            val allowed = db.add("Allowed", 1)
            val (first, second) = db.write {
                it.settings.setOnlyUnmetered(strict.edition, true)
                it.downloads.enqueue(strict.chapters + allowed.chapters, DownloadOrigin.Person, at)
            }
            assertEquals(second, db.read { it.downloads.next(at, metered = true) })
            assertEquals(first, db.read { it.downloads.next(at) })
            db.write { it.settings.setOnlyUnmetered(allowed.edition, true) }
            assertNull(db.read { it.downloads.next(at, metered = true) })
            assertEquals(strict.chapters + allowed.chapters, db.queue())
        }
    }

    @Test
    fun askingTwiceKeepsOneRequestInItsPlace() = libraryTest { path ->
        withLibrary(path) { db ->
            val (a, b, c) = db.add().chapters
            val first = db.write { it.downloads.enqueue(listOf(a, b), DownloadOrigin.Person, at) }
            assertEquals(listOf(a, b), first.map { it.chapterId })
            assertEquals(listOf(0, 1), first.map { it.position })
            assertEquals(DownloadRequest(first[0].id, a, db.read { it.manifestRevisions(a).last().id }, 0, DownloadStatus.Queued(), 0, DownloadOrigin.Person, at), first[0])

            val second = db.write { it.downloads.enqueue(listOf(c, b, c), DownloadOrigin.Rule, later) }

            assertEquals(listOf(c, b), second.map { it.chapterId })
            assertEquals(first[1], second[1])
            assertEquals(listOf(a, b, c), db.queue())
            assertEquals(listOf(0, 1, 2), db.read { r -> r.downloads.requests().map { it.position } })
            assertEquals(DownloadOrigin.Rule, db.request(c).origin)
            assertEquals(first[0], db.read { it.downloads.next(at) })
        }
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun aPersonAskingForWhatARuleAskedForMakesItThePersons() = libraryTest { path ->
        withLibrary(path) { db ->
            val (a, b) = db.add().chapters
            val (ruled) = db.write { it.downloads.enqueue(listOf(a), DownloadOrigin.Rule, at) }
            db.write { it.downloads.enqueue(listOf(b), DownloadOrigin.Person, at) }

            db.write { it.downloads.enqueue(listOf(a), DownloadOrigin.Person, later) }

            assertEquals(ruled.copy(origin = DownloadOrigin.Person), db.request(a))
            db.write { it.downloads.enqueue(listOf(a), DownloadOrigin.Rule, later) }
            assertEquals(DownloadOrigin.Person, db.request(a).origin)
            assertEquals(listOf(a, b), db.queue())
        }
    }

    @Test
    fun aLateFinishOfACancelledRequestLeavesTheNewOneAlone() = libraryTest { path ->
        withLibrary(path) { db ->
            val (a, b) = db.add().chapters
            db.write { it.downloads.enqueue(listOf(a, b), DownloadOrigin.Person, at) }
            val old = db.request(a)
            assertEquals(old, db.read { it.downloads.next(at) })

            assertTrue(db.write { it.downloads.cancel(old.id, DownloadState.Queued) })
            assertFalse(db.write { it.downloads.cancel(old.id, DownloadState.Queued) })
            assertEquals(0, db.request(b).position)
            val (again) = db.write { it.downloads.enqueue(listOf(a), DownloadOrigin.Person, later) }
            assertNotEquals(old.id, again.id)
            assertEquals(listOf(b, a), db.queue())

            for (outcome in listOf(DownloadOutcome.Downloaded, DownloadOutcome.RetryAt(later), DownloadOutcome.Fail(DownloadFailure.RetriesExhausted))) {
                assertFalse(db.write { it.downloads.finish(old.id, DownloadState.Queued, outcome) }, "$outcome")
            }
            assertFalse(db.write { it.downloads.moveTo(old.id, DownloadState.Queued, 0) })
            assertFalse(db.write { it.downloads.pause(old.id, DownloadState.Queued) })
            assertEquals(again, db.request(a))
            assertNull(db.read { it.downloads.request(old.id) })
        }
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun movingRequestsWhileOneRunsKeepsItsFinish() = libraryTest { path ->
        withLibrary(path) { db ->
            val (a, b, c, d) = db.add().chapters
            db.write { it.downloads.enqueue(listOf(a, b, c, d), DownloadOrigin.Person, at) }
            val running = db.read { it.downloads.next(at) }!!
            assertEquals(a, running.chapterId)

            assertTrue(db.write { it.downloads.moveTo(running.id, DownloadState.Queued, 2) })
            assertEquals(listOf(b, c, a, d), db.queue())
            assertTrue(db.change(d) { moveTo(it, DownloadState.Queued, 0) })
            assertEquals(listOf(d, b, c, a), db.queue())
            assertTrue(db.change(b) { moveTo(it, DownloadState.Queued, 99) })
            assertEquals(listOf(d, c, a, b), db.queue())
            assertFalse(db.change(c) { moveTo(it, DownloadState.Paused, 0) })
            assertEquals(listOf(0, 1, 2, 3), db.read { r -> r.downloads.requests().map { it.position } })

            assertTrue(db.write { it.downloads.finish(running.id, DownloadState.Queued, DownloadOutcome.Downloaded) })

            assertEquals(listOf(d, c, b), db.queue())
            assertEquals(listOf(0, 1, 2), db.read { r -> r.downloads.requests().map { it.position } })
            assertEquals(d, db.read { it.downloads.next(at) }?.chapterId)
        }
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun theNextRequestSkipsWaitingPausedFailedAndBackingOff() = libraryTest { path ->
        withLibrary(path) { db ->
            val chapters = db.add(chapters = 5).chapters
            val (a, b, c, d, e) = chapters
            db.write { it.downloads.enqueue(chapters, DownloadOrigin.Person, at) }

            assertTrue(db.change(a) { finish(it, DownloadState.Queued, DownloadOutcome.RetryAt(later)) })
            assertTrue(db.change(b) { finish(it, DownloadState.Queued, DownloadOutcome.Wait(DownloadWait.SignInNeeded)) })
            assertTrue(db.change(c) { pause(it, DownloadState.Queued) })
            assertTrue(db.change(d) { finish(it, DownloadState.Queued, DownloadOutcome.Fail(DownloadFailure.PagesChanged)) })

            assertEquals(DownloadStatus.Queued(later), db.request(a).status)
            assertEquals(1, db.request(a).attempts)
            assertEquals(DownloadStatus.Waiting(DownloadWait.SignInNeeded), db.request(b).status)
            assertEquals(0, db.request(b).attempts, "a refusal spends no attempt")
            assertEquals(DownloadStatus.Paused(DownloadPause.ByPerson), db.request(c).status)
            assertEquals(DownloadStatus.Failed(DownloadFailure.PagesChanged), db.request(d).status)
            assertEquals(1, db.request(d).attempts)
            assertEquals(listOf(a, b, c, d, e), db.queue())

            assertEquals(e, db.read { it.downloads.next(at) }?.chapterId)
            assertEquals(a, db.read { it.downloads.next(later) }?.chapterId)
            assertFalse(db.change(b) { finish(it, DownloadState.Queued, DownloadOutcome.Downloaded) })
            assertTrue(db.change(e) { finish(it, DownloadState.Queued, DownloadOutcome.Downloaded) })
            assertNull(db.read { it.downloads.next(at) })

            assertTrue(db.change(b) { resume(it, DownloadStatus.Waiting(DownloadWait.SignInNeeded)) })
            assertTrue(db.change(c) { resume(it, DownloadStatus.Paused(DownloadPause.ByPerson)) })
            assertFalse(db.change(d) { resume(it, DownloadStatus.Paused(DownloadPause.ByPerson)) })
            assertEquals(b, db.read { it.downloads.next(at) }?.chapterId)
            assertEquals(DownloadStatus.Queued(), db.request(c).status)

            val failed = db.request(d)
            for (state in DownloadState.entries - DownloadState.Failed) {
                assertFalse(db.change(d) { retry(it, state) }, "retry as $state")
            }
            assertEquals(failed, db.request(d))
            assertTrue(db.change(d) { retry(it, DownloadState.Failed) })
            assertEquals(DownloadStatus.Queued(), db.request(d).status)
            assertEquals(0, db.request(d).attempts)
            assertFalse(db.change(d) { retry(it, DownloadState.Failed) })
            assertFalse(db.change(d) { retry(it, DownloadState.Queued) })
        }
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun pausingEverythingLeavesFailedRequestsAndResumingLeavesRemovedEditions() = libraryTest { path ->
        withLibrary(path) { db ->
            val kept = db.add("Kept", chapters = 3).chapters
            val removed = db.add("Removed", chapters = 3)
            val (a, b, c) = kept
            val (x, y, z) = removed.chapters
            db.write { it.downloads.enqueue(kept + removed.chapters, DownloadOrigin.Person, at) }
            db.change(b) { finish(it, DownloadState.Queued, DownloadOutcome.Wait(DownloadWait.SiteNotApproved)) }
            db.change(c) { finish(it, DownloadState.Queued, DownloadOutcome.Fail(DownloadFailure.RetriesExhausted)) }
            db.change(y) { pause(it, DownloadState.Queued) }
            db.change(z) { finish(it, DownloadState.Queued, DownloadOutcome.Fail(DownloadFailure.RetriesExhausted)) }
            db.change(x) { finish(it, DownloadState.Queued, DownloadOutcome.RetryAt(later)) }

            assertEquals(2, db.write { it.downloads.pauseFor(removed.edition) })

            assertEquals(DownloadStatus.Paused(DownloadPause.EditionRemoved), db.request(x).status)
            assertEquals(DownloadStatus.Paused(DownloadPause.EditionRemoved), db.request(y).status)
            assertEquals(DownloadStatus.Failed(DownloadFailure.RetriesExhausted), db.request(z).status)
            assertEquals(DownloadStatus.Queued(), db.request(a).status)

            assertEquals(2, db.write { it.downloads.pauseAll() })
            assertEquals(DownloadStatus.Paused(DownloadPause.ByPerson), db.request(a).status)
            assertEquals(DownloadStatus.Paused(DownloadPause.ByPerson), db.request(b).status)
            assertEquals(DownloadStatus.Failed(DownloadFailure.RetriesExhausted), db.request(c).status)
            assertNull(db.read { it.downloads.next(later) })

            assertEquals(2, db.write { it.downloads.resumeAll() })
            assertEquals(listOf(DownloadStatus.Queued(), DownloadStatus.Queued()), listOf(db.request(a).status, db.request(b).status))
            assertEquals(DownloadStatus.Paused(DownloadPause.EditionRemoved), db.request(x).status)
            assertEquals(a, db.read { it.downloads.next(later) }?.chapterId)
            assertEquals(listOf(a, b, c, x, y, z), db.queue())
        }
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun everyReasonIsAWordTheSchemaKeeps() = libraryTest { path ->
        withLibrary(path) { db ->
            val statuses = DownloadWait.entries.map { DownloadStatus.Waiting(it) } + DownloadFailure.entries.map { DownloadStatus.Failed(it) } +
                DownloadStatus.Paused(DownloadPause.ByPerson)
            val chapters = db.add(chapters = statuses.size).chapters
            val removed = db.add("Removed", chapters = 1)
            db.write { it.downloads.enqueue(chapters + removed.chapters, DownloadOrigin.Rule, at) }
            for ((chapter, status) in chapters.zip(statuses)) {
                when (status) {
                    is DownloadStatus.Waiting -> db.change(chapter) { finish(it, DownloadState.Queued, DownloadOutcome.Wait(status.reason)) }
                    is DownloadStatus.Failed -> db.change(chapter) { finish(it, DownloadState.Queued, DownloadOutcome.Fail(status.reason)) }
                    else -> db.change(chapter) { pause(it, DownloadState.Queued) }
                }
            }
            assertEquals(1, db.write { it.downloads.pauseFor(removed.edition) })

            val all = statuses + DownloadStatus.Paused(DownloadPause.EditionRemoved)
            assertEquals(all, db.read { r -> r.downloads.requests().map { it.status } })
            assertEquals(DownloadWait.entries.size + DownloadFailure.entries.size + DownloadPause.entries.size, all.toSet().size)
        }
    }

    @Test
    fun onlyChaptersInTheLibraryCanBeAskedFor() = libraryTest { path ->
        withLibrary(path) { db ->
            val (a) = db.add().chapters
            val gone = db.add("Gone", chapters = 1)
            db.write { it.removeEdition(gone.edition, at) }

            assertFailsWith<DownloadRequestStaleException> { db.write { it.downloads.enqueue(listOf(a, ChapterId("missing")), DownloadOrigin.Person, at) } }
            assertFailsWith<DownloadRequestStaleException> { db.write { it.downloads.enqueue(listOf(a, gone.chapters.single()), DownloadOrigin.Rule, at) } }

            assertEquals(emptyList(), db.queue())
        }
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun aRemovedEditionsRequestsComeBackOnlyOnceItIsRestored() = libraryTest { path ->
        withLibrary(path) { db ->
            val book = db.add(chapters = 2)
            val (a, b) = book.chapters
            db.write { it.downloads.enqueue(book.chapters, DownloadOrigin.Person, at) }
            db.change(b) { finish(it, DownloadState.Queued, DownloadOutcome.Fail(DownloadFailure.RetriesExhausted)) }
            db.write { it.removeEdition(book.edition, at) }
            assertEquals(DownloadStatus.Paused(DownloadPause.EditionRemoved), db.request(a).status, "paused by the removal")
            assertEquals(0, db.write { it.downloads.pauseFor(book.edition) })
            val before = db.read { it.downloads.requests() }

            assertFalse(db.change(a) { resume(it, DownloadStatus.Paused(DownloadPause.EditionRemoved)) }, "paused for the removal")
            assertFalse(db.change(b) { retry(it, DownloadState.Failed) }, "failed, then removed")
            assertEquals(0, db.write { it.downloads.resumeAll() })
            assertEquals(before, db.read { it.downloads.requests() })

            db.write { it.restoreEdition(book.edition) }

            assertTrue(db.change(a) { resume(it, DownloadStatus.Paused(DownloadPause.EditionRemoved)) })
            assertTrue(db.change(b) { retry(it, DownloadState.Failed) })
            assertEquals(List(2) { DownloadStatus.Queued() }, db.read { r -> r.downloads.requests().map { it.status } })
        }
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun attemptsFinishOnlyQueuedRequestsOfEditionsInTheLibrary() = libraryTest { path ->
        withLibrary(path) { db ->
            val (a) = db.add("Live", chapters = 1).chapters
            val paused = db.add("Paused", chapters = 1)
            val gone = db.add("Gone", chapters = 1)
            val (x) = paused.chapters
            val (z) = gone.chapters
            db.write { it.downloads.enqueue(listOf(a, x, z), DownloadOrigin.Person, at) }
            db.change(a) { finish(it, DownloadState.Queued, DownloadOutcome.Wait(DownloadWait.AccountChanged)) }
            db.write { it.removeEdition(paused.edition, at) }
            db.write { it.downloads.pauseFor(paused.edition) }
            db.write { it.removeEdition(gone.edition, at) }
            val before = db.read { it.downloads.requests() }
            assertEquals(DownloadStatus.Paused(DownloadPause.EditionRemoved), db.request(x).status)

            val outcomes = listOf(
                DownloadOutcome.Downloaded,
                DownloadOutcome.RetryAt(later),
                DownloadOutcome.Wait(DownloadWait.SignInNeeded),
                DownloadOutcome.Fail(DownloadFailure.RetriesExhausted),
            )
            for (outcome in outcomes) {
                assertFalse(db.change(a) { finish(it, DownloadState.Waiting, outcome) }, "waiting for the account: $outcome")
                assertFalse(db.change(x) { finish(it, DownloadState.Paused, outcome) }, "paused for the removal: $outcome")
            }
            assertFalse(db.change(z) { finish(it, DownloadState.Queued, DownloadOutcome.RetryAt(later)) }, "a removed edition is not tried again")

            assertEquals(before, db.read { it.downloads.requests() })
            assertNull(db.read { it.downloads.next(later) })
        }
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun theNextRequestIsOfAnEditionInTheLibrary() = libraryTest { path ->
        val profile = SourceLinkFixture.addSources(path).first()
        val ticket = SourceLinkFixture.ticket(path, profile)
        val (outside, removed, live) = withLibrary(path) { db ->
            val edition = db.write { it.remote.addEdition(ticket, SourceLinkFixture.listing(listOf("/one")), ImportFixture.at) }
            val outside = db.read { it.chapters(edition.editionId) }.single().id
            val removed = db.add("Removed", chapters = 1)
            val (live) = db.add("Live", chapters = 1).chapters
            db.write { it.downloads.enqueue(listOf(outside, removed.chapters.single(), live), DownloadOrigin.Rule, at) }
            db.write { it.removeEdition(removed.edition, at) }
            assertEquals(DownloadStatus.Paused(DownloadPause.EditionRemoved), db.request(removed.chapters.single()).status)
            Triple(outside, removed.chapters.single(), live)
        }
        rawExecute(path, "UPDATE remote_edition SET added = 0")
        // As a request of a removed edition would be if anything queued it again.
        rawExecute(path, "UPDATE download_request SET state = 'queued', reason = NULL WHERE chapter_id = '${removed.value}'")
        withLibrary(path) { db ->
            assertEquals(listOf(outside, removed, live), db.queue())
            assertEquals(DownloadStatus.Queued(), db.request(removed).status)
            assertEquals(live, db.read { it.downloads.next(at) }?.chapterId)
        }
        withLibrary(path) { db -> assertEquals(live, db.read { it.downloads.next(later) }?.chapterId, "reopened") }
    }

    @Test
    fun aRequestAskedForBeforeItsPagesWereKnownGetsThemOnce() = libraryTest { path ->
        val profile = SourceLinkFixture.addSources(path).first()
        val ticket = SourceLinkFixture.ticket(path, profile)
        val (first, second) = withLibrary(path) { db ->
            val edition = db.write { it.remote.addEdition(ticket, SourceLinkFixture.listing(listOf("/one", "/two"), seriesKey = "/series"), ImportFixture.at) }
            val chapters = db.read { it.chapters(edition.editionId) }.map { it.id }
            val requests = db.write { it.downloads.enqueue(chapters, DownloadOrigin.Person, at) }
            assertEquals(listOf(null, null), requests.map { it.revisionId })
            requests
        }
        rawExecute(
            path,
            "INSERT INTO manifest_revision (id, chapter_id, revision) VALUES ('one-1', '${first.chapterId.value}', 1), " +
                "('one-2', '${first.chapterId.value}', 2), ('two-1', '${second.chapterId.value}', 1)",
        )
        withLibrary(path) { db ->
            assertFalse(db.write { it.downloads.pinPages(first.id, DownloadState.Paused, ManifestRevisionId("one-1")) }, "another state")
            assertTrue(db.write { it.downloads.pinPages(first.id, DownloadState.Queued, ManifestRevisionId("one-1")) })
            assertFailsWith<DownloadRequestStaleException> {
                db.write { it.downloads.pinPages(second.id, DownloadState.Queued, ManifestRevisionId("one-1")) }
            }
            assertNull(db.request(second.chapterId).revisionId)
        }
        withLibrary(path) { db ->
            assertEquals(first.copy(revisionId = ManifestRevisionId("one-1")), db.request(first.chapterId))
            assertFalse(db.write { it.downloads.pinPages(first.id, DownloadState.Queued, ManifestRevisionId("one-2")) }, "pages already known")
            db.change(first.chapterId) { finish(it, DownloadState.Queued, DownloadOutcome.Fail(DownloadFailure.PagesChanged)) }
            assertFalse(db.write { it.downloads.pinPages(first.id, DownloadState.Failed, ManifestRevisionId("one-2")) }, "failed too")
            assertEquals(ManifestRevisionId("one-1"), db.request(first.chapterId).revisionId)
            assertTrue(db.write { it.downloads.pinPages(second.id, DownloadState.Queued, ManifestRevisionId("two-1")) })
        }
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun pausedAndFailedRequestsGetTheirFirstPagesOnce() = libraryTest { path ->
        val profile = SourceLinkFixture.addSources(path).first()
        val ticket = SourceLinkFixture.ticket(path, profile)
        val (paused, failed) = withLibrary(path) { db ->
            val edition = db.write { it.remote.addEdition(ticket, SourceLinkFixture.listing(listOf("/one", "/two"), seriesKey = "/series"), ImportFixture.at) }
            val chapters = db.read { it.chapters(edition.editionId) }.map { it.id }
            val requests = db.write { it.downloads.enqueue(chapters, DownloadOrigin.Person, at) }
            assertTrue(db.write { it.downloads.pause(requests[0].id, DownloadState.Queued) })
            assertTrue(db.write { it.downloads.finish(requests[1].id, DownloadState.Queued, DownloadOutcome.Fail(DownloadFailure.RetriesExhausted)) })
            chapters.map { db.request(it) }
        }
        assertEquals(DownloadStatus.Paused(DownloadPause.ByPerson), paused.status)
        assertEquals(DownloadStatus.Failed(DownloadFailure.RetriesExhausted), failed.status)
        assertEquals(listOf(null, null), listOf(paused.revisionId, failed.revisionId))
        rawExecute(
            path,
            "INSERT INTO manifest_revision (id, chapter_id, revision) VALUES ('one-1', '${paused.chapterId.value}', 1), " +
                "('two-1', '${failed.chapterId.value}', 1), ('two-2', '${failed.chapterId.value}', 2)",
        )
        withLibrary(path) { db ->
            assertTrue(db.write { it.downloads.pinPages(paused.id, DownloadState.Paused, ManifestRevisionId("one-1")) })
            assertEquals(paused.copy(revisionId = ManifestRevisionId("one-1")), db.request(paused.chapterId), "status and attempts unchanged")

            assertTrue(db.write { it.downloads.pinPages(failed.id, DownloadState.Failed, ManifestRevisionId("two-1")) })
            assertFalse(db.write { it.downloads.pinPages(failed.id, DownloadState.Failed, ManifestRevisionId("two-2")) }, "pinned once")
            assertEquals(failed.copy(revisionId = ManifestRevisionId("two-1")), db.request(failed.chapterId))
            assertEquals(1, db.request(failed.chapterId).attempts)
        }
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun removingAnEditionTakesOverAPersonsPauseThatResumingEverythingLeaves() = libraryTest { path ->
        withLibrary(path) { db ->
            val book = db.add(chapters = 1)
            val (a) = book.chapters
            db.write { it.downloads.enqueue(book.chapters, DownloadOrigin.Person, at) }
            assertTrue(db.change(a) { pause(it, DownloadState.Queued) })
            db.write { it.removeEdition(book.edition, at) }

            assertEquals(0, db.write { it.downloads.resumeAll() })
            assertEquals(DownloadStatus.Paused(DownloadPause.EditionRemoved), db.request(a).status, "the removal took the person's pause over")

            db.write { it.restoreEdition(book.edition) }
            assertEquals(0, db.write { it.downloads.resumeAll() })
            assertTrue(db.change(a) { resume(it, DownloadStatus.Paused(DownloadPause.EditionRemoved)) })
            assertEquals(DownloadStatus.Queued(), db.request(a).status)
        }
    }

    @Test
    fun chaptersOfEditionsOutsideTheLibraryCannotBeAskedFor() = libraryTest { path ->
        val profile = SourceLinkFixture.addSources(path).first()
        val ticket = SourceLinkFixture.ticket(path, profile)
        val outside = withLibrary(path) { db ->
            val edition = db.write { it.remote.addEdition(ticket, SourceLinkFixture.listing(listOf("/one")), ImportFixture.at) }
            db.read { it.chapters(edition.editionId) }.single().id
        }
        rawExecute(path, "UPDATE remote_edition SET added = 0")
        withLibrary(path) { db ->
            val (a) = db.add().chapters

            assertFailsWith<DownloadRequestStaleException> { db.write { it.downloads.enqueue(listOf(outside), DownloadOrigin.Rule, at) } }
            assertFailsWith<DownloadRequestStaleException> { db.write { it.downloads.enqueue(listOf(a, outside), DownloadOrigin.Person, at) } }

            assertEquals(emptyList(), db.queue())
        }
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun aRequestWaitingForTheNewAccountWaitsUntilThePersonConfirmsIt() = libraryTest { path ->
        val accountChanged = DownloadStatus.Waiting(DownloadWait.AccountChanged)
        val (book, waiting) = withLibrary(path) { db ->
            val book = db.add(chapters = 2)
            db.write { it.downloads.enqueue(book.chapters, DownloadOrigin.Person, at) }
            db.change(book.chapters[0]) { finish(it, DownloadState.Queued, DownloadOutcome.Wait(DownloadWait.AccountChanged)) }
            book to db.request(book.chapters[0])
        }
        assertEquals(accountChanged, waiting.status)
        withLibrary(path) { db ->
            assertEquals(1, db.write { it.downloads.pauseAll() })
            assertEquals(waiting, db.request(book.chapters[0]), "pause all")
        }
        withLibrary(path) { db ->
            assertEquals(1, db.write { it.downloads.resumeAll() })
            assertEquals(waiting, db.request(book.chapters[0]), "pause all, then resume all")

            assertFalse(db.write { it.downloads.pause(waiting.id, DownloadState.Waiting) })
            assertFalse(db.write { it.downloads.resume(waiting.id, DownloadStatus.Paused(DownloadPause.ByPerson)) })
            assertEquals(waiting, db.request(book.chapters[0]), "pause, then resume")

            db.write { it.removeEdition(book.edition, at) }
            assertEquals(DownloadStatus.Paused(DownloadPause.EditionRemoved), db.request(book.chapters[1]).status)
            assertEquals(0, db.write { it.downloads.pauseFor(book.edition) })
            assertEquals(waiting, db.request(book.chapters[0]), "removed")
        }
        withLibrary(path) { db ->
            assertFalse(db.write { it.downloads.resume(waiting.id, accountChanged) }, "not while removed")
            db.write { it.restoreEdition(book.edition) }
            db.change(book.chapters[1]) { resume(it, DownloadStatus.Paused(DownloadPause.EditionRemoved)) }
            assertEquals(1, db.write { it.downloads.pauseAll() })
            assertEquals(1, db.write { it.downloads.resumeAll() })
            assertEquals(accountChanged, db.request(book.chapters[0]).status, "restored")
        }
        withLibrary(path) { db ->
            assertEquals(accountChanged, db.request(book.chapters[0]).status, "reopened")
            assertNull(db.read { it.downloads.next(later) }?.takeIf { it.id == waiting.id })

            assertFalse(db.write { it.downloads.resume(waiting.id, accountChanged) }, "only a confirmation ends it")
            assertEquals(accountChanged, db.request(book.chapters[0]).status)
        }
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun aRequestTakesNewPagesOnlyOfItsOwnChapter() = libraryTest { path ->
        withLibrary(path) { db ->
            val (a, b) = db.add().chapters
            val (request) = db.write { it.downloads.enqueue(listOf(a), DownloadOrigin.Person, at) }
            db.write { it.importEdition(book("Queue", 4).let { book -> book.copy(chapters = book.chapters.mapIndexed { i, c -> if (i == 0) c.copy(pages = pagesNamed("new.png")) else c }) }) }
            val next = db.read { it.manifestRevisions(a).last().id }
            assertNotEquals(request.revisionId, next)

            val other = db.read { it.manifestRevisions(b).last().id }
            assertFalse(db.write { it.downloads.usePages(request.id, DownloadState.Queued, next) }, "a queued request keeps its pages")
            assertEquals(request, db.request(a))
            assertTrue(db.write { it.downloads.finish(request.id, DownloadState.Queued, DownloadOutcome.Fail(DownloadFailure.PagesChanged)) })
            assertFalse(db.write { it.downloads.usePages(request.id, DownloadState.Queued, next) })
            assertFailsWith<DownloadRequestStaleException> { db.write { it.downloads.usePages(request.id, DownloadState.Failed, other) } }
            assertTrue(db.write { it.downloads.usePages(request.id, DownloadState.Failed, next) })
            assertTrue(db.write { it.downloads.retry(request.id, DownloadState.Failed) })

            assertEquals(request.copy(revisionId = next), db.request(a))
        }
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun backupsCopiesAndExportsLeaveRequestsOut() = libraryTest { path ->
        val profile = SourceLinkFixture.addSources(path).first()
        val ticket = SourceLinkFixture.ticket(path, profile)
        val limits = SnapshotLimits(rows = 500, textBytes = 50_000)
        val choices = ExportChoices(privatePaths = true, searches = true)
        withLibrary(path) { db ->
            db.write { it.remote.addEdition(ticket, SourceLinkFixture.listing(listOf("/one", "/two"), seriesKey = "/series"), ImportFixture.at) }
            db.add()
            val chapters = db.read { r -> r.series().flatMap { r.editions(it.id) }.flatMap { r.chapters(it.id) }.map { it.id } }
            suspend fun export() = db.readExport(ExportScope.Library(profile), exportLimits())
            val rows = db.backupSnapshot(limits, BackupSelection(notes = true, searches = true))
            val exported = AndroidBackupApp.entries.map { requireNotNull(export().prepare(it, choices)).snapshot }
            assertTrue(exported.all { it.series.single().chapters.size == 2 })

            val requests = db.write { it.downloads.enqueue(chapters, DownloadOrigin.Person, at) }
            db.write { it.downloads.finish(requests[0].id, DownloadState.Queued, DownloadOutcome.Wait(DownloadWait.AccountChanged)) }
            db.write { it.downloads.pause(requests[1].id, DownloadState.Queued) }

            assertEquals(rows, db.backupSnapshot(limits, BackupSelection(notes = true, searches = true)))
            assertTrue(rows.none { row -> row.values.any { value -> requests.any { it.id.value == value } } })
            assertEquals(exported, AndroidBackupApp.entries.map { requireNotNull(export().prepare(it, choices)).snapshot })
        }
    }
}
