package app.renkan.capacity

import app.renkan.backup.BackupShares
import app.renkan.backup.MergePhase
import app.renkan.library.access.PathDocuments
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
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
        mergeAnswer: ((MergePhase) -> Long?)? = null,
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
    fun aFreshRestoreReportsItsWriteItsListingsAndItsRescan() = runBlocking {
        val database = directory("restore").resolve("library.db")
        val result = runCapacity(config(Scenario.Restore, database), DesktopProbe(), documents)
        assertReported(
            result,
            TimingNames.ImportWrite, TimingNames.CompetingSave, TimingNames.PostCommitPublication, TimingNames.FirstListing,
            TimingNames.BookmarkRelist, TimingNames.Rescan, TimingNames.Reopen, TimingNames.Integrity, TimingNames.ForeignKeys,
        )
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
        assertTrue(result.timings.getValue(TimingNames.PostCommitPublication) > 0, "the listing waited for nothing")
        assertTrue(!result.toJsonLine().contains(database.parent.toString()), "The result names a path")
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
            TimingNames.ImportWrite, TimingNames.FirstListing, TimingNames.MixedRescan, TimingNames.ControlRescan,
            TimingNames.ControlSetup, TimingNames.LocalChapters, TimingNames.Reopen, TimingNames.Integrity,
        )
        assertEquals("merged", result.outcome)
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
