package app.renkan.backup

import app.renkan.catalog.proto
import app.renkan.library.storage.ImportRecord
import app.renkan.library.storage.MergeLimits
import app.renkan.library.storage.libraryRows
import app.renkan.library.storage.libraryTest
import app.renkan.library.storage.rawExecute
import app.renkan.library.storage.seed
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/** Declines, or admits [compare] and [plan] bytes, and records what it was asked. */
internal class MergeProbe(val limits: MergeLimits = MergeLimits(100_000, 1_000_000, 10_000_000, 1L shl 20, 4L shl 20)) {
    @Volatile var compare: suspend () -> Long? = { 6L shl 20 }
    @Volatile var plan: suspend () -> Long? = { 6L shl 20 }
    @Volatile var prepare: suspend () -> Long? = { 7L shl 20 }
    @Volatile var commit: suspend () -> Long? = { 7L shl 20 }
    val effects = java.util.Collections.synchronizedSet(HashSet<Int>())
    val phases = java.util.Collections.synchronizedList(ArrayList<MergePhase>())
    val policy = MergePolicy(limits) { _, usage ->
        check(usage.limits === limits && usage.file.titles > 0)
        phases.add(usage.phase)
        when (usage.phase) {
            MergePhase.Compare -> compare()
            MergePhase.Plan -> plan()
            MergePhase.Prepare -> { effects.add(usage.effects); prepare() }
            MergePhase.Commit -> { effects.add(usage.effects); commit() }
        }
    }
}

internal suspend fun RestoreWindow.merging(isReached: (MergeFrame) -> Boolean): MergeFrame =
    frame.first { shown -> shown.merge?.let(isReached) == true }.merge!!

internal fun MergeFrame.isSettled() = preview != null && preview.revision == choices.revision

internal val RestoreWindow.merge: MergeActions get() = actions(frame.value).merge

/** Into collection [number], which is the same library on the same device unless told otherwise. */
internal suspend fun RestoreWindow.answerCollection(number: Int, isSameDevice: Boolean = true) {
    merge.answer(MergeAnswers(MergeTarget.Collection(number)))
    merge.answer(checkNotNull(frame.value.merge).answers.copy(isSameLibrary = true))
    merge.answer(checkNotNull(frame.value.merge).answers.copy(isSameDevice = isSameDevice))
}

internal suspend fun RestoreWindow.asked(): MergeFrame = merging { it.stage == MergeStage.Asking && it.collections != null }

internal suspend fun RestoreWindow.compared(): MergeFrame = merging { it.stage == MergeStage.Compared && it.isSettled() }

internal suspend fun RestoreWindow.refused(): MergeProblem = checkNotNull(merging { it.stage == MergeStage.Asking && it.problem != null }.problem)

class MergeRunTest {
    private val first: Fields = {
        category("private-Secret", 1) { varint(900, 1) }
        category("Open", 2)
        source(7, "Site")
        series(7, "S") { text(3, "Shown"); chapter("c") { float(9, 1f); varint(5, 1) } }
        series(7, "H") { text(3, "private-Title"); varint(17, 1); chapter("h") }
        series(7, "K") { text(3, "Kept") }
    }

    /** The same library later: S read further and renamed, H read, and N new in the hidden category. */
    private val later: Fields = {
        category("private-Secret", 1) { varint(900, 1) }
        category("Open", 2)
        source(7, "Site")
        source(8, "Second")
        series(7, "S") { text(3, "Renamed"); varint(17, 2); chapter("c") { float(9, 1f); varint(5, 0); varint(4, 1); varint(6, 3) } }
        series(7, "H") { text(3, "private-Title"); varint(17, 1); chapter("h") { varint(4, 1) } }
        series(7, "K") { text(3, "Kept") }
        series(8, "N") { text(3, "New") }
    }

    private val otherCollection = arrayOf(
        "INSERT INTO import_collection VALUES ('second', 'android')",
        "INSERT INTO import_receipt (attempt_id, collection_id, content_sha256, adapter_version, applied_at) VALUES ('r2', 'second', '${"b".repeat(64)}', 1, 5)",
        "INSERT INTO import_commit VALUES (2, 'r2')",
    )

    /** Collections 2 to 60 beside the seeded one, on two pages. */
    private val sixtyCollections = (2..60).toList().let { others ->
        arrayOf(
            "INSERT INTO import_collection SELECT 'c' || value, 'android' FROM json_each('$others')",
            "INSERT INTO import_receipt (attempt_id, collection_id, content_sha256, adapter_version, applied_at) SELECT 'r' || value, 'c' || value, '${"b".repeat(64)}', 1, 5 FROM json_each('$others')",
            "INSERT INTO import_commit SELECT value, 'r' || value FROM json_each('$others')",
        )
    }

