package app.renkan.capacity

import app.renkan.backup.BackupShares
import app.renkan.backup.BackupState
import app.renkan.backup.MergeAnswers
import app.renkan.backup.MergeChoices
import app.renkan.backup.MergeFrame
import app.renkan.backup.MergePhase
import app.renkan.backup.MergeProblem
import app.renkan.backup.MergeRefusal
import app.renkan.backup.MergeStage
import app.renkan.backup.MergeStep
import app.renkan.backup.PreviewProblem
import app.renkan.backup.PreviewRefusal
import app.renkan.backup.PreviewStep
import app.renkan.backup.RestoreFrame
import app.renkan.backup.RestoreStatus
import app.renkan.backup.RestoreStep
import app.renkan.library.access.PathDocuments
import app.renkan.library.storage.LibraryStaleStateException
import app.renkan.library.storage.ReadingStateResetException
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicLong
import kotlin.io.path.createDirectories
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** Runs every scenario in this process on a small library, so the measurements and their checks stay honest. */
class CapacityHarnessTest {

    /** A merge needs room beside the preview, so the check models a device whose budget holds both. */
    private val capacity = 1L shl 30
    private val heapMiB = Runtime.getRuntime().maxMemory() / (1024 * 1024)

    private fun config(
        scenario: Scenario,
        database: Path,
        chapters: Int = 1_000,
        capChapters: Int? = null,
        heapClassMiB: Long = heapMiB,
        available: Long = capacity,
        mergeAnswer: (suspend (MergePhase) -> Long?)? = null,
    ) = CapacityConfig(
        scenario = scenario,
        shape = Shape.Uniform,
        chapters = chapters,
        seed = 11,
        run = 0,
        heapClassMiB = heapClassMiB,
        productionAvailableBytes = available,
        databasePath = database,
        workDir = database.resolveSibling("${database.fileName}.work"),
        capChapters = capChapters,
        mergeAnswer = mergeAnswer,
    )

    private fun directory(name: String): Path = Files.createTempDirectory("capacity-$name").also { it.createDirectories() }

    /** How long a run that records a refusal of its own may take, which a run that waits for its limit passes. */
    private val refusalWithinMillis = 120_000L

    private val documents = PathDocuments()
    private val localChapters = LocalChapterFolder { folder -> PathDocuments.describe(folder) }

    private fun assertReported(result: CapacityResult, vararg timings: String) {
        println(result.toJsonLine())
        assertTrue(
            result.passed,
            "${result.scenario} failed: ${result.reason}; expected ${result.expected}, found ${result.found}; " +
                "checks ${result.checks}; timings ${result.timings.keys}",
        )
        for (name in timings) assertTrue(result.timings[name] != null, "${result.scenario} has no $name")
        assertTrue(result.checks.values.all { it }, "${result.scenario} checks: ${result.checks}")
        assertTrue(result.maxMemory > 0 && result.availableBytes > 0 && result.heapClassMiB > 0)
        assertTrue(result.memory.getValue("all").javaBytes > 0, "${result.scenario} has no peak")
        assertTrue(result.initialDbBytes >= 0 && result.freeBytesDb > 0 && result.freeBytesStaging > 0)
        val line = result.toJsonLine()
        for (key in listOf(
            "platform", "heapClassMiB", "maxMemory", "productionAvailableBytes", "availableBytes", "previewShareBytes",
            "mergeShareBytes", "mergeReservedPeakBytes", "admitted", "ballastBytes", "memoryClassMiB", "largeMemoryClassMiB", "scenario", "shape",
            "chapters", "seed", "run", "outcome", "passed", "reason", "timings", "memory", "disk", "initialDbBytes",
            "freeBytesDb", "freeBytesStaging", "diskGate", "restoreUsage", "mergeUsage", "expected", "found", "checks",
        )) {
            assertTrue(key in topLevelKeys(line), "${result.scenario} has no top-level $key in $line")
        }
    }

