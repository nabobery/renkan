package app.renkan.backup

import app.renkan.catalog.ProtoWriter
import app.renkan.catalog.proto
import app.renkan.library.storage.ImportAttemptId
import app.renkan.library.storage.ImportCollectionId
import app.renkan.library.storage.integrityProblems
import app.renkan.library.storage.libraryRows
import app.renkan.library.storage.libraryTest
import app.renkan.library.storage.rawExecute
import app.renkan.library.storage.seed
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

private fun ProtoWriter.search(source: Long, name: String) = message(600) { text(1, name); text(2, "query"); varint(4, source) }

internal suspend fun RestoreFixture.opened(fields: Fields): RestoreWindow = window(proto(fields)).also { w ->
    w.choose()
    if (w.frame.first { it.merge != null || it.state is BackupState.AppNeeded || it.state is BackupState.Idle }.state is BackupState.AppNeeded) w.readAs(AndroidBackupApp.Komikku)
    w.asked()
}

internal suspend fun RestoreWindow.comparedWith(number: Int = 1): MergeFrame {
    answerCollection(number)
    merge.compare()
    return compared()
}

/** Reviews what is shown, and returns the actions of the frame that offers to confirm it. */
internal suspend fun RestoreWindow.reviewedMerge(): MergeActions {
    merge.review()
    return actions(frame.first { it.merge?.step == MergeStep.Confirm }).merge
}

/**
 * What the window settles on once the merge leaves it. The writer shows [RestoreStatus.Finishing] before it clears the
 * merge, so only a status read after the merge cleared is the merge's own.
 */
internal suspend fun RestoreWindow.mergeResult(): RestoreStatus {
    frame.first { it.merge == null }
    return status.first { it !is RestoreStatus.Finishing && it !is RestoreStatus.Loading }
}

class MergeWriteTest {
    private val first: Fields = {
        category("Open", 2)
        source(7, "Site")
        series(7, "S") { text(3, "Shown"); chapter("c") { float(9, 1f) } }
        series(7, "K") { text(3, "Kept"); chapter("k") { float(9, 1f) } }
    }

    /** Adds the title N, and that S was read further. */
    private val later: Fields = {
        category("Open", 2)
        source(7, "Site")
        series(7, "S") { text(3, "Shown"); chapter("c") { float(9, 1f); varint(4, 1) } }
        series(7, "K") { text(3, "Kept"); chapter("k") { float(9, 1f) } }
        series(7, "N") { text(3, "New"); chapter("n") { float(9, 1f) } }
    }

    private val fileBytes = PreviewLimits.within(1L shl 30).reservedBytes
    private val comparedBytes = fileBytes + (6L shl 20)
    private val reviewedBytes = comparedBytes + (7L shl 20)

    /** With [isCounted], the library runs on a [CountingDispatcher] of its own. */
    private fun merging(
        probe: MergeProbe = MergeProbe(),
        available: Long = 1L shl 30,
        before: Fields = first,
        isCounted: Boolean = false,
        block: suspend RestoreFixture.(String) -> Unit,
    ) = libraryTest { path ->
        seed(path, fields = before)
        val fixture = RestoreFixture(path, available = available, merge = probe.policy, libraryDispatcher = if (isCounted) CountingDispatcher() else null)
        fixture.driver.seesMerges = true
        endingAfter(
            {
                withTimeout(20_000) {
                    fixture.ready()
                    fixture.block(path)
                }
            },
            { fixture.end() },
        )
        assertEquals(emptyList(), integrityProblems(path))
    }

    private suspend fun RestoreFixture.titles() = library.state.first { it.loaded && it.categoriesCurrent }.editions.map { it.seriesTitle }.toSet()

    /** Checks again, and holds the library's one connection until the window shows that it finishes. */
    private suspend fun RestoreFixture.checksAgain(w: RestoreWindow) {
        val looking = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val after = driver.beforeBegin
        driver.beforeBegin = {
            driver.beforeBegin = after
            looking.complete(Unit)
            check(release.await(10, SECONDS))
            after()
        }
        try {
            w.checkAgain()
            looking.await()
            assertSame(RestoreStatus.Finishing, w.status.value)
        } finally {
            release.countDown()
        }
    }

    private suspend fun RestoreFixture.receipts() = library.openDatabase().read { it.imports.receipts().size }