    private fun merging(
        probe: MergeProbe = MergeProbe(), before: Fields? = first, rows: Array<String> = emptyArray(), available: Long = 1L shl 30, block: suspend RestoreFixture.(String) -> Unit,
    ) = libraryTest { path ->
        if (before != null) seed(path, fields = before)
        if (rows.isNotEmpty()) rawExecute(path, *rows)
        val fixture = RestoreFixture(path, available = available, merge = probe.policy)
        withTimeout(10_000) {
            try {
                fixture.ready()
                fixture.block(path)
            } finally {
                fixture.end()
            }
        }
    }

    private suspend fun RestoreFixture.opened(fields: Fields = later): RestoreWindow = window(proto(fields)).also { w ->
        w.choose()
        if (w.frame.first { it.merge != null || it.state is BackupState.AppNeeded || it.state is BackupState.Idle }.state is BackupState.AppNeeded) w.readAs(AndroidBackupApp.Komikku)
        w.asked()
    }

    private suspend fun RestoreWindow.compareInto(number: Int = 1): MergeFrame {
        answerCollection(number)
        merge.compare()
        return compared()
    }

    private val fileBytes = PreviewLimits.within(1L shl 30).reservedBytes

    /** What the comparisons of a budget of 1 GiB may reserve between them. */
    private val mergeShare = BackupShares.within(1L shl 30, merging = true).mergeBytes

    @Test
    fun anEmptyLibraryTakesAFirstImportWithoutAskingTheMergePolicy() {
        val probe = MergeProbe()
        merging(probe, before = null) {
            val w = window(proto(first))
            w.choose()
            if (w.frame.first { it.state is BackupState.AppNeeded || it.state is BackupState.Shown }.state is BackupState.AppNeeded) w.readAs(AndroidBackupApp.Komikku)
            w.review().confirm()
            w.status.first { it is RestoreStatus.Imported }
        }
        assertEquals(emptyList(), probe.phases)
    }

    @Test
    fun nothingIsChosenForThePersonAndNothingIsComparedUntilAllIsAnswered() {
        val probe = MergeProbe()
        merging(probe, rows = otherCollection) {
            val w = opened()
            val asked = w.asked()
            assertEquals(MergeAnswers(), asked.answers)
            assertEquals(listOf<Pair<Int, Int?>>(1 to 2, 2 to 0), asked.collections!!.rows.map { it.number to it.titles })
            assertEquals(5L, asked.collections.rows[1].since.toEpochMilliseconds())
            assertEquals(listOf(MergeSource("Site", null), MergeSource("Second", null)), asked.sources)
            assertEquals(setOf(T, K, R, H), asked.choices.groups)
            w.merge.compare()
            w.merge.answer(MergeAnswers(MergeTarget.Collection(1), isSameLibrary = true, isSameDevice = true))
            assertEquals(MergeAnswers(MergeTarget.Collection(1)), w.frame.value.merge!!.answers)
            w.merge.compare()
            w.merge.answer(w.frame.value.merge!!.answers.copy(isSameLibrary = true))
            w.merge.compare()
            w.merge.answer(w.frame.value.merge!!.answers.copy(isSameLibrary = false, isSameDevice = true))
            w.merge.compare()
            w.merge.answer(MergeAnswers(MergeTarget.Collection(3)))
            assertEquals(MergeTarget.Collection(1), w.frame.value.merge!!.answers.target)
            assertEquals(MergeStage.Asking, w.frame.value.merge!!.stage)
            assertEquals(emptyList(), probe.phases)
            assertEquals(fileBytes, controller.reservedBytes)
        }
    }

    @Test
    fun aComparisonShowsWhatWouldChangeAndWritesNothing() {
        val probe = MergeProbe()
        merging(probe) { path ->
            val before = libraryRows(path)
            val w = opened()
            val frame = w.compareInto()
            val preview = frame.preview!!
            assertEquals(MergeResult.Changes, preview.result)
            assertEquals(listOf(Triple("Shown", "Site", true), Triple("Kept", "Site", true), Triple("New", "Second", false)), preview.page.rows.map { Triple(it.name, it.source, it.isKnown) })
            assertEquals("Renamed", preview.page.rows[0].fileTitle)
            assertEquals(HiddenCounts(newCategories = 0, titles = 1, filedInHidden = 0, newlyHidden = 0), preview.hidden)
            assertEquals(1, preview.counts[ImportRecord.Title]!![MergeOutcome.Stored])
            assertFalse(listOf(frame.sources, frame.collections, preview).any { "private" in it.toString() })
            assertEquals(listOf(MergePhase.Compare, MergePhase.Plan), probe.phases)
            assertEquals(fileBytes + (6L shl 20), controller.reservedBytes)
            w.merge.change(MergeEdit.Consent(MergeConsent.ChangeHidden, true))
            assertTrue(w.compared().choices.changesHidden)
            w.close()
            w.current().end()
            assertEquals(0, controller.reservedBytes)
            assertEquals(before, libraryRows(path))
            assertEquals(0, driver.writes)
        }
    }

