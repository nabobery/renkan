package app.renkan.backup

import app.renkan.catalog.proto
import app.renkan.library.storage.MergeLimits
import app.renkan.library.storage.libraryTest
import app.renkan.library.storage.seed
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout

private const val MIB = 1024L * 1024

/** The budget the app has for a library on [heapClassMiB] of heap: 112 of its 192 parts, as measured. */
private fun budgetOf(heapClassMiB: Long): Long = heapClassMiB * MIB * 112 / 192

/** The part of a budget that a comparison may reserve, which is a quarter of it, between 16 and 64 MiB. */
private fun mergeShareOf(budget: Long): Long = minOf(budget, (budget / 4).coerceIn(16 * MIB, 64 * MIB))

/** The part that the preview and a fresh restore may reserve: the rest, up to the usual preview heap. */
private fun previewShareOf(budget: Long): Long =
    minOf(budget - mergeShareOf(budget), PreviewLimits.within(Long.MAX_VALUE).reservedBytes)

/** What the preview holds of its share, which is what reading its limits at that size costs. */
private fun previewLeaseOf(budget: Long): Long = PreviewLimits.within(previewShareOf(budget)).reservedBytes

/** Answers each ask of a comparison with one of its two sets, or with what a test scripts instead. */
internal class ShareProbe(val limits: MergeLimits) : MergeCapacity {
    val least: Long = limits.maxKeptBytes + limits.maxTitleBytes
    val phases: MutableList<MergePhase> = java.util.Collections.synchronizedList(ArrayList<MergePhase>())
    @Volatile var answer: suspend (MergeUsage) -> Long? = { least }

    override suspend fun admit(target: RestoreTarget, usage: MergeUsage): Long? {
        check(usage.limits === limits)
        phases.add(usage.phase)
        return answer(usage)
    }
}

class RestoreSharesTest {

    /** A library with content, which a merge has something to compare with. */
    private val content: Fields = {
        category("Open", 2)
        source(7, "Site")
        series(7, "S") { text(3, "Shown"); chapter("c") { float(9, 1f); varint(5, 1) } }
        series(7, "K") { text(3, "Kept") }
    }

    /** A small backup later in time: S renamed and read further, and N new. */
    private val later: Fields = {
        source(7, "Site")
        source(8, "Second")
        series(7, "S") { text(3, "Renamed"); varint(17, 2); chapter("c") { float(9, 1f); varint(5, 0); varint(4, 1); varint(6, 3) } }
        series(7, "K") { text(3, "Kept") }
        series(8, "N") { text(3, "New") }
    }

    /** One series and [records] - 1 repeated values, which is as many records as a preview counts. */
    private fun recordsOf(records: Int): Fields = {
        series(7, "s") {
            text(3, "S")
            repeat(records - 1) { varint(200, 1) }
        }
    }

    /** A library that a fresh restore reads into, with the whole budget to the preview. */
    private fun solo(available: Long, block: suspend RestoreFixture.() -> Unit) = libraryTest { path ->
        val fixture = RestoreFixture(path, available = available)
        withTimeout(60_000) {
            try {
                fixture.ready()
                fixture.block()
            } finally {
                fixture.end()
            }
        }
    }

    /**
     * A seeded library with content and a controller whose merge compares into it, from the shares of [budget].
     * The preview is given half of its share and a MiB of scratch, so that a refusal comes from what a test set.
     */
    private fun sharing(budget: Long, block: suspend RestoreFixture.(ShareProbe) -> Unit) = libraryTest { path ->
        seed(path, fields = content)
        val shares = BackupShares.within(budget, merging = true)
        val probe = ShareProbe(checkNotNull(shares.mergeLimits))
        val fixture = RestoreFixture(path, available = budget, merge = MergePolicy.within(shares, probe))
        withTimeout(60_000) {
            try {
                fixture.ready()
                fixture.probe = { RestoreSpace(previewShareOf(budget) / 2, MIB) }
                fixture.block(probe)
            } finally {
                fixture.end()
            }
        }
    }