    @Test
    fun backupSetupFailureIsReportedWithoutSampling() = runBlocking {
        val dir = directory("setup-failure")
        val cfg = config(Scenario.Restore, dir.resolve("library.db"))
        Files.createDirectories(cfg.workDir.resolve("backup.gz"))
        val result = runCapacity(cfg, DesktopProbe(), documents)
        assertEquals(CapacityResult.OUTCOME_FAILED, result.outcome)
        assertFalse(result.passed)
        assertEquals(0L, result.memory.getValue("all").javaBytes)
        assertFalse(Files.exists(cfg.workDir))
    }

    @Test
    fun missingCacheExtensionFailsAtOpenWithoutWaitingForAListing() = runBlocking {
        val dir = directory("missing-extension")
        val cfg = config(Scenario.Restore, dir.resolve("library.db"), chapters = 10)
            .copy(sqliteExtension = dir.resolve("missing.so").toString(), timeoutMillis = 1)
        val result = runCapacity(cfg, DesktopProbe(), documents)
        assertEquals(CapacityResult.OUTCOME_FAILED, result.outcome)
        assertEquals("SQLiteException", result.reason)
        assertFalse(result.passed)
        assertTrue("\"sqliteProfile\":{}" in result.toJsonLine())
    }

    @Test
    fun sqliteProfilesOnlyTheRequestedWriteAndItsListing() = runBlocking {
        val extension = CapacityDesktopChild.sqliteExtension() ?: return@runBlocking
        for (scenario in listOf(Scenario.Restore, Scenario.Merge)) {
            val cfg = config(scenario, directory("profile").resolve("library.db"))
            val result = runCapacity(cfg.copy(sqliteExtension = extension), DesktopProbe(), documents, localChapters)
            assertReported(result, TimingNames.ImportWrite, TimingNames.FirstListing)
            val profile = checkNotNull(result.sqliteProfile)
            for (name in listOf("chapter", "importedChapter")) {
                val group = profile.statements.getValue(name)
                assertEquals(cfg.chapters, group.prepares)
                assertEquals(cfg.chapters * 2, group.steps)
            }
            assertTrue(profile.write.count > 2 && profile.listing.count >= 2)
            assertTrue(profile.write.maxBytes > 0 && profile.listing.maxBytes > 0)
            val elapsed = profile.beginNanos + profile.commitNanos + profile.otherNanos +
                profile.statements.values.sumOf { it.prepareNanos + it.stepNanos }
            assertTrue(profile.otherNanos >= 0)
            assertEquals(result.timings[TimingNames.ImportWrite], elapsed / 1_000_000)
            val line = result.toJsonLine()
            assertTrue("sqliteProfile" in topLevelKeys(line))
            assertFalse(extension in line)
        }
    }

    @Test
    fun aFreshRestoreReportsItsWriteItsListingsAndItsRescan() = runBlocking {
        val database = directory("restore").resolve("library.db")
        val result = runCapacity(config(Scenario.Restore, database), DesktopProbe(), documents)
        assertReported(
            result,
            TimingNames.ImportWrite, TimingNames.CompetingSave, TimingNames.ReadingPlaceSave, TimingNames.PostCommitPublication,
            TimingNames.FirstListing, TimingNames.BookmarkRelist, TimingNames.Rescan, TimingNames.Reopen, TimingNames.Integrity,
            TimingNames.ForeignKeys,
        )
        assertFalse("sqliteProfile" in topLevelKeys(result.toJsonLine()))
        assertEquals("imported", result.outcome)
        assertEquals(expectedCounts(CapacitySpec(Shape.Uniform, 1_000, 11)), result.expected)
        assertEquals(result.expected, result.found)
        assertEquals(10, result.found.searches)
        // The stored history is what the file held, and not what its receipt says of it.
        assertEquals(result.expected.history, result.found.history, "the history the library stores is not the file's")
        assertTrue(result.expected.history > 0)
        // Both requests asked for during the write began inside it, before its commit.
        assertEquals(true, result.checks["saveStartedInWrite"], "the save began outside the write")
        assertEquals(true, result.checks["listingStartedInWrite"], "the listing began outside the write")
        // The reader's own save waits behind the restore too, and then finds no chapter in the empty library.
        assertEquals(true, result.checks["placeStartedInWrite"], "the reading-place save began outside the write")
        assertEquals(true, result.checks["placeFoundNoChapter"], "the reading-place save found a chapter to save")
        assertTrue(result.timings.getValue(TimingNames.PostCommitPublication) > 0, "the listing waited for nothing")
        assertTrue(!result.toJsonLine().contains(database.parent.toString()), "The result names a path")
    }

