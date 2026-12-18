package app.renkan.capacity

import app.renkan.backup.PreviewLimits
import app.renkan.library.access.PathDocuments
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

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
    )

    private fun directory(name: String): Path = Files.createTempDirectory("capacity-$name").also { it.createDirectories() }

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
        assertTrue(result.initialDbBytes >= 0 && result.freeBytesDb >= 0 && result.freeBytesStaging >= 0)
        val line = result.toJsonLine()
        for (key in listOf(
            "platform", "heapClassMiB", "maxMemory", "productionAvailableBytes", "availableBytes", "mergeAllowanceBytes",
            "admissibleUnderCurrentAccounting", "ballastBytes", "memoryClassMiB", "largeMemoryClassMiB", "scenario", "shape",
            "chapters", "seed", "run", "outcome", "passed", "reason", "timings", "memory", "disk", "initialDbBytes",
            "freeBytesDb", "freeBytesStaging", "diskGate", "restoreUsage", "mergeUsage", "expected", "found", "checks",
        )) {
            assertTrue(line.contains("\"$key\""), "${result.scenario} has no $key in $line")
        }
    }

    @Test
    fun aFreshRestoreReportsItsWriteItsListingsAndItsRescan() = runBlocking {
        val database = directory("restore").resolve("library.db")
        val result = runCapacity(config(Scenario.Restore, database), DesktopProbe(), documents)
        assertReported(
            result,
            TimingNames.ImportWrite, TimingNames.CompetingSave, TimingNames.CompetingListing, TimingNames.FirstListing,
            TimingNames.BookmarkRelist, TimingNames.Rescan, TimingNames.Reopen, TimingNames.Integrity, TimingNames.ForeignKeys,
        )
        assertEquals("imported", result.outcome)
        assertEquals(expectedCounts(CapacitySpec(Shape.Uniform, 1_000, 11)), result.expected)
        assertEquals(result.expected, result.found)
        assertEquals(10, result.found.searches)
        assertTrue(!result.toJsonLine().contains(database.parent.toString()), "The result names a path")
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
            TimingNames.LocalChapters, TimingNames.Reopen, TimingNames.Integrity,
        )
        assertEquals("merged", result.outcome)
        assertEquals(100, result.found.localChapters)
        assertEquals(20, result.found.searches)
        assertEquals(result.expected, result.found)
    }

    @Test
    fun aMeasuredMergeRecordsWhatThePreviewLeftIt() = runBlocking {
        // On a phone-sized class the preview reserves all of the production budget, and the measured merge still runs.
        val result = runCapacity(
            config(Scenario.MergeMeasured, directory("measured").resolve("library.db"), available = 112L shl 20),
            DesktopProbe(),
            documents,
            localChapters,
        )
        assertReported(result)
        assertTrue(!result.admissibleUnderCurrentAccounting, "A measured merge claims production accounting admits it")
        assertEquals(112L shl 20, result.productionAvailableBytes)
        assertEquals(DEFAULT_MERGE_ALLOWANCE_BYTES, result.mergeAllowanceBytes)
        assertEquals(
            PreviewLimits.within(Long.MAX_VALUE).reservedBytes + 2 * DEFAULT_MERGE_ALLOWANCE_BYTES,
            result.availableBytes,
            "A measured merge was given no allowance beside the preview",
        )
        assertEquals("merged", result.outcome, "${result.reason}; checks ${result.checks}")
        assertEquals(result.expected, result.found)
    }

    @Test
    fun aMergeWithNothingBesideThePreviewRecordsThatItWasRefused() = runBlocking {
        // At the production ratio on a small class, the preview reserves the whole budget of the run.
        val result = runCapacity(
            config(Scenario.Merge, directory("noroom").resolve("library.db"), available = 128L shl 20),
            DesktopProbe(),
            documents,
            localChapters,
        )
        assertReported(result)
        assertEquals("refusedNoMergeRoom", result.outcome)
        assertEquals(null, result.timings[TimingNames.MixedRescan], "A refused merge rescanned")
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
        assertEquals(null, result.timings[TimingNames.ImportWrite])
    }
}