    @Test
    fun choicesAndPagesNeverReadTheLibraryAgain() = merging(before = { for (at in 0..TitlePage.ROWS) series(7, "t$at") { text(3, "T$at"); chapter("c") { float(9, 1f) } } }) {
        val w = opened { for (at in 0..TitlePage.ROWS) series(7, "t$at") { text(3, "T$at"); chapter("c") { float(9, 1f); varint(4, 1) } } }
        w.compareInto()
        val reads = AtomicInteger()
        driver.beforeBegin = { reads.incrementAndGet() }
        w.merge.change(MergeEdit.Group(R, false))
        assertFalse(w.compared().preview!!.page.rows[0].hasChapterOffers)
        w.merge.change(MergeEdit.Group(R, true))
        val revision = w.compared().choices.revision
        w.merge.showTitles(1)
        val second = w.merging { it.preview?.page?.index == 1 }
        assertEquals(listOf(TitlePage.ROWS), second.preview!!.page.rows.map { it.title })
        w.merge.showChapters(TitlePage.ROWS)
        val chapters = w.merging { it.chapters != null }
        assertEquals(listOf(OfferedClaim(true, null)), chapters.chapters!!.offers.map { it.claim })
        assertEquals(revision, chapters.choices.revision)
        w.merge.change(MergeEdit.Item(MergeItem.Claim(TitlePage.ROWS, 0), true))
        assertEquals(1, w.compared().preview!!.counts[ImportRecord.Reading]!![MergeOutcome.Stored])
        w.merge.showTitles(0)
        assertNull(w.merging { it.preview?.page?.index == 0 }.chapters)
        assertEquals(0, reads.get())
    }

    @Test
    fun aRefusedComparisonReadsNothingAndCanBeAskedForAgain() {
        val probe = MergeProbe()
        merging(probe) {
            val w = opened()
            w.answerCollection(1)
            val reads = AtomicInteger()
            driver.beforeBegin = { reads.incrementAndGet() }
            for (bytes in listOf(null, 0L, probe.policy.leastBytes!! - 1, mergeShare + 1, Long.MAX_VALUE, -1L)) {
                probe.compare = { bytes }
                w.merge.compare()
                assertEquals(MergeProblem.NotEnoughMemory, w.refused(), "$bytes")
                assertEquals(0 to fileBytes, reads.get() to controller.reservedBytes, "$bytes")
                assertEquals(1, probe.phases.count { it == MergePhase.Compare })
                probe.phases.clear()
                assertTrue(w.frame.value.merge!!.answers.isComplete)
                w.merge.answer(w.frame.value.merge!!.answers.copy(excluded = if (w.frame.value.merge!!.answers.excluded.isEmpty()) setOf(1) else emptySet()))
                assertNull(w.frame.value.merge!!.problem)
            }
            for (bytes in listOf(probe.policy.leastBytes, mergeShare)) {
                probe.compare = { bytes }
                probe.plan = { bytes }
                w.merge.compare()
                w.compared()
                assertEquals(fileBytes + bytes, controller.reservedBytes)
                w.merge.reconsider()
            }
        }
    }

    @Test
    fun tooLargeOrFailedReadsReleaseWhatWasReserved() {
        val ample = MergeProbe().limits
        for (limits in listOf(ample.copy(maxRows = 0), ample.copy(maxKeptBytes = 100), ample.copy(maxQueries = 1), ample.copy(maxTitleBytes = 1))) merging(MergeProbe(limits)) {
            val w = opened()
            w.answerCollection(1)
            w.merge.compare()
            assertEquals(MergeProblem.TooLarge, w.refused())
            assertNull(w.frame.value.merge!!.preview)
            assertEquals(fileBytes, controller.reservedBytes)
        }
        merging {
            val w = opened()
            w.answerCollection(1)
            driver.beforeBegin = { throw IOException() }
            w.merge.compare()
            assertEquals(MergeProblem.Unavailable, w.refused())
            assertEquals(fileBytes, controller.reservedBytes)
            driver.beforeBegin = {}
            w.merge.compare()
            w.compared()
        }
    }

    @Test
    fun limitsWhoseSumOverflowsAdmitNothing() {
        val probe = MergeProbe(MergeLimits(1, 1, 1, Long.MAX_VALUE, 1))
        merging(probe) {
            val w = opened()
            w.answerCollection(1)
            w.merge.compare()
            assertEquals(MergeProblem.NotEnoughMemory, w.refused())
        }
    }