    @Test
    fun aRunWhoseActivityLeftTheTopFailsWithItsReasonAndCheck() = runBlocking {
        val result = runCapacity(config(Scenario.NoCapacity, directory("front").resolve("library.db")), DesktopProbe(), documents)
        assertTrue(result.passed, "the refusal did not pass: ${result.reason}")
        assertEquals(result, result.heldInFront(stayed = true))
        val left = result.heldInFront(stayed = false)
        assertFalse(left.passed, "a run that left the top still passed")
        assertEquals(false, left.checks[CHECK_STAYED_IN_FRONT])
        assertEquals(result.checks, left.checks - CHECK_STAYED_IN_FRONT)
        assertTrue(left.reason.orEmpty().contains("left the top"), "the reason does not say why: ${left.reason}")
        assertTrue("\"passed\":false" in left.toJsonLine())
    }

    @Test
    fun onlyTheLibrarysRefusalOfAPlaceWithNoChapterCountsAsExpected() = runBlocking {
        assertEquals(true, placeSaveOutcome {})
        assertEquals(false, placeSaveOutcome { throw LibraryStaleStateException("The chapter has no pages.") })
        assertNull(placeSaveOutcome { throw ReadingStateResetException("The chapter's reading state was started over.") })
        assertNull(placeSaveOutcome { throw IOException() })
        assertNull(placeSaveOutcome { throw IllegalStateException() })
    }

    @Test
    fun aRefusalTheScenarioDoesNotExpectFailsTheRun() = runBlocking {
        // A budget too small to preview the file is refused for want of memory, which a restore does not expect.
        val result = runCapacity(
            config(Scenario.Restore, directory("unexpected").resolve("library.db"), available = 1L shl 20),
            DesktopProbe(),
            documents,
        )
        assertFalse(result.passed, "a refusal that no scenario expects passed: ${result.reason}")
        assertEquals("failed", result.outcome)
        assertEquals(true, result.checks["noWrite"], "the refused run wrote something")
        assertTrue(result.reason.orEmpty().contains("NotEnoughMemory"), "the reason does not name the problem: ${result.reason}")
        assertEquals(null, result.timings[TimingNames.ImportWrite], "a refused run timed a write")
    }

    @Test
    fun aColdOpenMeasuresOnlyOpeningWhatWasRestored() = runBlocking {
        val database = directory("cold").resolve("library.db")
        val restored = runCapacity(config(Scenario.Restore, database), DesktopProbe(), documents)
        assertTrue(restored.passed, "${restored.reason}")
        val result = runCapacity(config(Scenario.Cold, database), DesktopProbe(), documents)
        assertReported(result, TimingNames.Reopen, TimingNames.ForeignKeys)
        assertEquals("imported", result.outcome)
        assertEquals(restored.expected, result.found)
    }