    @Test
    fun whatWasReviewedIsStoredOnceWithItsReceipt() {
        val probe = MergeProbe()
        merging(probe) {
            val seeded = assertIs<RestoreStatus.Imported>(controller.status.value)
            assertSame(seeded, controller.outcome.value.last)
            assertFalse(seeded.isMerge)
            val w = opened(later)
            assertTrue(w.comparedWith().canReview)
            val confirm = w.reviewedMerge()
            assertFalse(w.frame.value.merge!!.canReview)
            assertEquals(reviewedBytes, controller.reservedBytes)
            assertEquals(0, driver.writes)
            var inUse = -1L
            driver.beforeListing = { inUse = controller.reservedBytes }
            confirm.confirm()
            confirm.confirm()
            val stored = assertIs<RestoreStatus.Imported>(w.mergeResult())
            assertTrue(stored.isMerge)
            assertFalse(stored.discrepancy)
            assertSame(stored, w.outcome.value.last)
            assertEquals(0L, inUse)
            assertEquals(setOf("Shown", "Kept", "New"), titles())
            assertEquals(1 to 2, driver.writes to receipts())
            assertEquals(listOf(MergePhase.Compare, MergePhase.Plan, MergePhase.Prepare, MergePhase.Commit), probe.phases)
            assertTrue(probe.effects.single() > 0)
            assertEquals(BackupState.Idle(), w.frame.value.state)
            assertTrue(library.state.value.canStartAction)
        }
    }

    @Test
    fun aSeparateImportStartsACollection() = merging {
        val w = opened(later)
        w.merge.answer(MergeAnswers(MergeTarget.Separate))
        w.merge.compare()
        w.compared()
        w.reviewedMerge().confirm()
        assertTrue(assertIs<RestoreStatus.Imported>(w.mergeResult()).isMerge)
        assertEquals(2, library.openDatabase().read { it.imports.collections(10).size })
        assertEquals(1, driver.writes)
        val again = opened(later)
        assertEquals(listOf(1, 2), again.frame.value.merge!!.collections!!.rows.map { it.number })
    }

    @Test
    fun aReviewThatChangesNothingOnlyLooksAgain() = merging { path ->
        val before = libraryRows(path)
        val status = controller.status.value
        val w = opened(first)
        assertEquals(MergeResult.Unchanged, w.comparedWith().preview!!.result)
        w.merge.review()
        assertNotNull(w.merging { it.step == MergeStep.Checked }.preview)
        w.merge.confirm()
        // The review shows that it checked before it gives back what it reserved to prepare, and nothing signals that.
        until { controller.reservedBytes <= comparedBytes }
        assertEquals(comparedBytes, controller.reservedBytes)
        w.merge.review()
        w.merging { it.step == MergeStep.Checked }
        // An edit is made on the frame on show, and one replaced meanwhile by the preview of the previous edit is ignored.
        for (group in listOf(T, K, R, H)) {
            w.merge.change(MergeEdit.Group(group, false))
            assertEquals(MergeStep.Choosing, w.frame.value.merge!!.step)
            w.compared()
        }
        assertEquals(MergeStep.Choosing, w.frame.value.merge!!.step)
        assertEquals(MergeResult.NothingSelected, w.compared().preview!!.result)
        w.merge.review()
        w.merging { it.step == MergeStep.Checked }
        assertSame(status, controller.status.value)
        assertEquals(before, libraryRows(path))
        assertEquals(0, driver.writes)
    }

    @Test
    fun aReviewThatChangesNothingComparesAgainWhenTheLibraryIsDifferent() {
        val probe = MergeProbe()
        merging(probe) { path ->
            val w = opened(first)
            w.comparedWith()
            w.merge.change(MergeEdit.Consent(MergeConsent.FileExistingTitles, true))
            val agreed = w.compared().choices
            rawExecute(path, "UPDATE series SET title = 'Other' WHERE title = 'Shown'")
            w.merge.review()
            val again = w.merging { it.isSettled() && it.choices.revision > agreed.revision }
            assertEquals(MergeStep.Choosing, again.step)
            assertFalse(again.choices.filesExistingTitles)
            assertEquals(2, probe.phases.count { it == MergePhase.Compare })
            assertEquals(comparedBytes, controller.reservedBytes)
        }
    }