    @Test
    fun aRefusedPlanKeepsTheChoicesAndTheNextChangeAsksAgain() {
        val probe = MergeProbe()
        merging(probe) {
            val w = opened()
            w.compareInto()
            w.merge.change(MergeEdit.Consent(MergeConsent.FileExistingTitles, true))
            w.compared()
            for (bytes in listOf(null, (6L shl 20) + 1)) {
                probe.plan = { bytes }
                w.merge.change(MergeEdit.Group(Q, true))
                val refused = w.merging { it.problem == MergeProblem.NotEnoughMemory }
                assertNull(refused.preview)
                assertEquals(MergeStage.Compared, refused.stage)
                assertTrue(refused.choices.filesExistingTitles)
                assertEquals(fileBytes + (6L shl 20), controller.reservedBytes)
                probe.plan = { 6L shl 20 }
                w.merge.change(MergeEdit.Group(Q, false))
                assertTrue(w.compared().choices.filesExistingTitles)
            }
        }
    }

    @Test
    fun anotherDestinationStartsOverAndHoldsOneReservation() = merging(rows = otherCollection) {
        val w = opened()
        w.compareInto(1)
        // Each change is acted on from a frame that its recomputation would otherwise replace, so wait for it.
        w.merge.change(MergeEdit.Item(MergeItem.Title(0, TitleValue.Title), true))
        w.compared()
        w.merge.change(MergeEdit.Consent(MergeConsent.ChangeHidden, true))
        val agreed = w.compared()
        assertTrue(agreed.choices.changesHidden && agreed.choices.items.isNotEmpty())
        w.merge.change(MergeEdit.Group(H, false))
        w.compared()
        w.merge.reconsider()
        val withheld = w.frame.value.merge!!
        assertEquals(Triple(MergeStage.Asking, null, null), Triple(withheld.stage, withheld.preview, withheld.chapters))
        assertTrue(withheld.choices.isOnly(T, K, R))
        w.merge.answer(withheld.answers.copy(target = MergeTarget.Collection(2)))
        assertEquals(MergeAnswers(MergeTarget.Collection(2)), w.frame.value.merge!!.answers)
        val second = w.compareInto(2)
        assertEquals(listOf(false, false, false), second.preview!!.page.rows.map { it.isKnown })
        assertTrue(second.choices.isOnly(T, K, R))
        assertTrue(second.choices.revision > agreed.choices.revision)
        assertEquals(fileBytes + (6L shl 20), controller.reservedBytes)
        w.merge.reconsider()
        w.merge.answer(MergeAnswers(MergeTarget.Separate))
        w.merge.compare()
        val separate = w.compared()
        assertTrue(separate.preview!!.overlaps)
        assertTrue(separate.choices.isOnly(T, K, R))
        w.merge.reconsider()
        val again = w.compareInto(1)
        assertTrue(again.choices.isOnly(T, K, R))
    }

    /** Whether only [groups] are chosen and nothing is agreed to. */
    private fun MergeChoices.isOnly(vararg groups: PreviewGroup) = this.groups == groups.toSet() && items.isEmpty() && categories.isEmpty() &&
        !fillsMissingReading && !filesExistingTitles && !changesHidden && !createsHiddenCategories && !hidesShownTitles

    @Test
    fun sourcesAndTheOtherDeviceAreLeftOutOnlyWhenSaid() = merging {
        val w = opened {
            source(7, "Site"); source(9, "Site"); source(10, "private-Source"); category("X", 1) { varint(900, 1) }
            series(7, "S"); series(9, "a"); series(0, "/file"); series(10, "p") { varint(17, 1) }
        }
        val asked = w.asked()
        assertEquals(listOf(MergeSource("Site", "7"), MergeSource("Site", "9"), MergeSource(null, null)), asked.sources)
        assertEquals(1, asked.unlistedSources)
        fun excluded(frame: MergeFrame) = frame.preview!!.counts.values.sumOf { it[MergeOutcome.SourceExcluded] ?: 0 }
        assertEquals(0, excluded(w.compareInto()))
        w.merge.reconsider()
        w.answerCollection(1, isSameDevice = false)
        w.merge.compare()
        val apart = w.compared()
        assertEquals(1, excluded(apart))
        assertTrue(apart.preview!!.page.rows.none { it.source == null })
        w.merge.reconsider()
        w.merge.answer(w.frame.value.merge!!.answers.copy(excluded = setOf(1)))
        w.merge.compare()
        assertEquals(2, excluded(w.compared()))
        w.merge.reconsider()
        w.merge.answer(w.frame.value.merge!!.answers.copy(excluded = setOf(3)))
        assertEquals(setOf(1), w.frame.value.merge!!.answers.excluded)
    }

    @Test
    fun anAgreementByNumberEndsWithTheGroupsItWasGivenFor() {
        val probe = MergeProbe()
        merging(probe) {
            val w = opened()
            w.compareInto()
            w.merge.change(MergeEdit.Consent(MergeConsent.ChangeHidden, true))
            assertTrue(w.compared().choices.changesHidden)
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            probe.plan = {
                entered.complete(Unit)
                release.await()
                6L shl 20
            }
            w.merge.change(MergeEdit.Group(R, false))
            entered.await()
            val between = w.frame.value.merge!!
            assertFalse(between.choices.changesHidden || between.isSettled())
            assertEquals(HiddenCounts(0, 0, 0, 0), between.preview!!.hidden)
            w.merge.change(MergeEdit.Consent(MergeConsent.ChangeHidden, true))
            assertTrue(w.frame.value.merge === between)
            release.complete(Unit)
            assertEquals(1, w.compared().preview!!.hidden.titles)
            w.merge.change(MergeEdit.Consent(MergeConsent.HideShownTitles, true))
            w.merge.change(MergeEdit.Consent(MergeConsent.CreateHiddenCategories, true))
            assertFalse(w.compared().choices.run { hidesShownTitles || createsHiddenCategories })
        }
    }