    @Test
    fun aMergeReportsItsWriteItsMixedRescanAndTheControl() = runBlocking {
        val result = runCapacity(config(Scenario.Merge, directory("merge").resolve("library.db")), DesktopProbe(), documents, localChapters)
        assertReported(
            result,
            TimingNames.ImportWrite, TimingNames.ReadingPlaceSave, TimingNames.FirstListing, TimingNames.MixedRescan,
            TimingNames.ControlRescan, TimingNames.ControlSetup, TimingNames.LocalChapters, TimingNames.Reopen, TimingNames.Integrity,
        )
        assertEquals("merged", result.outcome)
        assertEquals(true, result.checks["placeStartedInWrite"], "the reading-place save began outside the merge's write")
        assertEquals(true, result.checks["placeSaved"], "the reading-place save didn't store the place")
        assertEquals(100, result.found.localChapters)
        assertEquals(20, result.found.searches)
        assertEquals(result.expected, result.found)
    }

    @Test
    fun aMergeAtTheSmallestClassMergesAndReportsBothShares() = runBlocking {
        // The 128 MiB class has 74.7 MiB for a library, which the two shares divide between them.
        val budget = productionAvailableBytes(128)
        val result = runCapacity(config(Scenario.Merge, directory("small").resolve("library.db"), available = budget), DesktopProbe(), documents, localChapters)
        assertReported(result, TimingNames.ImportWrite, TimingNames.MixedRescan, TimingNames.LocalChapters)
        assertEquals("merged", result.outcome, "${result.reason}; checks ${result.checks}")
        assertEquals(budget, result.availableBytes)
        assertEquals(budget, result.productionAvailableBytes)
        val shares = BackupShares.within(budget, merging = true)
        assertEquals(shares.previewBytes, result.previewShareBytes)
        assertEquals(shares.mergeBytes, result.mergeShareBytes)
        assertTrue(result.previewShareBytes + result.mergeShareBytes <= budget, "the shares pass the budget")
        assertTrue(result.mergeReservedPeakBytes > 0, "the comparison reserved nothing")
        assertTrue(result.mergeReservedPeakBytes <= result.mergeShareBytes, "a comparison reserved past its share")
        assertEquals(result.expected, result.found)
    }

    @Test
    fun aComparisonAnsweredLessThanItsLimitsRequireFailsInsteadOfWaiting() = runBlocking {
        // A comparison given a MiB cannot hold what its limits require, so the library refuses it. The run records
        // that refusal and fails at once, rather than waiting for the limit of the run.
        val result = withTimeout(refusalWithinMillis) {
            runCapacity(
                config(Scenario.Merge, directory("tiny").resolve("library.db"), mergeAnswer = { MIB_BYTES }),
                DesktopProbe(),
                documents,
                localChapters,
            )
        }
        println(result.toJsonLine())
        assertEquals(CapacityResult.OUTCOME_FAILED, result.outcome, "${result.reason}; checks ${result.checks}")
        assertFalse(result.passed, "a comparison answered too little passed")
        assertTrue(result.reason.orEmpty().contains("NotEnoughMemory"), "the reason does not name the refusal: ${result.reason}")
        assertEquals(true, result.checks["noWrite"], "a refused comparison wrote something")
        assertEquals(true, result.checks["noRefusalReceipt"], "a refused comparison left a receipt")
        assertEquals(null, result.timings[TimingNames.ImportWrite], "a refused comparison timed a write")
    }

    @Test
    fun aReviewAnsweredPastItsShareFailsInsteadOfWaiting() = runBlocking {
        // The plan may take the whole share, so nothing is left beside the comparison for the review to hold.
        val budget = productionAvailableBytes(128)
        val shares = BackupShares.within(budget, merging = true)
        val least = checkNotNull(shares.mergeLimits).let { it.maxKeptBytes + it.maxTitleBytes }
        val result = withTimeout(refusalWithinMillis) {
            runCapacity(
                config(
                    Scenario.Merge,
                    directory("noroom").resolve("library.db"),
                    available = budget,
                    mergeAnswer = { phase -> if (phase == MergePhase.Compare || phase == MergePhase.Plan) least else shares.mergeBytes },
                ),
                DesktopProbe(),
                documents,
                localChapters,
            )
        }
        println(result.toJsonLine())
        assertEquals(CapacityResult.OUTCOME_FAILED, result.outcome, "${result.reason}; checks ${result.checks}")
        assertTrue(result.reason.orEmpty().contains("NoRoomToImport"), "the reason does not name the refusal: ${result.reason}")
        assertEquals(true, result.checks["noWrite"], "a refused review wrote something")
        assertEquals(true, result.checks["noRefusalReceipt"], "a refused review left a receipt")
        // The comparison held its set while the review asked for more, and nothing else was ever held.
        assertEquals(least, result.mergeReservedPeakBytes, "the reported peak is not what the comparison held")
    }