    @Test
    fun onlyTheReviewedFrameCanConfirm() {
        val probe = MergeProbe()
        merging(probe, before = { for (at in 0..TitlePage.ROWS) series(7, "t$at") { text(3, "T$at") } }) {
            val w = opened { for (at in 0..TitlePage.ROWS + 1) series(7, "t$at") { text(3, "T$at") } }
            w.comparedWith()
            w.merge.confirm()
            assertEquals(MergeStep.Choosing, w.frame.value.merge!!.step)
            val off = MergeEdit.Group(R, false)
            val on = MergeEdit.Group(R, true)
            val first = w.reviewedMerge()
            // The same choices again, from A to B to A.
            w.merge.change(off)
            w.compared()
            w.merge.change(on)
            w.compared()
            first.confirm()
            assertEquals(MergeStep.Choosing, w.frame.value.merge!!.step)
            assertEquals(comparedBytes, controller.reservedBytes)
            val second = w.reviewedMerge()
            first.confirm()
            w.merge.withdraw()
            second.confirm()
            assertEquals(MergeStep.Choosing, w.frame.value.merge!!.step)
            // Looking at other pages keeps the review, and only the frame that shows can confirm it.
            val third = w.reviewedMerge()
            val visit = w.visit()
            w.merge.showTitles(1)
            w.merging { it.preview?.page?.index == 1 && it.step == MergeStep.Confirm }
            third.confirm()
            visit.leave()
            visit.actions(w.frame.value).merge.confirm()
            assertEquals(MergeStep.Confirm, w.frame.value.merge!!.step)
            assertEquals(0, driver.writes)
            assertEquals(3, probe.phases.count { it == MergePhase.Prepare })
            w.merge.confirm()
            assertIs<RestoreStatus.Imported>(w.mergeResult())
            assertEquals(1, driver.writes)
        }
    }

    @Test
    fun anotherListingEndsTheReview() = merging {
        val w = opened(later)
        w.comparedWith()
        val old = w.reviewedMerge()
        val version = library.state.value.listingVersion
        library.setFavorite(library.state.value.editions.first().id, true)
        library.state.first { it.listingVersion > version }
        old.confirm()
        val again = w.frame.first { shown -> (shown.listingVersion ?: 0) > version && shown.merge?.isSettled() == true }.merge!!
        assertEquals(MergeStep.Choosing, again.step)
        old.confirm()
        assertEquals(comparedBytes, controller.reservedBytes)
        w.reviewedMerge().confirm()
        assertIs<RestoreStatus.Imported>(w.mergeResult())
        assertEquals(1, driver.writes)
    }

    @Test
    fun aChangeThatIsNotShownYetTurnsTheImportDown() = merging(isCounted = true) {
        val w = opened(later)
        w.comparedWith()
        w.merge.change(MergeEdit.Consent(MergeConsent.FileExistingTitles, true))
        w.compared()
        val confirm = w.reviewedMerge()
        val chapter = library.state.value.editions.single { it.seriesTitle == "Kept" }.chapters.single().id
        val before = library.state.value.listingVersion
        val tasks = checkNotNull(libraryDispatcher)
        until { tasks.isIdle }
        // The mark is accepted and held before it takes the listing or SQLite, so the look for the receipt goes on.
        tasks.hold()
        try {
            library.setBookmark(chapter, true)
            confirm.confirm()
            val refused = w.merging { it.problem == MergeProblem.LibraryBusy }
            assertEquals(MergeStep.Choosing, refused.step)
            assertEquals(before, library.state.value.listingVersion)
            assertEquals(0, driver.writes)
        } finally {
            tasks.release()
        }
        val version = library.state.first { state -> state.listingVersion > before && state.editions.any { edition -> edition.chapters.any { it.id == chapter && it.bookmarked } } }
            .listingVersion
        w.frame.first { it.listingVersion == version && it.merge?.isSettled() == true && it.merge.step == MergeStep.Choosing && !it.merge.choices.filesExistingTitles }
        assertEquals(0, driver.writes)
        assertTrue(library.openDatabase().read { it.isBookmarked(chapter) })
        w.reviewedMerge().confirm()
        assertIs<RestoreStatus.Imported>(w.mergeResult())
    }

    @Test
    fun aRefusedReviewKeepsTheComparisonAndReleasesItsPart() {
        val probe = MergeProbe()
        val room = (1L shl 30) - comparedBytes
        merging(probe) {
            val w = opened(later)
            w.comparedWith()
            w.merge.change(MergeEdit.Consent(MergeConsent.FileExistingTitles, true))
            var before = w.compared()
            for (bytes in listOf(null, 0L, -1L, probe.policy.leastBytes!! - 1, room + 1, Long.MAX_VALUE)) {
                probe.prepare = { bytes }
                w.merge.review()
                val refused = w.merging { it.problem == MergeProblem.NoRoomToImport }
                assertEquals(MergeStep.Choosing, refused.step, "$bytes")
                assertEquals(before.choices, refused.choices)
                assertTrue(refused.isSettled() && refused.canReview)
                assertEquals(comparedBytes, controller.reservedBytes)
                w.merge.withdraw()
                w.merge.change(MergeEdit.Group(Q, true))
                w.merge.change(MergeEdit.Group(Q, false))
                assertNull(w.compared().problem)
                w.merge.change(MergeEdit.Consent(MergeConsent.FileExistingTitles, true))
                before = w.compared()
            }
        }
    }