    @Test
    fun onlyWhatTheFrameOffersCanBeAccepted() = merging(before = { category("Taken", 5); first() }) {
        val w = opened { category("taken", 5); later() }
        val frame = w.compareInto()
        val question = frame.preview!!.categories.single()
        val refused = listOf(
            MergeEdit.Item(MergeItem.Title(0, TitleValue.Author), true), MergeEdit.Item(MergeItem.Title(1, TitleValue.Title), true), MergeEdit.Item(MergeItem.Claim(0, 0), true),
            MergeEdit.Item(MergeItem.Claim(1, 0), true), MergeEdit.Category(question.category + 1, CategoryChoice.Skip),
            MergeEdit.Category(question.category, CategoryChoice.Rename("x".repeat(LONGEST_NAME + 1))), MergeEdit.Group(PreviewGroup.Trackers, true), MergeEdit.Group(T, true),
            MergeEdit.Category(question.category, null), MergeEdit.Consent(MergeConsent.ChangeHidden, false),
        )
        val before = w.frame.value
        for (edit in refused) w.merge.change(edit)
        assertTrue(w.frame.value === before)
        w.merge.showChapters(1)
        w.merge.showChapters(0)
        assertEquals(0, w.merging { it.chapters != null }.chapters!!.title)
        w.merge.change(MergeEdit.Item(MergeItem.Bookmark(0, 0), true))
        w.compared()
        w.merge.change(MergeEdit.Category(question.category, CategoryChoice.Rename("Other")))
        val accepted = w.compared()
        assertEquals(setOf<MergeItem>(MergeItem.Bookmark(0, 0)), accepted.choices.items)
        assertFalse(accepted.preview!!.categories.single().isUnanswered)
        assertEquals(false, accepted.chapters!!.offers.single().bookmark)
        w.merge.change(MergeEdit.Category(question.category, CategoryChoice.Rename("Secret")))
        assertFalse(w.compared().preview!!.categories.single().isUnanswered)
        for (name in listOf("Open", "private-Secret", "PRIVATE-secret", "", "a\u0000b")) {
            w.merge.change(MergeEdit.Category(question.category, CategoryChoice.Rename(name)))
            assertTrue(w.compared().preview!!.categories.single().isUnanswered)
        }
    }

    @Test
    fun anotherListingWithholdsTheComparisonAndEndsEveryAgreement() {
        val probe = MergeProbe()
        val secret: Fields = { category("private-Secret", 1) { varint(900, 1) } }
        merging(probe, before = { secret(); series(7, "S") { text(3, "Shown") }; series(7, "K") { text(3, "Kept"); varint(17, 1) } }) { path ->
            val w = opened { secret(); series(7, "S") { text(3, "Shown"); varint(17, 1) }; series(7, "K") { text(3, "Kept"); varint(17, 1) } }
            w.compareInto()
            w.merge.change(MergeEdit.Consent(MergeConsent.HideShownTitles, true))
            // A press on a frame that was replaced meanwhile does nothing, so the next consent waits for the frame it answers.
            w.merging { it.stage == MergeStage.Compared && it.isSettled() && it.choices.hidesShownTitles }
            w.merge.change(MergeEdit.Consent(MergeConsent.ChangeHidden, true))
            val agreed = w.merging { it.stage == MergeStage.Compared && it.isSettled() && it.choices.changesHidden }
            assertTrue(agreed.choices.hidesShownTitles && agreed.choices.changesHidden)
            assertEquals(HiddenCounts(newCategories = 0, titles = 1, filedInHidden = 1, newlyHidden = 1), agreed.preview!!.hidden)
            val kept = w.frame.value
            val old = w.actions(kept).merge
            // S takes the place of K in the hidden category, so every number stays and means another title.
            val swap = { table: String -> "UPDATE $table SET edition_id = (SELECT edition_id FROM imported_edition WHERE series_key = 'S')" }
            rawExecute(path, swap("edition_category"), swap("imported_edition_category"))
            library.retryListing()
            w.frame.first { it.listingVersion != kept.listingVersion }
            old.change(MergeEdit.Consent(MergeConsent.HideShownTitles, true))
            old.reconsider()
            val again = w.merging { it.stage == MergeStage.Compared && it.isSettled() && it.choices.revision > agreed.choices.revision }
            assertTrue(w.frame.value.listingVersion!! > kept.listingVersion!!)
            assertEquals(agreed.preview.hidden, again.preview!!.hidden)
            assertTrue(again.choices.isOnly(T, K, R, H))
            assertEquals(2, probe.phases.count { it == MergePhase.Compare })
            assertEquals(fileBytes + (6L shl 20), controller.reservedBytes)
        }
    }