    private suspend fun RestoreFixture.opened(fields: Fields): RestoreWindow {
        val w = window(proto(fields))
        w.choose()
        if (w.frame.first { it.merge != null || it.state is BackupState.AppNeeded }.state is BackupState.AppNeeded) w.readAs(AndroidBackupApp.Komikku)
        w.asked()
        return w
    }

    /** Compares into collection [number], and shows what the comparison came to. */
    private suspend fun RestoreWindow.compareInto(number: Int = 1): MergeFrame {
        answerCollection(number)
        merge.compare()
        return merging { it.problem != null || (it.stage == MergeStage.Compared && it.isSettled()) }
    }

    /** Asks to review what is shown, and shows what that came to. */
    private suspend fun RestoreWindow.reviewed(): MergeFrame {
        merge.review()
        return merging { it.problem != null || it.step == MergeStep.Confirm }
    }

    private suspend fun RestoreFixture.receipts(): Int = library.openDatabase().read { it.imports.receipts().size }

    /** Nothing was written and nothing was kept of an ask that was refused, past the leases it already had. */
    private suspend fun RestoreFixture.assertNothingWritten(preview: Long, receipts: Int, merge: Long) {
        assertEquals(0, driver.writes, "a refused ask wrote")
        assertEquals(receipts, this.receipts(), "a refused ask left a receipt")
        assertEquals(preview, controller.previewReservedBytes, "the preview did not get its share back")
        assertEquals(merge, controller.mergeReservedBytes, "the merge did not get its share back")
    }

    @Test
    fun aComparisonIsAdmittedFromItsOwnShare() {
        for (budget in listOf(budgetOf(128), budgetOf(192))) {
            sharing(budget) { probe ->
                val compared = opened(later).compareInto()
                assertEquals(null, compared.problem, "a comparison was refused at $budget bytes")
                val preview = assertNotNull(compared.preview, "a comparison showed nothing at $budget bytes")
                assertEquals(MergeResult.Changes, preview.result)
                assertEquals(listOf(MergePhase.Compare, MergePhase.Plan), probe.phases.toList())
                assertEquals(probe.least, controller.mergeReservedBytes)
            }
        }
    }

    @Test
    fun withoutAMergePolicyTheWholeBudgetIsThePreview() {
        for (available in listOf(112 * MIB, 1L shl 30)) {
            solo(available) {
                val limits = PreviewLimits.within(available)
                largestFile = limits.backup.maxCompressedBytes
                assertEquals(0, controller.mergeReservedBytes, "at $available bytes")

                // A declared size over the limit is refused before the staging request.
                val over = window(proto(recordsOf(2)), declared = limits.backup.maxCompressedBytes + 1)
                over.choose()
                val refused = over.frame.first { it.step == RestoreStep.Refused || it.state is BackupState.Shown }
                assertEquals(RestoreStep.Refused, refused.step, "a file past the staging limit was admitted")
                assertEquals(0, usage.size, "a file past the staging limit was measured")
                over.current().end()

                val exact = window(proto(recordsOf(2)), declared = limits.backup.maxCompressedBytes)
                exact.choose()
                exact.frame.first { it.step == RestoreStep.Refused }
                assertEquals(limits.backup.maxCompressedBytes, usage.single().physicalBytes, "the staging limit moved")
                exact.current().end()

                // A file at the record limit of those limits still shows, and holds all of the budget.
                val full = window(proto(recordsOf(limits.backup.maxRecords)))
                full.choose()
                val shown = full.frame.first { it.state is BackupState.Shown || it.step == RestoreStep.Refused }
                assertTrue(shown.state is BackupState.Shown, "the preview no longer reads its own record limit: ${shown.state}")
                assertEquals(limits.reservedBytes, controller.previewReservedBytes, "at $available bytes")
                assertEquals(0, controller.mergeReservedBytes, "at $available bytes")
                assertEquals(limits.reservedBytes, controller.reservedBytes, "at $available bytes")
                full.current().end()
            }
        }
    }