    @Test
    fun theLastLookForRoomCanStillTurnTheImportDown() {
        val probe = MergeProbe()
        merging(probe) {
            val w = opened(later)
            w.comparedWith()
            for (bytes in listOf(null, probe.policy.leastBytes!! - 1, (7L shl 20) + 1)) {
                probe.commit = { bytes }
                w.reviewedMerge().confirm()
                val refused = w.merging { it.problem == MergeProblem.NoRoomToImport }
                assertEquals(MergeStep.Choosing, refused.step)
                assertTrue(refused.isSettled())
                assertEquals(comparedBytes, controller.reservedBytes)
                assertTrue(library.state.value.canStartAction)
                assertEquals(0, driver.writes)
            }
            probe.commit = { 7L shl 20 }
            w.reviewedMerge().confirm()
            assertIs<RestoreStatus.Imported>(w.mergeResult())
            assertEquals(2, probe.phases.count { it == MergePhase.Plan } + 1)
            assertEquals(1, probe.phases.count { it == MergePhase.Compare })
        }
    }

    @Test
    fun theFilesOwnPolicyIsAskedOnceMoreAndEndsTheSession() = merging {
        val status = controller.status.value
        val w = opened(later)
        w.comparedWith()
        val confirm = w.reviewedMerge()
        probe = { null }
        confirm.confirm()
        assertEquals(BackupState.Idle(PreviewProblem.NotEnoughMemory), w.frame.first { it.state is BackupState.Idle }.state)
        w.current().end()
        assertSame(status, controller.status.value)
        assertEquals(0 to 0L, driver.writes to controller.reservedBytes)
    }

    @Test
    fun aRefusalForAnEarlierListingDoesNotEndTheSession() = merging {
        val w = opened(later)
        w.comparedWith()
        val confirm = w.reviewedMerge()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        probe = {
            entered.complete(Unit)
            release.await()
            null
        }
        confirm.confirm()
        entered.await()
        probe = { RestoreSpace(64L shl 20, scratch) }
        w.merge.withdraw()
        release.complete(Unit)
        w.merge.change(MergeEdit.Group(Q, true))
        assertTrue(Q in w.compared().choices.groups)
        assertEquals(0, driver.writes)
    }

    @Test
    fun aReviewCanBeLeftAtEveryStep() {
        val probe = MergeProbe()
        merging(probe) {
            val w = opened(later)
            w.comparedWith()
            val held = CompletableDeferred<Unit>()
            suspend fun hold(): Long? {
                held.await()
                return 7L shl 20
            }
            probe.prepare = { hold() }
            w.merge.review()
            assertEquals(MergeStep.Checking, w.frame.value.merge!!.step)
            w.merge.withdraw()
            probe.prepare = { 7L shl 20 }
            w.reviewedMerge()
            w.merge.withdraw()
            val entered = CompletableDeferred<Unit>()
            probe.commit = { entered.complete(Unit); hold() }
            w.reviewedMerge().confirm()
            entered.await()
            w.merge.withdraw()
            assertEquals(MergeStep.Choosing, w.frame.value.merge!!.step)
            w.merge.change(MergeEdit.Group(Q, true))
            w.compared()
            assertEquals(comparedBytes, controller.reservedBytes)
            library.createCategory("After")
            val version = library.state.first { state -> state.categories.any { it.name == "After" } }.listingVersion
            w.frame.first { it.listingVersion == version && it.merge?.isSettled() == true }
            probe.commit = { hold() }
            w.reviewedMerge().confirm()
            w.close()
            w.current().end()
            assertEquals(0 to 0L, driver.writes to controller.reservedBytes)
            assertTrue(library.state.value.canStartAction)
        }
    }

    @Test
    fun aDifferentLibraryTurnsTheWholeImportDownAndTheEarlierReceiptStays() = merging { path ->
        val seeded = controller.status.value
        val w = opened(later)
        w.comparedWith()
        val confirm = w.reviewedMerge()
        rawExecute(path, "UPDATE series SET title = 'Other' WHERE title = 'Shown'")
        val before = libraryRows(path)
        confirm.confirm()
        assertEquals(MergeRefusal.Stale, assertIs<RestoreStatus.NotMerged>(w.mergeResult()).reason)
        assertSame<RestoreStatus?>(seeded, w.outcome.value.last)
        assertEquals(before, libraryRows(path))
        assertEquals(1, driver.writes)
        // Another file can be compared and stored afterwards.
        val next = opened(later)
        next.comparedWith()
        next.reviewedMerge().confirm()
        assertIs<RestoreStatus.Imported>(next.mergeResult())
    }