    @Test
    fun heldCallbacksOfEarlierFramesDoNothing() = merging(rows = otherCollection) {
        val w = opened()
        val empty = w.actions(w.frame.value).merge
        w.merge.answer(MergeAnswers(MergeTarget.Collection(1)))
        empty.answer(MergeAnswers(MergeTarget.Separate))
        assertEquals(MergeTarget.Collection(1), w.frame.value.merge!!.answers.target)
        w.answerCollection(1)
        val compare = w.actions(w.frame.value).merge
        w.merge.answer(w.frame.value.merge!!.answers.copy(isSameDevice = false))
        compare.compare()
        assertEquals(MergeStage.Asking, w.frame.value.merge!!.stage)
        w.merge.compare()
        w.compared()
        val visit = w.visit()
        val left = visit.actions(w.frame.value).merge
        val old = w.actions(w.frame.value).merge
        w.merge.change(MergeEdit.Group(Q, true))
        w.compared()
        old.change(MergeEdit.Group(Q, false))
        old.reconsider()
        assertTrue(Q in w.compared().choices.groups)
        visit.leave()
        left.reconsider()
        val shown = w.frame.value
        visit.actions(shown).merge.reconsider()
        assertTrue(w.frame.value === shown)
        // A rotation keeps what is shown and ends what was held.
        val turned = w.actions(shown).merge
        w.detachView(replaced = false)
        assertTrue(w.frame.value.merge === shown.merge && w.frame.value !== shown)
        turned.reconsider()
        assertEquals(MergeStage.Compared, w.frame.value.merge!!.stage)
        w.merge.reconsider()
        assertEquals(MergeStage.Asking, w.frame.value.merge!!.stage)
    }

    @Test
    fun anotherWindowEndsTheComparisonAndItsReservation() = merging {
        val w = opened()
        w.compareInto()
        val old = w.actions(w.frame.value).merge
        val other = opened()
        assertEquals(BackupState.Idle(), w.frame.value.state)
        assertNull(w.frame.value.merge)
        old.reconsider()
        assertEquals(MergeAnswers(), other.frame.value.merge!!.answers)
        assertEquals(fileBytes, controller.reservedBytes)
        other.compareInto()
        other.dispose()
        other.current().end()
        assertEquals(0L, controller.reservedBytes)
    }

    @Test
    fun aComparisonThatIsReadingEndsBeforeTheNextOneReserves() = merging {
        val w = opened()
        w.answerCollection(1)
        for (round in 1..3) {
            val entered = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            driver.beforeBegin = {
                driver.beforeBegin = {}
                entered.complete(Unit)
                check(release.await(10, SECONDS))
            }
            w.merge.compare()
            entered.await()
            assertEquals(MergeStage.Comparing, w.frame.value.merge!!.stage)
            w.merge.reconsider()
            w.merge.answer(w.frame.value.merge!!.answers.copy(excluded = if (round % 2 == 0) emptySet() else setOf(1)))
            w.merge.compare()
            assertEquals(fileBytes + (6L shl 20), controller.reservedBytes)
            release.countDown()
            val shown = w.compared()
            assertEquals(round % 2 == 0, shown.preview!!.page.rows.any { it.name == "New" })
            assertEquals(fileBytes + (6L shl 20), controller.reservedBytes)
            w.merge.reconsider()
        }
        w.close()
        w.current().end()
        assertEquals(0L, controller.reservedBytes)
    }

    @Test
    fun closingDuringAReadReleasesBoth() = merging {
        val w = opened()
        w.answerCollection(1)
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        driver.beforeBegin = {
            entered.complete(Unit)
            check(release.await(10, SECONDS))
        }
        w.merge.compare()
        entered.await()
        val work = w.current()
        w.close()
        assertNull(w.frame.value.merge)
        release.countDown()
        work.end()
        assertEquals(0L, controller.reservedBytes)
    }

    @Test
    fun manyRoundsKeepOneReservation() = merging {
        val w = opened()
        repeat(50) {
            w.compareInto()
            assertEquals(fileBytes + (6L shl 20), controller.reservedBytes)
            w.merge.reconsider()
        }
    }

    @Test
    fun collectionsThatCantBeReadCanBeReadAgain() = merging {
        val fails = AtomicInteger()
        val w = window(proto(later))
        driver.beforeBegin = { if (fails.incrementAndGet() > 1) throw IOException() }
        w.choose()
        if (w.frame.first { it.merge != null || it.state is BackupState.AppNeeded }.state is BackupState.AppNeeded) w.readAs(AndroidBackupApp.Komikku)
        val failed = w.merging { it.problem == MergeProblem.Unavailable }
        assertNull(failed.collections)
        driver.beforeBegin = {}
        w.merge.lookFurther()
        assertNull(w.asked().problem)
        assertNotNull(w.compareInto().preview)
    }