    @Test
    fun aRefusalAtCommitFailsAndNamesTheProblem() = runBlocking {
        val result = withTimeout(refusalWithinMillis) {
            runCapacity(
                config(
                    Scenario.Merge,
                    directory("commit").resolve("library.db"),
                    mergeAnswer = { phase -> if (phase == MergePhase.Commit) MIB_BYTES else null },
                ),
                DesktopProbe(),
                documents,
                localChapters,
            )
        }
        assertEquals(CapacityResult.OUTCOME_FAILED, result.outcome, result.reason)
        assertTrue(result.mergeUsage.any { it.phase == MergePhase.Commit.name })
        assertFalse(result.passed)
        assertTrue(result.reason.orEmpty().contains("NoRoomToImport"), result.reason)
        assertEquals(true, result.checks["noWrite"])
        assertEquals(true, result.checks["noRefusalReceipt"])
        assertEquals(null, result.timings[TimingNames.ImportWrite])
    }

    @Test
    fun aPreviewRefusalAtCommitDoesNotReuseTheEarlierImport() = runBlocking {
        val cfg = config(Scenario.Merge, directory("preview-at-commit").resolve("library.db")) { phase ->
            if (phase == MergePhase.Commit) throw PreviewRefusal(PreviewProblem.NotEnoughMemory)
            null
        }
        val result = runCapacity(cfg, DesktopProbe(), documents, localChapters)
        assertTrue(result.mergeUsage.any { it.phase == MergePhase.Commit.name })
        assertEquals(CapacityResult.OUTCOME_FAILED, result.outcome, result.reason)
        assertFalse(result.passed)
        assertTrue(result.reason.orEmpty().contains("NotEnoughMemory"), result.reason)
        assertEquals(true, result.checks["refused"])
        assertEquals(true, result.checks["noWrite"])
        assertEquals(true, result.checks["noRefusalReceipt"])
        assertEquals(null, result.timings[TimingNames.ImportWrite])
    }

    private fun imported(isMerge: Boolean) =
        RestoreStatus.Imported(Instant.fromEpochMilliseconds(0), emptySet(), emptyMap(), discrepancy = false, isMerge = isMerge)

    private fun comparison(problem: MergeProblem? = null) = MergeFrame(
        collections = null, sources = emptyList(), unlistedSources = 0, answers = MergeAnswers(),
        stage = MergeStage.Compared, problem = problem, choices = MergeChoices(emptySet()),
        preview = null, chapters = null, step = MergeStep.Choosing, isComplete = true,
    )

    @Test
    fun aListingRestartAndAnEarlierReceiptCannotFinishAMerge() {
        val prior = imported(isMerge = true)
        val current = imported(isMerge = true)
        val reading = RestoreFrame(BackupState.Working(PreviewStep.Reading))
        assertFalse(reading.endsMerge(prior, prior))
        assertFalse(reading.endsMerge(current, prior))
        val idle = RestoreFrame()
        assertFalse(idle.endsMerge(prior, prior))
        assertFalse(idle.endsMerge(RestoreStatus.Finishing, prior))
        assertTrue(idle.endsMerge(current, prior))
    }