    @Test
    fun aLibraryThatGrewTooLargeTurnsTheImportDown() = merging { path ->
        val w = opened(later)
        w.comparedWith()
        val confirm = w.reviewedMerge()
        rawExecute(path, "UPDATE series SET title = '${"x".repeat(2 shl 20)}' WHERE title = 'Shown'")
        confirm.confirm()
        assertEquals(MergeRefusal.TooLarge, assertIs<RestoreStatus.NotMerged>(w.mergeResult()).reason)
        assertEquals(1 to 1, driver.writes to receipts())
    }

    @Test
    fun aCommitThatFailsIsToldApartFromALostAnswer() {
        for (isCommitted in listOf(false, true)) merging {
            val seeded = controller.outcome.value.last
            val w = opened(later)
            w.comparedWith()
            var fired = 0
            val fail = { fired++; throw IOException() }
            if (isCommitted) driver.afterCommit = fail else driver.beforeCommit = fail
            w.reviewedMerge().confirm()
            val result = w.mergeResult()
            assertEquals(1 to 1, fired to driver.writes)
            if (isCommitted) {
                assertSame(assertIs<RestoreStatus.Imported>(result), w.outcome.value.last)
                assertEquals(setOf("Shown", "Kept", "New"), titles())
            } else {
                assertSame(RestoreStatus.NotApplied, result)
                assertSame(seeded, w.outcome.value.last)
                assertEquals(setOf("Shown", "Kept"), titles())
            }
        }
    }

    @Test
    fun anUnreadableResultIsReadAgainByItsIdAndNeverWrittenAgain() = merging { path ->
        val seeded = controller.outcome.value.last
        val w = opened(later)
        w.comparedWith()
        val confirm = w.reviewedMerge()
        driver.afterCommit = {
            driver.refuseReceipt = true
            throw IOException()
        }
        confirm.confirm()
        assertSame(RestoreStatus.Unknown, w.mergeResult())
        assertSame(seeded, w.outcome.value.last)
        assertEquals(0L, controller.reservedBytes)
        val other = window(proto(later))
        other.choose()
        assertEquals(BackupState.Idle(), other.frame.value.state)
        checksAgain(w)
        assertSame(RestoreStatus.Unknown, w.mergeResult())
        driver.refuseReceipt = false
        w.checkAgain()
        val stored = assertIs<RestoreStatus.Imported>(w.status.first { it is RestoreStatus.Imported })
        assertTrue(stored.isMerge)
        assertSame(stored, w.outcome.value.last)
        assertEquals(1 to 2, driver.writes to receipts())
    }

    @Test
    fun whyTheLibraryTurnedItDownIsKeptUntilItsResultIsRead() = merging { path ->
        val w = opened(later)
        w.comparedWith()
        val confirm = w.reviewedMerge()
        rawExecute(path, "UPDATE series SET title = 'Other' WHERE title = 'Shown'")
        var looks = 0
        // The writer looks first, then the session. Only the session's look fails.
        driver.beforeReceipt = { if (driver.writes == 1 && ++looks == 2) throw IOException() }
        confirm.confirm()
        assertSame(RestoreStatus.Unknown, w.mergeResult())
        driver.beforeReceipt = {}
        w.checkAgain()
        assertEquals(MergeRefusal.Stale, assertIs<RestoreStatus.NotMerged>(w.status.first { it is RestoreStatus.NotMerged }).reason)
    }

    @Test
    fun anUnknownResultIsReadAgainOnlyByItsOwnIdEvenWhenAnotherReceiptIsLatest() = merging {
        val first = opened(later)
        first.comparedWith()
        first.reviewedMerge().confirm()
        val latest = assertIs<RestoreStatus.Imported>(first.mergeResult())
        val w = opened { later(); series(7, "M") { text(3, "More"); chapter("m") { float(9, 1f) } } }
        w.comparedWith()
        val confirm = w.reviewedMerge()
        driver.beforeCommit = { throw IOException() }
        // The writer looks first, then the session. Every look of the session fails until it is let through.
        var looks = 0
        driver.beforeReceipt = { if (driver.writes == 2 && ++looks >= 2) throw IOException() }
        confirm.confirm()
        assertSame(RestoreStatus.Unknown, w.mergeResult())
        checksAgain(w)
        assertSame(RestoreStatus.Unknown, w.mergeResult())
        driver.beforeReceipt = {}
        checksAgain(w)
        assertSame(RestoreStatus.NotApplied, w.mergeResult())
        assertSame(latest, w.outcome.value.last)
        assertEquals(2 to 2, driver.writes to receipts())
    }