    @Test
    fun stagingAnUnknownSizeAdmitsTheLastByteAndRefusesTheNextBeforeDecode() {
        for (available in listOf(112 * MIB, 1L shl 30)) {
            solo(available) {
                val limit = PreviewLimits.within(available).backup.maxCompressedBytes
                largestFile = limit
                val over = window(ByteArray(limit.toInt() + 1), declared = null)
                over.choose()
                val refused = over.frame.first { it.step == RestoreStep.Refused || it.state is BackupState.Shown }
                assertEquals(RestoreStep.Refused, refused.step)
                assertEquals(BackupState.Idle(PreviewProblem.TooLarge), refused.state)
                assertEquals(RestorePhase.Stage, usage.single().phase)
                assertEquals(limit, usage.single().physicalBytes)
                over.current().end()

                // Pad a valid backup with an unknown length-delimited field up to the staging limit.
                val prefix = proto { raw(proto(recordsOf(2))); key(200, 2) }
                val width = proto { rawVarint(limit) }.size
                val length = proto { rawVarint(limit - prefix.size - width) }
                val exact = window((prefix + length).copyOf(limit.toInt()), declared = null)
                exact.choose()
                val shown = exact.frame.first { it.state is BackupState.Shown || it.step == RestoreStep.Refused }
                assertTrue(shown.state is BackupState.Shown, "the staging limit was refused: ${shown.state}")
                assertEquals(limit, usage.single { it.phase == RestorePhase.BeforeDecode }.physicalBytes)
                exact.current().end()
            }
        }
    }

    @Test
    fun theMergeShareAdmitsItsLastByteAndRefusesTheNext() {
        for (budget in listOf(budgetOf(128), budgetOf(2048))) {
            val share = mergeShareOf(budget)
            for (bytes in listOf(share - 1, share)) {
                sharing(budget) { probe ->
                    probe.answer = { bytes }
                    val compared = opened(later).compareInto()
                    assertEquals(null, compared.problem, "a set of $bytes bytes was refused at $budget bytes")
                    assertNotNull(compared.preview)
                    assertEquals(bytes, controller.mergeReservedBytes, "a set of $bytes bytes at $budget bytes")
                    assertEquals(previewLeaseOf(budget), controller.previewReservedBytes)
                    assertEquals(0, driver.writes)
                }
            }
            sharing(budget) { probe ->
                probe.answer = { share + 1 }
                val refused = opened(later).compareInto()
                assertEquals(MergeProblem.NotEnoughMemory, refused.problem, "a set past the share was admitted")
                assertNothingWritten(preview = previewLeaseOf(budget), receipts = 1, merge = 0)
            }
        }
    }

    @Test
    fun aReviewTakesWhatIsLeftOfItsShareAndNotOneByteMore() {
        for (budget in listOf(budgetOf(128), budgetOf(2048))) {
            val share = mergeShareOf(budget)
            val one = ShareProbe(checkNotNull(BackupShares.within(budget, merging = true).mergeLimits)).least
            sharing(budget) { probe ->
                probe.answer = { if (it.phase == MergePhase.Compare || it.phase == MergePhase.Plan) one else share - one }
                val w = opened(later)
                w.compareInto()
                assertEquals(one, controller.mergeReservedBytes)
                assertEquals(MergeStep.Confirm, w.reviewed().step, "a review of what is left was not offered")
                assertEquals(share, controller.mergeReservedBytes, "the two sets do not fill the share")
                assertEquals(0, driver.writes)
            }
            sharing(budget) { probe ->
                probe.answer = { if (it.phase == MergePhase.Compare || it.phase == MergePhase.Plan) one else share - one + 1 }
                val w = opened(later)
                w.compareInto()
                assertEquals(MergeProblem.NoRoomToImport, w.reviewed().problem, "a set past the share was reviewed")
                assertNothingWritten(preview = previewLeaseOf(budget), receipts = 1, merge = one)
            }
        }
    }