    @Test
    fun aMergeStillOnScreenCannotFinishWithANewReceipt() {
        val prior = imported(isMerge = false)
        val current = imported(isMerge = true)
        val active = comparison()
        assertFalse(RestoreFrame(BackupState.Merging, merge = active).endsMerge(current, prior))
        assertFalse(RestoreFrame(merge = active).endsMerge(current, prior))
    }

    @Test
    fun aRefusalEndsTheWaitEvenWhenTheStatusHasNotChanged() {
        val prior = imported(isMerge = false)
        val refused = RestoreFrame(BackupState.Idle(PreviewProblem.NotEnoughMemory), RestoreStep.Refused)
        val problem = RestoreFrame(BackupState.Merging, merge = comparison(MergeProblem.NoRoomToImport))
        assertTrue(refused.endsMerge(prior, prior))
        assertTrue(problem.endsMerge(prior, prior))
    }

    @Test
    fun anIdleFrameRequiresANewFinalMergeStatus() {
        val idle = RestoreFrame()
        val prior = imported(isMerge = false)
        assertFalse(idle.endsMerge(prior, prior))
        assertFalse(idle.endsMerge(RestoreStatus.Loading, prior))
        assertFalse(idle.endsMerge(RestoreStatus.Empty, prior))
        assertTrue(idle.endsMerge(RestoreStatus.Unavailable, prior))
        assertFalse(idle.endsMerge(imported(isMerge = false), prior))
        assertTrue(idle.endsMerge(RestoreStatus.NotMerged(MergeRefusal.Stale), prior))
        assertTrue(idle.endsMerge(RestoreStatus.NotApplied, prior))
        assertTrue(idle.endsMerge(RestoreStatus.Unknown, prior))
        assertTrue(idle.endsMerge(RestoreStatus.Conflict, prior))
    }

    @Test
    fun aStalledCommitReportsTheStepThatTimedOut() = runBlocking {
        val cfg = config(Scenario.Merge, directory("stalled-commit").resolve("library.db")) { phase ->
            if (phase == MergePhase.Commit) awaitCancellation()
            null
        }
        val result = withTimeout(refusalWithinMillis) {
            runCapacity(cfg.copy(timeoutMillis = 2_000), DesktopProbe(), documents, localChapters)
        }
        assertTrue(result.mergeUsage.any { it.phase == MergePhase.Commit.name })
        assertEquals(CapacityResult.OUTCOME_FAILED, result.outcome, result.reason)
        assertFalse(result.passed)
        assertEquals("the merge ended with problem null at step Preparing", result.reason)
        assertEquals(null, result.timings[TimingNames.ImportWrite])
    }

    @Test
    fun aComparisonAnsweredPastItsShareFailsAndNamesTheRefusal() = runBlocking {
        // An answer the share cannot hold is refused by the library, and a merge on its own share has no refusal to expect.
        val budget = productionAvailableBytes(128)
        val shares = BackupShares.within(budget, merging = true)
        val result = withTimeout(refusalWithinMillis) {
            runCapacity(
                config(Scenario.Merge, directory("past").resolve("library.db"), available = budget, mergeAnswer = { shares.mergeBytes + 1 }),
                DesktopProbe(),
                documents,
                localChapters,
            )
        }
        println(result.toJsonLine())
        assertEquals(CapacityResult.OUTCOME_FAILED, result.outcome, "${result.reason}; checks ${result.checks}")
        assertFalse(result.passed, "a comparison answered past its share passed")
        assertTrue(result.reason.orEmpty().contains("NotEnoughMemory"), "the reason does not name the refusal: ${result.reason}")
        assertEquals(true, result.checks["noWrite"], "a refused comparison wrote something")
    }