    @Test
    fun closingDuringTheWriteReadsALostResultBeforeTheLibraryCloses() = merging(isCounted = true) {
        val w = opened(later)
        w.comparedWith()
        val confirm = w.reviewedMerge()
        val committing = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        driver.beforeCommit = {
            committing.complete(Unit)
            check(release.await(10, SECONDS))
        }
        val lost = java.util.concurrent.atomic.AtomicBoolean()
        driver.afterCommit = {
            lost.set(true)
            throw IOException()
        }
        // Whether the import still held the library when it looked for the receipt of its attempt again.
        val looked = CompletableDeferred<Boolean>()
        driver.beforeReceipt = { if (lost.get()) looked.complete(library.state.value.savingImport) }
        // Whether that look had happened, and the import held the library, when the connection closed.
        val closed = CompletableDeferred<Pair<Boolean, Boolean>>()
        driver.beforeClose = { closed.complete(looked.isCompleted to library.state.value.savingImport) }
        val tasks = checkNotNull(libraryDispatcher)
        // What closing does next: whether the connection was closed and the import held the library then.
        val resumed = CompletableDeferred<Pair<Boolean, Boolean>>()
        try {
            confirm.confirm()
            committing.await()
            val closing = library.closeInBackground()
            until { library.claimsClosed() && tasks.isIdle }
            assertFalse(closing.isCompleted)
            tasks.onDispatch = { resumed.complete(closed.isCompleted to library.state.value.savingImport) }
            release.countDown()
            closing.join()
        } finally {
            release.countDown()
        }
        val result = w.status.first { it !is RestoreStatus.Finishing && it !is RestoreStatus.Loading }
        assertTrue(looked.isCompleted && looked.await())
        assertTrue(resumed.isCompleted)
        assertEquals(false to false, resumed.await())
        assertEquals(true to false, closed.await())
        assertIs<RestoreStatus.Imported>(result)
        assertEquals(1, driver.writes)
    }

    @Test
    fun aRollbackThatFailsLeavesTheResultUnknown() = merging {
        val w = opened(later)
        w.comparedWith()
        driver.refuseRollback = true
        driver.beforeCommit = { throw IOException() }
        w.reviewedMerge().confirm()
        assertSame(RestoreStatus.Unknown, w.mergeResult())
        checksAgain(w)
        assertSame(RestoreStatus.Unknown, w.mergeResult())
        assertEquals(1, driver.writes)
    }

    @Test
    fun leavingOnceTheWriteStartedDoesNotStopIt() {
        for (leave in listOf<RestoreFixture.(RestoreWindow) -> Unit>(
            { it.close() }, { it.dispose() }, { it.detachView(replaced = true) }, { window(proto(later)).choose() }, { w -> w.visit().back(w.frame.value) },
        )) merging {
            val w = opened(later)
            val other = window(proto(later))
            w.comparedWith()
            val entered = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            driver.beforeCommit = {
                entered.complete(Unit)
                check(release.await(10, SECONDS))
            }
            try {
                w.reviewedMerge().confirm()
                entered.await()
                assertSame(RestoreStatus.Finishing, other.status.value)
                leave(w)
            } finally {
                release.countDown()
                driver.beforeCommit = {}
            }
            val stored = other.status.first { it is RestoreStatus.Imported }
            assertSame<RestoreStatus?>(stored, other.outcome.value.last)
            assertEquals(1, driver.writes)
            assertEquals(setOf("Shown", "Kept", "New"), titles())
        }
    }

    @Test
    fun theResultAndTheLastReceiptAreShownTogether() = merging {
        val seeded = assertIs<RestoreStatus.Imported>(controller.status.value)
        val w = opened(later)
        val seen = java.util.concurrent.CopyOnWriteArrayList<RestoreOutcome>()
        // Unconfined, so that it sees each outcome as it is published.
        val watching = scope.launch(Dispatchers.Unconfined) { w.outcome.collect { seen.add(it) } }
        val stored = try {
            w.comparedWith()
            w.reviewedMerge().confirm()
            assertIs<RestoreStatus.Imported>(w.mergeResult()).also { stored -> w.outcome.first { it.status === stored } }
        } finally {
            watching.cancel()
        }
        assertNotSame(seeded, stored)
        assertEquals(RestoreOutcome(seeded, seeded), seen.first())
        assertTrue(seen.any { it.status == RestoreStatus.Finishing && it.last === seeded })
        for (outcome in seen) {
            if (outcome.status is RestoreStatus.Imported) assertSame(outcome.status, outcome.last, "$outcome")
            if (outcome.last === stored) assertSame<RestoreStatus>(stored, outcome.status, "$outcome")
        }
        assertEquals(RestoreOutcome(stored, stored), seen.last())
    }