    @Test
    fun aReviewCannotReachThePreviewsShare() {
        val budget = budgetOf(128)
        val one = ShareProbe(checkNotNull(BackupShares.within(budget, merging = true).mergeLimits)).least
        sharing(budget) { probe ->
            probe.answer = { if (it.phase == MergePhase.Compare || it.phase == MergePhase.Plan) one else budget - one }
            val w = opened(later)
            w.compareInto()
            val preview = controller.previewReservedBytes
            assertEquals(previewLeaseOf(budget), preview)
            assertEquals(MergeProblem.NoRoomToImport, w.reviewed().problem, "a review took what the preview holds")
            assertEquals(previewLeaseOf(budget), controller.previewReservedBytes, "the refused review moved what the preview holds")
            assertEquals(one, controller.mergeReservedBytes, "the refused review kept its second set")
        }
    }

    @Test
    fun thePreviewShareRefusesOneRecordPastItsLimit() {
        for (budget in listOf(budgetOf(128), budgetOf(2048))) {
            val limit = PreviewLimits.within(previewShareOf(budget)).backup.maxRecords
            for (records in listOf(limit - 1, limit, limit + 1)) {
                sharing(budget) {
                    val w = window(proto(recordsOf(records)))
                    w.choose()
                    val shown = w.frame.first { it.step == RestoreStep.Refused || it.state is BackupState.Merging }
                    if (records <= limit) {
                        assertEquals(BackupState.Merging, shown.state, "$records records at $budget bytes were not read")
                    } else {
                        assertEquals(BackupState.Idle(PreviewProblem.TooLarge), shown.state, "$records records at $budget bytes")
                        assertNothingWritten(preview = 0, receipts = 1, merge = 0)
                    }
                    w.current().end()
                }
            }
        }
    }

    @Test
    fun aPreviewCannotTakeWhatAMergeKeeps() {
        val budget = budgetOf(128)
        val full = PreviewLimits.within(budget).reservedBytes
        assertTrue(full > previewShareOf(budget), "this budget fits the whole preview in its share")
        sharing(budget) {
            probe = { RestoreSpace(full - 1, 1) }
            val w = window(proto(recordsOf(4)))
            w.choose()
            val refused = w.frame.first { it.step == RestoreStep.Refused || it.state is BackupState.Merging }
            assertEquals(BackupState.Idle(PreviewProblem.NotEnoughMemory), refused.state, "a preview took what a merge keeps")
            assertNothingWritten(preview = 0, receipts = 1, merge = 0)
            w.current().end()
        }
    }

    @Test
    fun endingAComparisonAndAReviewReleasesTheMergeShare() {
        val budget = budgetOf(128)
        val share = mergeShareOf(budget)
        val one = ShareProbe(checkNotNull(BackupShares.within(budget, merging = true).mergeLimits)).least
        sharing(budget) {
            val w = opened(later)
            w.compareInto()
            assertEquals(one, controller.mergeReservedBytes)
            w.close()
            w.current().end()
            assertEquals(0, controller.mergeReservedBytes, "a comparison that ended kept its set")
        }
        sharing(budget) { probe ->
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            probe.answer = { usage ->
                if (usage.phase == MergePhase.Commit) {
                    entered.complete(Unit)
                    release.await()
                }
                if (usage.phase == MergePhase.Compare || usage.phase == MergePhase.Plan) one else share - one
            }
            val w = opened(later)
            w.compareInto()
            w.merge.review()
            w.merging { it.step == MergeStep.Confirm }
            w.merge.confirm()
            entered.await()
            assertEquals(share, controller.mergeReservedBytes, "the review does not hold its second set")
            w.close()
            w.current().end()
            assertEquals(0, controller.mergeReservedBytes, "a review that ended kept its second set")
            release.complete(Unit)
        }
    }
}