    @Test
    fun aMergeWhosePreviewIsTooLargeRecordsTheRefusalInsteadOfWaiting() = runBlocking {
        // The budget fits the earlier tenth of the library but not the file that merges the rest.
        val result = withTimeout(120_000) {
            runCapacity(
                config(Scenario.Merge, directory("toolarge").resolve("library.db"), chapters = 40_000, available = 80L shl 20),
                DesktopProbe(),
                documents,
                localChapters,
            )
        }
        assertReported(result)
        assertEquals("refusedByPreviewLimits", result.outcome)
        assertEquals(true, result.checks["noWrite"], "a refused merge wrote something")
        assertEquals(null, result.timings[TimingNames.ImportWrite], "A refused merge timed a write")
    }

    @Test
    fun aRollbackWhosePreviewIsTooLargeRecordsTheRefusalInsteadOfAFailedRollback() = runBlocking {
        val result = withTimeout(120_000) {
            runCapacity(
                config(Scenario.Rollback, directory("rollbacklarge").resolve("library.db"), chapters = 40_000, available = 48L shl 20),
                DesktopProbe(),
                documents,
                localChapters,
            )
        }
        assertReported(result)
        assertEquals("refusedByPreviewLimits", result.outcome)
        assertEquals(true, result.checks["noWrite"], "a refused rollback wrote something")
    }

    @Test
    fun aBackgroundMergeComparisonReportsOutOfMemoryBeforeTheRunLimit() = runBlocking {
        val cfg = config(Scenario.Merge, directory("comparison-oom").resolve("library.db"), heapClassMiB = heapMiB - 1) { phase ->
            if (phase == MergePhase.Compare) throw OutOfMemoryError("scripted allocation failure")
            null
        }
        val heldAtFailure = AtomicLong(-1)
        val result = withTimeout(cfg.timeoutMillis / 4) {
            runCapacity(cfg, DesktopProbe(), documents, localChapters, onWorkerOutOfMemory = heldAtFailure::set)
        }
        assertTrue(result.mergeUsage.any { it.phase == MergePhase.Compare.name })
        assertEquals(MIB_BYTES, result.ballastBytes)
        assertEquals(0L, heldAtFailure.get(), "the worker still held ballast when it reported the failure")
        assertEquals(CapacityResult.OUTCOME_OUT_OF_MEMORY, result.outcome, result.reason)
        assertFalse(result.passed)
        assertFalse(Files.exists(cfg.workDir), "the failed run left its working directory behind")
    }

    @Test
    fun aMergeThatRunsOutOfMemoryDoesNotPass() = runBlocking {
        val cfg = config(Scenario.Merge, directory("oom").resolve("library.db"))
        val result = runCapacity(
            cfg,
            DesktopProbe(),
            documents,
            LocalChapterFolder { throw OutOfMemoryError("scripted allocation failure") },
        )
        assertEquals(CapacityResult.OUTCOME_OUT_OF_MEMORY, result.outcome, "${result.reason}; checks ${result.checks}")
        assertFalse(result.passed, "a run that ran out of memory passed")
        assertEquals(true, result.checks["earlier"], "the merge did not reach its local chapter setup")
        assertFalse(Files.exists(cfg.workDir), "the failed run left its working directory behind")
    }

    @Test
    fun aRunTakesTheHeapAboveItsClassForItsWholeLength() = runBlocking {
        val classMiB = heapMiB * 3 / 4
        val result = runCapacity(
            config(Scenario.Restore, directory("ballast").resolve("library.db"), heapClassMiB = classMiB),
            DesktopProbe(),
            documents,
        )
        assertReported(result, TimingNames.ImportWrite)
        assertTrue(result.ballastBytes > 0, "The run took no ballast although its class is ${classMiB} MiB")
        assertEquals(classMiB, result.heapClassMiB)
        val peak = result.memory.getValue("all")
        assertEquals(result.ballastBytes, peak.ballastBytes)
        assertTrue(peak.javaBytes >= result.ballastBytes, "The ballast is not in the peak")
    }