    @Test
    fun aRelistThatFailsAfterTheCommitStillShowsTheReceipt() = merging {
        val w = opened(later)
        w.comparedWith()
        driver.afterCommit = { driver.beforeListing = { driver.beforeListing = {}; throw IOException() } }
        w.reviewedMerge().confirm()
        val stored = assertIs<RestoreStatus.Imported>(w.mergeResult())
        assertSame(stored, w.outcome.value.last)
        assertFalse(library.state.value.categoriesCurrent)
        assertTrue(library.state.value.editions.none { it.importedFrom != null })
        library.retryListing()
        assertEquals(setOf("Shown", "Kept", "New"), titles())
    }

    @Test
    fun changesAskedForDuringTheWriteRunOnTheNewRows() = merging {
        val w = opened(later)
        w.comparedWith()
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        driver.beforeCommit = {
            driver.beforeCommit = {}
            entered.complete(Unit)
            check(release.await(10, SECONDS))
        }
        val shown = library.state.value.editions.single { it.seriesTitle == "Shown" }
        val open = library.state.value.categories.single()
        try {
            w.reviewedMerge().confirm()
            entered.await()
            library.setBookmark(shown.chapters.single().id, true)
            library.hideCategory(open.id)
            library.addFile()
            assertNull(library.state.value.activity)
        } finally {
            release.countDown()
            driver.beforeCommit = {}
        }
        assertIs<RestoreStatus.Imported>(w.mergeResult())
        val after = library.state.first { state -> state.categoriesCurrent && state.categories.single().hidden }
        assertEquals(3, after.editions.size)
        assertTrue(after.editions.single { it.id == shown.id }.chapters.single().bookmarked)
    }

    @Test
    fun aFileThatMayBeIncompleteIsOnlyCompared() = merging {
        largestFile = Long.MAX_VALUE
        val w = window(proto(later), declared = null)
        w.choose()
        if (w.frame.first { it.merge != null || it.state is BackupState.AppNeeded }.state is BackupState.AppNeeded) w.readAs(AndroidBackupApp.Komikku)
        w.asked()
        val frame = w.comparedWith()
        assertFalse(frame.isComplete || frame.canReview)
        w.merge.review()
        assertSame(frame, w.frame.value.merge)
    }

    @Test
    fun anUnansweredMemberNeedIsNotOfferedForReview() = merging {
        val w = opened { later(); search(7, "Only") }
        w.merge.answer(MergeAnswers(MergeTarget.Separate))
        w.merge.compare()
        w.compared()
        for (group in listOf(T, K)) w.merge.change(MergeEdit.Group(group, false))
        w.merge.change(MergeEdit.Group(Q, true))
        val frame = w.compared()
        assertEquals(MergeResult.NeedsTitleOrCategory, frame.preview!!.result)
        assertFalse(frame.canReview)
        w.merge.review()
        assertSame(frame, w.frame.value.merge)
    }

    @Test
    fun anAttemptThatWasStoredBeforeIsNeverStoredAgain() {
        val probe = MergeProbe()
        merging(probe) { path ->
            ids = { ImportAttemptId("same") to ImportCollectionId("unused") }
            val searched: Fields = { first(); search(7, "Found") }
            suspend fun reviewed(fields: Fields): RestoreWindow = opened(fields).also { w ->
                w.comparedWith()
                w.merge.change(MergeEdit.Group(Q, true))
                w.compared()
            }
            val once = reviewed(searched)
            once.reviewedMerge().confirm()
            val stored = assertIs<RestoreStatus.Imported>(once.mergeResult())
            rawExecute(path, "DELETE FROM imported_saved_search")
            probe.commit = { error("What is stored already needs no room.") }
            val again = reviewed(searched)
            again.reviewedMerge().confirm()
            again.status.first { it is RestoreStatus.Imported && it !== stored }
            assertEquals(1 to 2, driver.writes to receipts())
            val other = reviewed { searched(); series(7, "N") }
            other.reviewedMerge().confirm()
            val last = other.outcome.value.last
            assertSame(RestoreStatus.Conflict, other.status.first { it == RestoreStatus.Conflict })
            assertSame(last, other.outcome.value.last)
            assertEquals(1, driver.writes)
            // After a conflict nothing more is merged until the library is opened again.
            ids = { ImportAttemptId.random() to ImportCollectionId.random() }
            probe.commit = { 7L shl 20 }
            val after = reviewed { searched(); series(7, "M") }
            after.reviewedMerge().confirm()
            assertEquals(MergeStep.Choosing, after.merging { it.problem == MergeProblem.Unavailable }.step)
            assertEquals(1, driver.writes)
        }
    }