    @Test
    fun manyCollectionsComeInPagesAndAreCountedOnlyThere() {
        val rows = arrayOf(
            "INSERT INTO import_collection SELECT 'c' || value, 'android' FROM json_each('${(2..60).toList()}')",
            "INSERT INTO import_receipt (attempt_id, collection_id, content_sha256, adapter_version, applied_at) SELECT 'r' || value, 'c' || value, '${"b".repeat(64)}', 1, 5 FROM json_each('${(2..60).toList()}')",
            "INSERT INTO import_commit SELECT value, 'r' || value FROM json_each('${(2..60).toList()}')",
        )
        merging(rows = rows) {
            val w = opened()
            val page = w.asked().collections!!
            assertEquals((1..50).toList() to 60, page.rows.map { it.number } to page.count)
            val reads = AtomicInteger()
            driver.beforeBegin = { reads.incrementAndGet() }
            w.merge.showCollections(1)
            assertEquals((51..60).toList(), w.merging { it.collections?.index == 1 }.collections!!.rows.map { it.number })
            assertEquals(10, reads.get())
            w.merge.answer(MergeAnswers(MergeTarget.Collection(1)))
            assertNull(w.frame.value.merge!!.answers.target)
            w.merge.answer(MergeAnswers(MergeTarget.Collection(55)))
            w.merge.showCollections(0)
            assertEquals(MergeTarget.Collection(55), w.merging { it.collections?.index == 0 }.answers.target)
        }
    }

    @Test
    fun aChangeOfTheLibraryEndsWhatIsStillOnScreen() {
        val probe = MergeProbe()
        merging(probe) {
            val w = opened()
            w.compareInto()
            val entered = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            probe.plan = {
                entered.complete(Unit)
                check(release.await(10, SECONDS))
                6L shl 20
            }
            w.merge.change(MergeEdit.Consent(MergeConsent.FileExistingTitles, true))
            entered.await()
            // The plan can't end yet, so the earlier frame stays while the library shows another listing.
            val shown = w.frame.value
            try {
                library.hideCategory(library.state.value.categories.single { it.name == "Open" }.id)
                library.state.first { it.categoriesCurrent && it.listingVersion != shown.listingVersion }
                w.merge.change(MergeEdit.Group(Q, true))
                assertTrue(w.frame.value === shown, "groups")
                w.merge.reconsider()
                assertTrue(w.frame.value === shown, "answers")
            } finally {
                probe.plan = { 6L shl 20 }
                release.countDown()
            }
            val again = w.frame.first { it.listingVersion != null && it.listingVersion != shown.listingVersion && it.merge?.isSettled() == true }.merge!!
            assertTrue(again.choices.isOnly(T, K, R, H))
        }
    }

    @Test
    fun nothingOfAnEarlierChoiceOfGroupsCanBeAccepted() {
        val probe = MergeProbe()
        merging(probe, before = { category("Taken", 5); first() }) {
            val w = opened { category("taken", 5); later() }
            val question = w.compareInto().preview!!.categories.single().category
            w.merge.showChapters(0)
            w.merging { it.chapters != null }
            val edits = listOf(
                K to MergeEdit.Category(question, CategoryChoice.Skip), T to MergeEdit.Item(MergeItem.Title(0, TitleValue.Title), true),
                R to MergeEdit.Item(MergeItem.Bookmark(0, 0), true),
            )
            for ((group, edit) in edits) {
                val entered = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                probe.plan = {
                    entered.complete(Unit)
                    release.await()
                    6L shl 20
                }
                w.merge.change(MergeEdit.Group(group, false))
                entered.await()
                val between = w.frame.value
                w.merge.change(edit)
                assertTrue(w.frame.value === between, "$group")
                w.merge.change(MergeEdit.Group(group, true))
                val restored = w.frame.value
                assertTrue(group in restored.merge!!.choices.groups && !restored.merge.isSettled())
                w.merge.change(edit)
                assertTrue(w.frame.value === restored, "$group again")
                probe.plan = { 6L shl 20 }
                release.complete(Unit)
                assertTrue(w.compared().choices.run { items.isEmpty() && categories.isEmpty() })
                if (w.frame.value.merge!!.chapters == null) {
                    w.merge.showChapters(0)
                    w.merging { it.chapters != null }
                }
            }
            // Without another choice of groups, the next answer needn't wait for the plan of the one before.
            probe.plan = { awaitCancellation() }
            w.merge.change(edits[0].second)
            w.merge.change(edits[1].second)
            assertTrue(w.frame.value.merge!!.choices.run { items.size == 1 && categories.size == 1 })
        }
    }