    @Test
    fun aFullDatabaseRollsBackAndTheSameBackupThenApplies() = runBlocking {
        val result = runCapacity(config(Scenario.Rollback, directory("rollback").resolve("library.db")), DesktopProbe(), documents)
        assertReported(result, TimingNames.ImportWrite, TimingNames.Reopen, TimingNames.Integrity)
        assertEquals("notApplied", result.outcome)
    }

    @Test
    fun aLibraryWithoutCapacityRefusesBeforeAnyWrite() = runBlocking {
        val result = runCapacity(config(Scenario.NoCapacity, directory("nocapacity").resolve("library.db")), DesktopProbe(), documents)
        assertReported(result, TimingNames.Reopen)
        assertEquals("refused", result.outcome)
        assertEquals(true, result.checks["declinedEveryAsk"], "the capacity did not decline every ask")
    }

    @Test
    fun oneChapterPastTheCapIsRefusedBeforeAnyWrite() = runBlocking {
        val result = runCapacity(
            config(Scenario.OverCap, directory("overcap").resolve("library.db"), chapters = 1_001, capChapters = 1_000),
            DesktopProbe(),
            documents,
        )
        assertReported(result, TimingNames.Reopen)
        assertEquals("refused", result.outcome)
        assertEquals(true, result.checks["declinedPastCap"], "no ask saw the cap, so nothing refused the file")
        assertEquals(null, result.timings[TimingNames.ImportWrite])
    }

    @Test
    fun aRefusalOfAnotherProblemThanTheScenarioExpectsFailsTheRun() = runBlocking {
        // The preview refuses the file for a reason of its own, so no capacity was asked and the refusal the
        // scenario expects never happened. That failure is what the run keeps, and not the refusal it wanted.
        val result = runCapacity(
            config(Scenario.NoCapacity, directory("unavailable").resolve("library.db")),
            DesktopProbe(),
            documents,
            pick = BackupPicker { throw IOException("the file could not be opened") },
        )
        assertFalse(result.passed, "a refusal of an unexpected problem passed: ${result.reason}")
        assertEquals("failed", result.outcome, "the run replaced what the refusal recorded")
        assertTrue(result.reason.orEmpty().contains("Unavailable"), "the reason does not name the problem: ${result.reason}")
        assertEquals(false, result.checks["declinedEveryAsk"], "the capacity was never asked, and the run says it was")
        assertEquals(true, result.checks["noWrite"], "the refused run wrote something")
    }

    @Test
    fun aRefusalBeforeTheCapacitySawTheCapFailsTheRun() = runBlocking {
        // The preview reserves more than this budget holds, so it refuses the file before the capacity is asked
        // and before any usage can be seen past the cap. That is not the refusal the scenario is measuring.
        val result = runCapacity(
            config(
                Scenario.OverCap,
                directory("overcapsmall").resolve("library.db"),
                chapters = 1_001,
                capChapters = 1_000,
                available = 1L shl 20,
            ),
            DesktopProbe(),
            documents,
        )
        assertFalse(result.passed, "a refusal that no capacity gave passed: ${result.reason}")
        assertEquals("failed", result.outcome, "the run replaced what the refusal recorded")
        assertEquals(false, result.checks["declinedPastCap"], "no ask saw past the cap, and the run says one did")
        assertEquals(true, result.checks["noWrite"], "the refused run wrote something")
    }

    /** The keys of the outermost object of [json], so that a key nested deeper doesn't count. */
    private fun topLevelKeys(json: String): Set<String> {
        val keys = HashSet<String>()
        var depth = 0
        var i = 0
        while (i < json.length) {
            when (json[i]) {
                '{', '[' -> depth++
                '}', ']' -> depth--
                '"' -> {
                    val start = i + 1
                    i = start
                    while (json[i] != '"') i += if (json[i] == '\\') 2 else 1
                    var next = i + 1
                    while (next < json.length && json[next].isWhitespace()) next++
                    if (depth == 1 && next < json.length && json[next] == ':') keys += json.substring(start, i)
                }
            }
            i++
        }
        return keys
    }
}