    @Test
    fun aStoredAttemptIsNotTakenAsWrittenWhileAnActionRuns() = merging { path ->
        ids = { ImportAttemptId("same") to ImportCollectionId("unused") }
        val searched: Fields = { first(); search(7, "Found") }
        suspend fun reviewed(): RestoreWindow = opened(searched).also { w ->
            w.comparedWith()
            w.merge.change(MergeEdit.Group(Q, true))
            w.compared()
        }
        val once = reviewed()
        once.reviewedMerge().confirm()
        val stored = assertIs<RestoreStatus.Imported>(once.mergeResult())
        rawExecute(path, "DELETE FROM imported_saved_search")
        val again = reviewed()
        val confirm = again.reviewedMerge()
        val picking = CompletableDeferred<Unit>()
        val picked = CompletableDeferred<Unit>()
        pickArchive = {
            picking.complete(Unit)
            picked.await()
            null
        }
        // An action starts while the receipt is looked for. The review sees nothing of it.
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        driver.beforeReceipt = {
            driver.beforeReceipt = {}
            entered.complete(Unit)
            check(release.await(10, SECONDS))
        }
        val (next, status) = try {
            confirm.confirm()
            entered.await()
            library.addFile()
            picking.await()
            release.countDown()
            combine(again.frame, controller.status, ::Pair).first { (shown, status) ->
                status !== stored || shown.merge?.problem != null
            }
        } finally {
            release.countDown()
            picked.complete(Unit)
            driver.beforeReceipt = {}
        }
        assertSame(stored, status)
        assertEquals(MergeProblem.LibraryBusy, assertNotNull(next.merge).problem)
        assertEquals(1, driver.writes)
    }

    /**
     * What still holds the decoded file or its comparison: the merge and the confirmation of [session], kept from before
     * the confirmation, and of the controller's session, and its pending import when that is more than the attempt and
     * its totals. Read under the controller's lock.
     */
    private fun RestoreFixture.holdersOfTheFile(session: Any): List<String> = synchronized(checkNotNull(controller.privateField("lock"))) {
        val current = controller.privateField("session")
        val pending = controller.privateField("pending")
        listOfNotNull(
            "merge of the session".takeIf { session.privateField("merge") != null },
            "confirmation of the session".takeIf { session.privateField("reviewed") != null },
            "merge of the current session".takeIf { current?.privateField("merge") != null },
            "confirmation of the current session".takeIf { current?.privateField("reviewed") != null },
            "pending import".takeIf { pending != null && pending !is ReviewedImport },
        )
    }

    @Test
    fun aPendingImportIsOnlyItsAttemptAndTotals() {
        assertEquals(setOf("attempt", "counts"), ReviewedImport::class.java.declaredFields.filterNot { java.lang.reflect.Modifier.isStatic(it.modifiers) }.map { it.name }.toSet())
    }

    @Test
    fun nothingOfTheFileIsKeptWhileTheLibraryIsShownAgain() = merging {
        val w = opened(later)
        w.comparedWith()
        val confirm = w.reviewedMerge()
        val session = assertNotNull(controller.privateField("session"))
        assertEquals(listOf("merge of the session", "merge of the current session"), holdersOfTheFile(session))
        val holders = CompletableDeferred<List<String>>()
        driver.afterCommit = {
            driver.beforeListing = {
                driver.beforeListing = {}
                holders.complete(holdersOfTheFile(session))
            }
        }
        confirm.confirm()
        assertIs<RestoreStatus.Imported>(w.mergeResult())
        assertTrue(holders.isCompleted)
        assertEquals(emptyList(), holders.await())
        assertNull(w.frame.value.merge)
    }

    @Test
    fun anUnknownResultKeepsNothingOfTheFile() = merging {
        val w = opened(later)
        w.comparedWith()
        val confirm = w.reviewedMerge()
        val session = assertNotNull(controller.privateField("session"))
        driver.afterCommit = {
            driver.refuseReceipt = true
            throw IOException()
        }
        confirm.confirm()
        assertSame(RestoreStatus.Unknown, w.mergeResult())
        w.current().end()
        assertEquals(emptyList(), holdersOfTheFile(session))
        assertNull(controller.privateField("session"))
        assertIs<ReviewedImport>(controller.privateField("pending"))
        assertNull(w.frame.value.merge)
        driver.refuseReceipt = false
    }
}