    @Test
    fun theFileIsHeldOnlyWhileItsOwnPolicyAdmitsThat() {
        fun RestoreUsage.held() = if (phase == RestorePhase.Preview) null else RestoreSpace(64L shl 20, 1)
        merging {
            probe = { it.held() }
            val w = window(proto(first))
            w.choose()
            val refused = w.frame.first { it.merge != null || it.state is BackupState.Idle && it.state != BackupState.Idle() }
            assertEquals(BackupState.Idle(PreviewProblem.NotEnoughMemory), refused.state)
            controller.current().end()
            assertEquals(0, controller.reservedBytes)
        }
        merging {
            val w = opened()
            w.compareInto()
            probe = { it.held() }
            library.retryListing()
            assertEquals(BackupState.Idle(PreviewProblem.NotEnoughMemory), w.frame.first { it.state is BackupState.Idle }.state)
            controller.current().end()
            assertEquals(0, controller.reservedBytes)
        }
    }

    /** Declines only once the request is superseded, as a policy that doesn't notice that would. */
    private suspend fun refuseWhenSuperseded(entered: CompletableDeferred<Unit>): Nothing? {
        entered.complete(Unit)
        try {
            awaitCancellation()
        } catch (_: CancellationException) {
            return null
        }
    }

    @Test
    fun aLateRefusalOfAnEarlierPageEndsNothing() = merging {
        val w = opened()
        val entered = CompletableDeferred<Unit>()
        val asked = CompletableDeferred<Unit>()
        val admitted = probe
        probe = { refuseWhenSuperseded(entered) }
        w.merge.showCollections(1)
        entered.await()
        probe = { usage -> admitted(usage).also { asked.complete(Unit) } }
        w.merge.showCollections(2)
        assertNotNull(withTimeoutOrNull(5_000) { asked.await() })
        assertEquals(BackupState.Merging, w.frame.value.state)
    }

    @Test
    fun aLateRefusalForAnEarlierListingKeepsTheRequestToCompare() {
        val probe = MergeProbe()
        merging(probe) {
            val w = opened()
            w.answerCollection(1)
            val entered = CompletableDeferred<Unit>()
            probe.compare = { refuseWhenSuperseded(entered) }
            w.merge.compare()
            entered.await()
            probe.compare = { 6L shl 20 }
            library.retryListing()
            assertNotNull(withTimeoutOrNull(5_000) { w.compared() })
        }
    }

    @Test
    fun eachSourceLabelStaysApartFromEveryOtherAlsoOnceAnIdIsAdded() = merging {
        val w = opened {
            source(7, "Site")
            source(8, "Site")
            source(9, "Site · 7")
            source(10, "Site · 7 · 9")
            source(0, null)
            source(11, DEVICE_FILES)
            source(12, "$DEVICE_FILES · 11")
            for (id in listOf(7L, 8L, 9L, 10L, 0L, 11L, 12L)) series(id, if (id == 0L) "/file" else "s$id") { text(3, "T$id") }
        }
        val sources = w.asked().sources
        assertEquals(
            listOf(
                MergeSource("Site", "7"), MergeSource("Site", "8"), MergeSource("Site · 7", "9"), MergeSource("Site · 7 · 9", "10"), MergeSource(null, null),
                MergeSource(DEVICE_FILES, "11"), MergeSource("$DEVICE_FILES · 11", "12"),
            ),
            sources,
        )
        val labels = sources.map { listOfNotNull(it.name ?: DEVICE_FILES, it.id).joinToString(" · ") }
        assertEquals(labels.size, labels.toSet().size, "$labels")
    }

    @Test
    fun aChosenCollectionThatCannotBeListedNowIsNotCompared() {
        val probe = MergeProbe()
        merging(probe, rows = sixtyCollections) {
            val w = opened()
            w.merge.showCollections(1)
            w.merging { it.collections?.index == 1 }
            w.answerCollection(55)
            driver.beforeShownTitles = { throw IOException() }
            w.merge.showCollections(0)
            val unlisted = w.merging { it.collections == null }
            assertEquals(MergeTarget.Collection(55), unlisted.answers.target)
            w.merge.compare()
            assertEquals(MergeStage.Asking, w.frame.value.merge!!.stage)
            val version = library.state.value.listingVersion
            driver.beforeCollections = { throw IOException() }
            library.retryListing()
            val reread = w.frame.first { it.listingVersion != null && it.listingVersion != version && it.merge != null }.merge!!
            assertNull(reread.collections)
            assertEquals(MergeTarget.Collection(55), reread.answers.target)
            w.merge.compare()
            assertEquals(MergeStage.Asking, w.frame.value.merge!!.stage)
            assertEquals(emptyList(), probe.phases)
            driver.beforeShownTitles = {}
            driver.beforeCollections = {}
            w.merge.answer(reread.answers.copy(target = MergeTarget.Separate))
            w.merge.compare()
            assertNotNull(w.compared().preview)
        }
    }
}
