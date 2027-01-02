package app.renkan.capacity

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import app.renkan.backup.BackupShares
import app.renkan.backup.BackupState
import app.renkan.backup.MergeAnswers
import app.renkan.backup.MergeCapacity
import app.renkan.backup.MergeEdit
import app.renkan.backup.MergeFrame
import app.renkan.backup.MergePhase
import app.renkan.backup.MergePolicy
import app.renkan.backup.MergeProblem
import app.renkan.backup.MergeStage
import app.renkan.backup.MergeStep
import app.renkan.backup.MergeTarget
import app.renkan.backup.MergeUsage
import app.renkan.backup.PickedBackup
import app.renkan.backup.PreviewGroup
import app.renkan.backup.PreviewLimits
import app.renkan.backup.PreviewProblem
import app.renkan.backup.RestoreCapacity
import app.renkan.backup.RestoreController
import app.renkan.backup.RestoreFrame
import app.renkan.backup.RestoreSpace
import app.renkan.backup.RestoreStatus
import app.renkan.backup.RestoreStep
import app.renkan.backup.RestoreTarget
import app.renkan.backup.RestoreUsage
import app.renkan.backup.RestoreWindow
import app.renkan.catalog.PackageFormat
import app.renkan.library.LibraryController
import app.renkan.library.LibraryState
import app.renkan.library.access.ChapterPicker
import app.renkan.library.access.GrantStore
import app.renkan.library.access.LocalDocument
import app.renkan.library.access.LocalDocuments
import app.renkan.library.index.LocalChapterIndexer
import app.renkan.library.storage.ChapterId
import app.renkan.library.storage.LibraryDatabase
import app.renkan.library.storage.LibraryStaleStateException
import app.renkan.library.storage.ManifestRevisionId
import app.renkan.library.storage.MergeLimits
import app.renkan.library.storage.PageAnchor
import app.renkan.library.storage.PageId
import app.renkan.library.storage.ReadingDirection
import app.renkan.library.storage.ReadingMode
import app.renkan.library.storage.ReadingPosition
import app.renkan.library.storage.ReadingPositionUpdate
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/** The work a capacity run does, which decides what it measures and which refusal it expects. */
internal enum class Scenario {
    Restore,
    Merge,
    Rollback,
    NoCapacity,
    OverCap,
    Cold,
}

/** Names a folder that the run filled with chapter files, as the platform names a document. */
fun interface LocalChapterFolder {
    suspend fun document(folder: Path): LocalDocument?
}

/**
 * Opens the file that an import reads. A check substitutes one that fails, to see how a refusal it did not
 * expect is recorded, and every run otherwise reads the file the run wrote.
 */
fun interface BackupPicker {
    fun pick(file: Path): PickedBackup
}

/** What one run measures, where it keeps its library, and how long it may take. */
internal data class CapacityConfig(
    val scenario: Scenario,
    val shape: Shape,
    val chapters: Int,
    val seed: Long,
    val run: Int,
    val heapClassMiB: Long,
    /** The heap the app would have for a library on this class, which is what the shares are taken from. */
    val productionAvailableBytes: Long,
    val databasePath: Path,
    val workDir: Path,
    /** What the run models as the most chapters its library admits, or null for no cap. */
    val capChapters: Int? = null,
    val localChapterCount: Int = 100,
    val sqliteExtension: String? = null,
    val timeoutMillis: Long = 60_000L + chapters * 3L,
    /**
     * What the merge capacity answers a phase, or null for the least that a comparison's limits allow. A check
     * scripts it to see how the library records a refusal, and how it admits what its share holds.
     */
    val mergeAnswer: (suspend (MergePhase) -> Long?)? = null,
) {
    init {
        require(sqliteExtension == null || scenario == Scenario.Restore || scenario == Scenario.Merge)
    }

    val spec: CapacitySpec get() = CapacitySpec(shape, chapters, seed)

    /** What the controller is given, which is exactly what the app would have for a library on this class. */
    val availableBytes: Long get() = productionAvailableBytes

    /** Whether this run offers a merge at all, which is what splits the budget in two. */
    val merging: Boolean get() = scenario == Scenario.Merge

    val shares: BackupShares get() = BackupShares.within(availableBytes, merging)
}

/** What the app has for a library on a heap of [heapClassMiB], which a preview reserves all of on a small one. */
internal fun productionAvailableBytes(heapClassMiB: Long): Long = heapClassMiB * MIB_BYTES * AVAILABLE_SHARE / HEAP_SHARE

/** [prior] is the receipt of the earlier import. */
internal fun RestoreFrame.endsMerge(status: RestoreStatus, prior: RestoreStatus.Imported): Boolean {
    if (step == RestoreStep.Refused || merge?.problem != null) return true
    if (state !is BackupState.Idle || merge != null || status === prior) return false
    return when (status) {
        is RestoreStatus.Imported -> status.isMerge
        is RestoreStatus.NotMerged, RestoreStatus.NotApplied, RestoreStatus.Unknown, RestoreStatus.Conflict, RestoreStatus.Unavailable -> true
        RestoreStatus.Loading, RestoreStatus.Empty, RestoreStatus.Finishing -> false
    }
}

/**
 * Runs the scenario of [config] on [documents], sampling [probe] throughout, and returns what it measured. It
 * cleans up after itself, also when the scenario fails or runs out of time.
 */
internal suspend fun runCapacity(
    config: CapacityConfig,
    probe: Probe,
    documents: LocalDocuments,
    localChapters: LocalChapterFolder = LocalChapterFolder { null },
    pick: BackupPicker = BackupPicker(::filePick),
    onWorkerOutOfMemory: ((heldBallastBytes: Long) -> Unit)? = null,
): CapacityResult {
    val report = CapacityReport(config, probe)
    val staging = config.workDir.resolve(STAGING)
    val sampler = Sampler(probe, config.databasePath, staging)
    var ballast: Ballast? = null
    var samplingStarted = false
    try {
        Files.createDirectories(config.workDir)
        val backups = backupsFor(config)
        System.gc()
        report.freeBytesDb = usableSpace(config.databasePath.toAbsolutePath().parent)
        report.freeBytesStaging = usableSpace(config.workDir)
        ballast = Ballast(maxOf(0L, Runtime.getRuntime().maxMemory() - config.heapClassMiB * MIB_BYTES))
        report.ballastBytes = ballast.bytes
        samplingStarted = true
        sampler.holds(ballast.bytes)
        sampler.start()
        withTimeout(config.timeoutMillis + BACKSTOP_MILLIS) {
            val workerFailure = Job(coroutineContext.job)
            val handler = CoroutineExceptionHandler { _, cause ->
                if (cause is OutOfMemoryError) {
                    ballast.drop()
                    onWorkerOutOfMemory?.invoke(ballast.heldBytes)
                }
                workerFailure.completeExceptionally(cause)
            }
            val workers = CoroutineScope(SupervisorJob() + Dispatchers.Default + handler)
            try {
                CapacityRun(config, report, sampler, documents, localChapters, pick, backups, workers).measure()
            } finally {
                workerFailure.complete()
                workers.cancel()
            }
        }
    } catch (timedOut: TimeoutCancellationException) {
        report.fail(CapacityResult.OUTCOME_TIMED_OUT, "it took longer than its limit")
    } catch (_: CloseTimedOut) {
        report.fail(CapacityResult.OUTCOME_TIMED_OUT, "the library didn't close before it was opened again")
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: OutOfMemoryError) {
        // The class is too small for the work, which is a result of the run and not a reason to lose it.
        ballast?.drop()
        report.fail(CapacityResult.OUTCOME_OUT_OF_MEMORY, "the heap ran out")
    } catch (failure: Throwable) {
        report.fail(CapacityResult.OUTCOME_FAILED, failure::class.simpleName ?: "it failed")
    } finally {
        if (samplingStarted) sampler.stop()
        ballast?.drop()
        config.workDir.toFile().deleteRecursively()
    }
    return report.build(sampler)
}

/** Writes the backups that the scenario of [config] reads, and returns them by the name it asks for them. */
private fun backupsFor(config: CapacityConfig): Map<String, Path> = when (config.scenario) {
    Scenario.Cold -> emptyMap()
    Scenario.Merge -> {
        val priorSpec = CapacitySpec(config.shape, maxOf(1, config.chapters / 10), config.seed + 1)
        mapOf(BACKUP to writeBackup(config, config.spec, BACKUP), PRIOR to writeBackup(config, priorSpec, PRIOR))
    }
    Scenario.Restore, Scenario.Rollback, Scenario.NoCapacity, Scenario.OverCap ->
        mapOf(BACKUP to writeBackup(config, config.spec, BACKUP))
}

/** Writes the whole backup of [spec] beside the run's library, and returns the file. */
private fun writeBackup(config: CapacityConfig, spec: CapacitySpec, name: String): Path {
    val file = config.workDir.resolve(name)
    Files.newOutputStream(file).use { out -> writeCapacityBackup(spec, out) }
    return file
}

/** The file as the picker hands it over, which reads it whole and states its size. */
private fun filePick(file: Path) = object : PickedBackup {
    override suspend fun <T> read(block: suspend (InputStream, Long?) -> T): T =
        Files.newInputStream(file).use { stream -> block(stream, Files.size(file)) }
}

private const val STAGING = "staging"
private const val LOCAL = "local"
private const val BACKUP = "backup.gz"
private const val PRIOR = "prior.gz"
private const val COMPETING = "Competing"

/** A place in a chapter no library holds, which a reader's save in a fresh restore's empty library finds. */
private val NO_PLACE = ReadingPositionUpdate(
    ChapterId("capacity-no-chapter"),
    0,
    ManifestRevisionId("capacity-no-revision"),
    ReadingPosition(PageAnchor(PageId("capacity-no-page"), 0.0), ReadingMode.SinglePage, ReadingDirection.RightToLeft),
)

/** Bytes in one MiB, which every figure of a result is stated in. */
internal const val MIB_BYTES = 1024L * 1024

/** What the app may grow to with a library, against the heap it may grow to; the ratio a preview reserves at. */
private const val AVAILABLE_SHARE = 112L
private const val HEAP_SHARE = 192L

/** The revision that the first selection of a file's saved searches gives it. */
private const val SEARCHES_REVISION = 1L

/**
 * What a run models as the most chapters its library admits. An over-cap run passes it by one, which the
 * capacity has to refuse before anything is written.
 */
internal const val CAPACITY_CHAPTER_CAP = 1_000

/** How long past its own limit a run may take before it is stopped, so that its own reason is kept. */
private const val BACKSTOP_MILLIS = 30_000L

/** How long the end of a library or a restore may take before the run leaves it. */
private const val END_MILLIS = 15_000L

/** Everything one run reports, filled in as it goes. */
/** The library didn't close in time, so it can't be opened again in the same run. */
private class CloseTimedOut : Exception()

private class CapacityReport(val config: CapacityConfig, private val probe: Probe) {
    val platform = probe.platform
    val profile = config.sqliteExtension?.let { SqliteProfile() }
    val timings = LinkedHashMap<String, Long>()
    val restoreUsage = ArrayList<RestoreUsageRow>()
    val mergeUsage = ArrayList<MergeUsageRow>()
    val checks = LinkedHashMap<String, Boolean>()
    val acceptable = LinkedHashSet<String>()

    /** The most each controller of the run reserved for a merge at once, read when the result is built. */
    val mergePeaks = ArrayList<() -> Long>()
    var expected = ExpectedCounts()
    var found = ExpectedCounts()
    var outcome = CapacityResult.OUTCOME_FAILED
    var reason: String? = "it did not finish"
    var freeBytesDb = 0L
    var freeBytesStaging = 0L
    var ballastBytes = 0L

    private val started = System.nanoTime()

    fun at(): Long = (System.nanoTime() - started) / 1_000_000

    fun check(name: String, holds: Boolean) {
        checks[name] = holds
    }

    fun fail(outcome: String, reason: String) {
        this.outcome = outcome
        this.reason = reason
    }

    fun build(sampler: Sampler): CapacityResult {
        if (outcome == CapacityResult.OUTCOME_IMPORTED || outcome == CapacityResult.OUTCOME_MERGED) {
            checks["counts"] = expected == found
            if (profile != null) checks["sqliteProfile"] = profile.complete
        }
        val failing = checks.filterValues { !it }.keys.toList()
        val passed = outcome in acceptable && failing.isEmpty()
        return CapacityResult(
            platform = platform,
            heapClassMiB = config.heapClassMiB,
            maxMemory = Runtime.getRuntime().maxMemory(),
            productionAvailableBytes = config.productionAvailableBytes,
            availableBytes = config.availableBytes,
            previewShareBytes = config.shares.previewBytes,
            mergeShareBytes = config.shares.mergeBytes,
            mergeReservedPeakBytes = mergePeaks.maxOfOrNull { it() } ?: 0L,
            ballastBytes = ballastBytes,
            memoryClassMiB = probe.memoryClasses.memoryClassMiB,
            largeMemoryClassMiB = probe.memoryClasses.largeMemoryClassMiB,
            scenario = config.scenario.name.lowercase(),
            shape = config.shape.name.lowercase(),
            chapters = config.chapters,
            seed = config.seed,
            run = config.run,
            outcome = outcome,
            passed = passed,
            reason = when {
                passed -> null
                outcome !in acceptable -> reason
                else -> "it failed: " + failing.joinToString(",")
            },
            timings = timings.toMap(),
            sqliteProfile = profile,
            memory = sampler.peaks(),
            disk = sampler.disk(),
            freeBytesDb = freeBytesDb,
            freeBytesStaging = freeBytesStaging,
            expected = expected,
            found = found,
            restoreUsage = restoreUsage.toList(),
            mergeUsage = mergeUsage.toList(),
            checks = checks.toMap(),
        )
    }
}

private object NoGrantsKept : GrantStore {
    override fun held(): Set<String> = emptySet()

    override fun release(grant: String) = Unit
}

/** Chooses the folder the run filled, and no archive. */
private class FolderPicker : ChapterPicker {
    @Volatile
    var folder: LocalDocument? = null

    override suspend fun pickArchive(): LocalDocument? = null

    override suspend fun pickFolder(): LocalDocument? = folder
}

private class CapacityRun(
    private val config: CapacityConfig,
    private val report: CapacityReport,
    private val sampler: Sampler,
    private val documents: LocalDocuments,
    private val localChapters: LocalChapterFolder,
    /** How the run opens the file it reads, which a check may make fail. */
    private val pick: BackupPicker,
    /** The backups the scenario reads, written before anything was measured. */
    private val backups: Map<String, Path>,
    private val scope: CoroutineScope,
) {
    private val driver = TimingDriver(config.sqliteExtension)
    private val picker = FolderPicker()
    private val staging = config.workDir.resolve(STAGING)
    private val saving = CompletableDeferred<Long>()
    private val listing = CompletableDeferred<Long>()
    private var library: LibraryController? = null
    private var controller: RestoreController? = null
    private var capacity: RecordingCapacity? = null
    private var mergeCapacity: RecordingMergeCapacity? = null

    /** Whether the preview refused the file, which is recorded with its own reason by then. */
    private var refusedByPreview = false

    /** When the save and the listing asked for during the import's write were issued, on the writing thread. */
    @Volatile
    private var saveStartedNanos = 0L

    @Volatile
    private var listingStartedNanos = 0L

    /** How long the reading-place save asked for during the write took, and whether it stored the place. */
    private val placeSaved = CompletableDeferred<Pair<Long, Boolean?>>()

    @Volatile
    private var placeStartedNanos = 0L

    suspend fun measure() {
        report.acceptable += when (config.scenario) {
            Scenario.Restore, Scenario.Cold -> setOf(CapacityResult.OUTCOME_IMPORTED)
            Scenario.Merge -> setOf(CapacityResult.OUTCOME_MERGED)
            Scenario.Rollback -> setOf(CapacityResult.OUTCOME_NOT_APPLIED)
            Scenario.NoCapacity, Scenario.OverCap -> setOf(CapacityResult.OUTCOME_REFUSED)
        }
        try {
            Files.createDirectories(staging)
            when (config.scenario) {
                Scenario.Restore -> restore()
                Scenario.Cold -> cold()
                Scenario.Merge -> merge()
                Scenario.Rollback -> rollback()
                Scenario.NoCapacity -> refuse(deny = true)
                Scenario.OverCap -> refuse(deny = false)
            }
        } finally {
            withContext(NonCancellable) { close() }
        }
    }

    private suspend fun restore() {
        val library = open()
        val controller = restoreController(library)
        report.expected = expectedCounts(config.spec)
        awaitReady(library, controller)
        sampler.at("listing")
        val imported = import(library, controller, competing = true, searches = report.expected.searches > 0)
        if (imported !is RestoreStatus.Imported) return refused(imported)
        report.outcome = CapacityResult.OUTCOME_IMPORTED
        report.check("importWrite", driver.writeCount == 1)
        // The file's history is compared by the counts of the stored library, and its receipt separately.
        report.check("historyReceipts", receiptsHistory() == report.expected.history.toLong())
        report.check("searches", receiptsSearches() == report.expected.searches.toLong())
        report.timings[TimingNames.ImportWrite] = driver.writeMillis ?: 0L
        bookmarkRelist(library)
        rescan(library, TimingNames.Rescan)
        reopen(library, report.expected)
        report.found = rawCounts()
        report.check("applicable", report.found.titles != 0 && report.found.chapters != 0)
        report.timings[TimingNames.Integrity] = timed { check("integrity", integrity()) }
        report.timings[TimingNames.ForeignKeys] = timed { check("foreignKeys", foreignKeys()) }
    }

    private suspend fun cold() {
        report.expected = expectedCounts(config.spec)
        val library = open()
        sampler.at("reopen")
        val started = System.nanoTime()
        library.state.first { it.loaded && it.categoriesCurrent }
        report.timings[TimingNames.Reopen] = (System.nanoTime() - started) / 1_000_000
        report.check("shown", shows(library.state.value, report.expected))
        withContext(NonCancellable) { withTimeoutOrNull(END_MILLIS) { runCatching { library.close() } } }
        this.library = null
        report.found = rawCounts()
        report.timings[TimingNames.ForeignKeys] = timed { check("foreignKeys", foreignKeys()) }
        report.timings[TimingNames.Integrity] = timed { check("integrity", integrity()) }
        report.outcome = CapacityResult.OUTCOME_IMPORTED
    }

    private suspend fun merge() {
        val measured = backups.getValue(BACKUP)
        val priorSpec = CapacitySpec(config.shape, maxOf(1, config.chapters / 10), config.seed + 1)
        val first = open()
        val firstController = restoreController(first)
        val earlier = expectedCounts(priorSpec)
        val later = expectedCounts(config.spec)
        report.expected = ExpectedCounts(
            // The folder of local chapters is a title of its own.
            titles = earlier.titles + later.titles + 1,
            chapters = earlier.chapters + later.chapters + config.localChapterCount,
            history = earlier.history + later.history,
            categories = earlier.categories,
            assignments = earlier.assignments + later.assignments,
            searches = earlier.searches + later.searches,
            localChapters = config.localChapterCount,
        )
        awaitReady(first, firstController)
        sampler.at("listing")
        val imported = import(first, firstController, name = PRIOR, expected = earlier, searches = earlier.searches > 0)
        report.check("earlier", imported is RestoreStatus.Imported)
        if (imported !is RestoreStatus.Imported) return refused(imported)
        report.check("earlierReceipts", receipts() == 1L)
        report.check("earlierSearches", receiptsSearches() == earlier.searches.toLong())
        val library = checkNotNull(library)
        val controller = checkNotNull(controller)
        report.timings[TimingNames.LocalChapters] = timed { check("localChapters", bindLocal(library)) }
        sampler.at("merging")
        // Whether a comparison has room beside the preview is the library's answer and not the run's, so the
        // window is compared and a refusal is recorded as the library names it, with nothing written.
        val merged = mergeImport(library, controller, measured, searches = later.searches > 0, priorReceipts = receipts())
        if (merged !is RestoreStatus.Imported) return
        report.outcome = CapacityResult.OUTCOME_MERGED
        report.check("merged", true)
        report.check("searches", receiptsSearches() == report.expected.searches.toLong())
        report.timings[TimingNames.ImportWrite] = driver.writeMillis ?: 0L
        rescan(library, TimingNames.MixedRescan)
        // The control's setup is reported apart, so that the rescan alone is what its gate reads.
        report.timings[TimingNames.ControlSetup] = controlRescan()
        reopen(library, report.expected)
        report.found = rawCounts()
        report.timings[TimingNames.Integrity] = timed { check("integrity", integrity()) }
        report.timings[TimingNames.ForeignKeys] = timed { check("foreignKeys", foreignKeys()) }
    }

    private suspend fun rollback() {
        val library = open()
        val controller = restoreController(library)
        report.expected = importedCounts(config.spec)
        awaitReady(library, controller)
        driver.capPagesAfterFirstSeriesInsert = true
        sampler.at("listing")
        val refused = import(library, controller)
        // A file the preview limits refuse never reaches the write, so there is nothing to roll back.
        if (refusedByPreview) return
        report.check("notApplied", refused == RestoreStatus.NotApplied)
        report.check("writeBegun", driver.writeCount >= 1)
        report.check("capApplied", driver.capApplied)
        report.check("pageCapReached", driver.pageCapReached)
        report.timings[TimingNames.ImportWrite] = driver.writeMillis ?: 0L
        driver.capPagesAfterFirstSeriesInsert = false
        reopen(library, null)
        val empty = rawCounts()
        report.check("noRows", empty.titles == 0 && empty.chapters == 0)
        report.check("noReceipt", receipts() == 0L)
        report.timings[TimingNames.Integrity] = timed { check("integrity", integrity()) }
        // The same backup applies once the file has room for it.
        val again = open()
        val againController = restoreController(again)
        awaitReady(again, againController)
        val applied = import(again, againController)
        report.check("appliedAfter", applied is RestoreStatus.Imported)
        reopen(again, report.expected)
        report.found = rawCounts()
        report.outcome = CapacityResult.OUTCOME_NOT_APPLIED
    }

    /**
     * A file that the library refuses before its write. What refused it decides the outcome, and this run keeps
     * that: a scenario that expects this exact refusal accepts it, and anything else keeps the failure it recorded.
     */
    private suspend fun refuse(deny: Boolean) {
        report.expected = importedCounts(config.spec)
        val library = open()
        val controller = restoreController(library, deny = deny)
        awaitReady(library, controller)
        sampler.at("listing")
        val status = import(library, controller)
        report.check("refused", status !is RestoreStatus.Imported)
        report.check("noWrite", driver.writeCount == 0)
        // Each refusal is accepted only where what had to refuse it did, so a refusal asked nowhere is not one.
        when (config.scenario) {
            Scenario.NoCapacity -> report.check("declinedEveryAsk", capacity?.declinedEveryAsk == true)
            Scenario.OverCap -> report.check("declinedPastCap", capacity?.declinedPastCap == true)
            else -> Unit
        }
        if (!refusedByPreview) refused(status)
        reopen(library, null)
        report.found = rawCounts()
        report.check("fresh", report.found.titles == 0 && report.found.chapters == 0 && receipts() == 0L)
    }

    /** The library, opened on its own path with the driver that times its import. */
    private suspend fun open(): LibraryController = LibraryController(
        config.databasePath.toAbsolutePath().toString(), PackageFormat.Apk,
        documents,
        picker,
        NoGrantsKept,
        scope,
        LocalChapterIndexer(),
        {},
        reading = null,
        remoteChapters = null,
        beforeReading = { {} },
    ) { path -> LibraryDatabase.open(path, driver, PackageFormat.Apk) }.also { library = it }

    private fun restoreController(library: LibraryController, deny: Boolean = false): RestoreController {
        val recorder = RecordingCapacity(report, sampler, config, deny)
        capacity = recorder
        val merging = RecordingMergeCapacity(report, sampler, config)
        mergeCapacity = merging
        val made = RestoreController(
            library,
            staging,
            config.availableBytes,
            scope,
            recorder,
            merge = if (config.merging) MergePolicy.within(config.shares, merging) else null,
        ).also { controller = it }
        report.mergePeaks += { made.mergeReservedPeakBytes }
        return made
    }

    private suspend fun awaitReady(library: LibraryController, controller: RestoreController) {
        if (report.profile != null) library.openDatabase()
        library.state.first { it.loaded && it.categoriesCurrent }
        controller.status.first { it !is RestoreStatus.Loading }
    }

    /**
     * Chooses [name], reviews it and confirms it, and returns what the controller says of the outcome. With
     * [competing], a save and a listing asked for inside the import's write are timed until they show. With
     * [searches], the file's saved searches are selected first, as a person opting in to them does.
     */
    private suspend fun import(
        library: LibraryController,
        controller: RestoreController,
        name: String = BACKUP,
        expected: ExpectedCounts? = report.expected,
        competing: Boolean = false,
        searches: Boolean = false,
    ): RestoreStatus {
        driver.reset(if (competing) report.profile else null)
        val window = controller.openWindow { entry -> if (!entry.claim()) null else pick.pick(backups.getValue(name)) }
        window.choose()
        val shown = window.frame.first { frame -> frame.state is BackupState.Shown || frame.step == RestoreStep.Refused }
        if (shown.state !is BackupState.Shown) {
            runCatching { window.current().end() }
            return refusedBy(controller, shown)
        }
        val ready = if (searches) {
            window.select(shown.state.result, PreviewGroup.SavedSearches, true)
            window.frame.first { it.canReview && it.revision == SEARCHES_REVISION }
        } else {
            shown
        }
        window.actions(ready).review()
        val confirm = window.actions(window.frame.first { it.step == RestoreStep.Confirm })
        val listed = scope.async {
            if (expected != null) library.state.first { state -> shows(state, expected) }
            System.nanoTime()
        }
        if (competing) {
            driver.onWriteBegun = {
                // Both requests are issued here, on the writing thread, before the write goes on, so that what
                // they wait is the write itself and not the dispatch that would start them after it.
                val begun = System.nanoTime()
                saveStartedNanos = begun
                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    runCatching { library.createCategory(COMPETING) }
                    runCatching { library.state.first { state -> state.categories.any { it.name == COMPETING } } }
                    saving.complete((System.nanoTime() - begun) / 1_000_000)
                }
                // The listing waits for a publication that both follows the version asked at, and comes after
                // the commit, so that one published earlier in the write cannot end the wait at once.
                val version = library.state.value.listingVersion
                listingStartedNanos = System.nanoTime()
                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    runCatching { library.retryListing() }
                    runCatching {
                        library.state.first { state ->
                            state.loaded && state.categoriesCurrent &&
                                state.listingVersion > version && driver.writeEndNanos != 0L
                        }
                    }
                    listing.complete((System.nanoTime() - listingStartedNanos) / 1_000_000)
                }
            }
            // A fresh restore writes into an empty library, so the reader's save has no chapter to find.
            savePlaceDuringWrite(library.openDatabase(), NO_PLACE)
        }
        confirm.confirm()
        val status = controller.status.first { it.isSettled() }
        if (status is RestoreStatus.Imported && expected != null) {
            val shown = withTimeoutOrNull(config.timeoutMillis) { listed.await() }
            if (shown == null) {
                listed.cancel()
                report.check(TimingNames.FirstListing, false)
            } else {
                report.timings[TimingNames.FirstListing] = ((shown - driver.writeEndNanos) / 1_000_000).coerceAtLeast(0L)
            }
        } else {
            listed.cancel()
        }
        if (competing) {
            withTimeoutOrNull(30_000) { saving.await() }?.let { report.timings[TimingNames.CompetingSave] = it }
            withTimeoutOrNull(30_000) { listing.await() }?.let { report.timings[TimingNames.PostCommitPublication] = it }
            driver.onWriteBegun = {}
            report.check("competing", report.timings.containsKey(TimingNames.CompetingSave) && report.timings.containsKey(TimingNames.PostCommitPublication))
            report.check("saveStartedInWrite", startedInWrite(saveStartedNanos))
            report.check("listingStartedInWrite", startedInWrite(listingStartedNanos))
            recordPlace(saved = false)
            dropCompeting(library)
        }
        runCatching { window.current().end() }
        return status
    }

    /** Whether [at] falls inside the import's write, which a request asked for during it has to. */
    private fun startedInWrite(at: Long): Boolean =
        driver.writeBeginNanos > 0 && at in driver.writeBeginNanos..driver.writeEndNanos

    /**
     * Compares [backup] with the library and imports it. The comparison reserves from the merge share, which
     * the preview can't use, so a refusal at any step fails the run with the problem it named. With [searches],
     * the file's saved searches are among the groups agreed to, as a person opting in to them does. The
     * receipts of [priorReceipts] are the library's before the comparison, which a refusal leaves as they were.
     * It returns null when the comparison refused, since the library's status is then still the earlier import's.
     */
    private suspend fun mergeImport(
        library: LibraryController,
        controller: RestoreController,
        backup: Path,
        searches: Boolean,
        priorReceipts: Long,
    ): RestoreStatus? {
        driver.reset(report.profile)
        val window = controller.openWindow { entry -> if (!entry.claim()) null else pick.pick(backup) }
        window.choose()
        val asked = window.frame.first { frame ->
            frame.step == RestoreStep.Refused ||
                frame.merge?.let { it.problem != null || (it.stage == MergeStage.Asking && it.collections != null) } == true
        }
        if (asked.step == RestoreStep.Refused) {
            runCatching { window.current().end() }
            refusedBy(controller, asked)
            return null
        }
        asked.merge?.problem?.let { problem -> return refusedMerge(window, problem, priorReceipts) }
        window.actions(asked).merge.answer(MergeAnswers(MergeTarget.Collection(1)))
        window.actions(window.frame.value).merge.answer(checkNotNull(window.frame.value.merge).answers.copy(isSameLibrary = true))
        window.actions(window.frame.value).merge.answer(checkNotNull(window.frame.value.merge).answers.copy(isSameDevice = true))
        window.actions(window.frame.value).merge.compare()
        val compared = window.frame.first { frame ->
            val merge = frame.merge
            merge != null && (merge.problem != null || (merge.stage == MergeStage.Compared && merge.isSettled()))
        }
        compared.merge?.problem?.let { problem -> return refusedMerge(window, problem, priorReceipts) }
        val settled = if (searches) {
            window.actions(compared).merge.change(MergeEdit.Group(PreviewGroup.SavedSearches, true))
            val changed = window.frame.first { frame ->
                frame.merge?.let { merge ->
                    merge.problem != null || (merge.stage == MergeStage.Compared && merge.isSettled() &&
                        PreviewGroup.SavedSearches in merge.choices.groups)
                } == true
            }
            changed.merge?.problem?.let { problem -> return refusedMerge(window, problem, priorReceipts) }
            changed
        } else {
            compared
        }
        window.actions(settled).merge.review()
        val confirm = window.frame.first { it.merge?.let { merge -> merge.problem != null || merge.step == MergeStep.Confirm } == true }
        confirm.merge?.problem?.let { problem -> return refusedMerge(window, problem, priorReceipts) }
        val priorStatus = controller.status.value
        if (priorStatus !is RestoreStatus.Imported) {
            report.fail(CapacityResult.OUTCOME_FAILED, "the earlier import has no receipt")
            runCatching { window.current().end() }
            return null
        }
        val listed = scope.async {
            library.state.first { state -> shows(state, report.expected) }
            System.nanoTime()
        }
        savePlaceDuringWrite(library.openDatabase(), localPlace(library))
        window.actions(confirm).merge.confirm()
        val (finished, status) = withTimeoutOrNull(config.timeoutMillis) {
            combine(window.frame, controller.status, ::Pair).first { (frame, result) -> frame.endsMerge(result, priorStatus) }
        } ?: run {
            listed.cancel()
            val merge = window.frame.value.merge
            report.fail(CapacityResult.OUTCOME_FAILED, "the merge ended with problem ${merge?.problem} at step ${merge?.step}")
            return null
        }
        finished.merge?.problem?.let { problem ->
            listed.cancel()
            return refusedMerge(window, problem, priorReceipts)
        }
        if (finished.step == RestoreStep.Refused) {
            listed.cancel()
            runCatching { window.current().end() }
            refusedBy(controller, finished)
            report.check("noRefusalReceipt", receipts() == priorReceipts)
            return null
        }
        val shown = if (status is RestoreStatus.Imported) withTimeoutOrNull(config.timeoutMillis) { listed.await() } else null
        if (shown == null) {
            listed.cancel()
            report.check(TimingNames.FirstListing, false)
        } else {
            report.timings[TimingNames.FirstListing] = ((shown - driver.writeEndNanos) / 1_000_000).coerceAtLeast(0L)
        }
        if (status !is RestoreStatus.Imported) {
            report.fail(CapacityResult.OUTCOME_FAILED, "the merge ended as $status")
        } else {
            recordPlace(saved = true)
        }
        driver.onWriteBegun = {}
        runCatching { window.current().end() }
        return status
    }

    /** A place in the first of the merge's local chapters, which the library bound before the merge. */
    private suspend fun localPlace(library: LibraryController): ReadingPositionUpdate {
        val chapter = library.state.value.editions.first { it.importedFrom == null }.chapters.first().id
        val (revision, progress) = library.openDatabase().read { it.manifestRevisions(chapter).last() to it.readingProgress(chapter) }
        val position = ReadingPosition(PageAnchor(revision.pages.first().id, 0.5), ReadingMode.SinglePage, ReadingDirection.RightToLeft)
        return ReadingPositionUpdate(chapter, progress.generation, revision.id, position)
    }

    /**
     * Asks [db] to save [update] as a reader does, once, on the writing thread when the import's write begins, so
     * that what the save waits is the write itself and not the dispatch that would start it after.
     */
    private fun savePlaceDuringWrite(db: LibraryDatabase, update: ReadingPositionUpdate) {
        val earlier = driver.onWriteBegun
        var asked = false
        driver.onWriteBegun = {
            earlier()
            if (!asked) {
                asked = true
                val begun = System.nanoTime()
                placeStartedNanos = begun
                scope.launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                    val saved = placeSaveOutcome { db.write { it.saveReadingPosition(update) } }
                    placeSaved.complete((System.nanoTime() - begun) / 1_000_000 to saved)
                }
            }
        }
    }

    /**
     * Records how long the reading-place save took, and that it [saved] the place exactly when it had one to save. A
     * save that failed other than as [placeSaveOutcome] expects fails the check either way.
     */
    private suspend fun recordPlace(saved: Boolean) {
        val (millis, stored) = withTimeoutOrNull(30_000) { placeSaved.await() } ?: return report.check(TimingNames.ReadingPlaceSave, false)
        report.timings[TimingNames.ReadingPlaceSave] = millis
        report.check("placeStartedInWrite", startedInWrite(placeStartedNanos))
        report.check(if (saved) "placeSaved" else "placeFoundNoChapter", stored == saved)
    }

    /**
     * Records a merge that the library refused with [problem]. A merge has a share of its own, so no merge scenario
     * expects a refusal, and every one fails the run with its name.
     */
    private suspend fun refusedMerge(window: RestoreWindow, problem: MergeProblem, priorReceipts: Long): Nothing? {
        runCatching { window.current().end() }
        // A merge that refuses writes nothing: no transaction of the library's, and no receipt.
        report.check("noWrite", driver.writeCount == 0)
        report.check("noRefusalReceipt", receipts() == priorReceipts)
        val offered = mergeCapacity?.offered ?: 0L
        val asked = mergeCapacity?.asked ?: 0L
        val reason = if (problem == MergeProblem.NotEnoughMemory && offered != asked) {
            "the comparison was refused with $problem, since the capacity answered $offered bytes where the limits require $asked"
        } else {
            "the merge ended with $problem"
        }
        report.fail(CapacityResult.OUTCOME_FAILED, reason)
        return null
    }

    /** Removes the category that the competing save made, so that the counts hold only what the import wrote. */
    private suspend fun dropCompeting(library: LibraryController) {
        val category = library.state.value.categories.firstOrNull { it.name == COMPETING } ?: return
        val impact = library.categoryImpact(category.id) ?: return
        library.confirmCategoryChange(impact, delete = true)
        library.state.first { state -> state.categories.none { it.id == category.id } }
    }

    /**
     * Bookmarks one chapter that the listing shows and times the listing that carries the mark. The name of the
     * check says whether the chapter came from the import or was bound from disk.
     */
    private suspend fun bookmarkRelist(library: LibraryController) {
        val shown = library.state.value
        val edition = (shown.editions + listOfNotNull(shown.unlisted)).firstOrNull { it.chapters.isNotEmpty() } ?: return
        val chapter = edition.chapters.first()
        sampler.at("bookmark")
        val started = System.nanoTime()
        library.setBookmark(chapter.id, true)
        library.state.first { state -> state.editionOf(chapter.id)?.chapters?.any { it.id == chapter.id && it.bookmarked } == true }
        report.timings[TimingNames.BookmarkRelist] = (System.nanoTime() - started) / 1_000_000
        report.check("bookmark." + if (edition.importedFrom != null) "imported" else "local", true)
    }

    private suspend fun rescan(library: LibraryController, name: String) {
        sampler.at(name)
        val version = library.state.value.listingVersion
        val started = System.nanoTime()
        library.rescan()
        library.state.first { it.activity == null && it.listingVersion > version }
        report.timings[name] = (System.nanoTime() - started) / 1_000_000
        report.check(name, true)
    }

    /**
     * The same rescan of a library that holds only the local chapters. It returns how long setting that
     * library up took, which is reported apart from the rescan itself.
     */
    private suspend fun controlRescan(): Long {
        val path = config.databasePath.toAbsolutePath().resolveSibling("control.db")
        val other = LibraryController(
            path.toString(), PackageFormat.Apk, documents, picker, NoGrantsKept, scope, LocalChapterIndexer(), {}, reading = null, remoteChapters = null, beforeReading = { {} },
        ) { name -> LibraryDatabase.open(name, BundledSQLiteDriver(), PackageFormat.Apk) }
        try {
            val setup = timed {
                other.state.first { it.loaded && it.categoriesCurrent }
                check("controlLocal", bindLocal(other))
            }
            rescan(other, TimingNames.ControlRescan)
            return setup
        } finally {
            withContext(NonCancellable) { withTimeoutOrNull(END_MILLIS) { runCatching { other.close() } } }
            path.toFile().delete()
            path.resolveSibling("${path.fileName}-journal").toFile().delete()
            path.resolveSibling("${path.fileName}-wal").toFile().delete()
        }
    }

    /** Writes the local chapters and binds them through the picker, as a person choosing a folder does. */
    private suspend fun bindLocal(library: LibraryController): Boolean {
        val folder = config.workDir.resolve(LOCAL)
        Files.createDirectories(folder)
        for (at in 0 until config.localChapterCount) writeArchive(folder.resolve("chapter-%03d.cbz".format(at)))
        picker.folder = localChapters.document(folder) ?: return false
        library.addFolder()
        library.state.first { it.activity == null && it.editions.any { edition -> edition.importedFrom == null } }
        val local = library.state.value.editions.filter { it.importedFrom == null }.sumOf { it.chapters.size }
        return local == config.localChapterCount
    }

    /** Closes the library and opens it again here, timing how long it takes to show everything. */
    private suspend fun reopen(library: LibraryController, expected: ExpectedCounts?) {
        withContext(NonCancellable) {
            withTimeoutOrNull(END_MILLIS) { runCatching { controller?.end() } }
            controller = null
            val closed = withTimeoutOrNull(END_MILLIS) { runCatching { library.close() } } != null
            // Opening the same file while the earlier library may still hold it would measure the overlap.
            if (!closed) throw CloseTimedOut()
        }
        this.library = null
        sampler.at("reopen")
        val again = open()
        val started = System.nanoTime()
        if (report.profile != null) again.openDatabase()
        again.state.first { it.loaded && it.categoriesCurrent }
        report.timings[TimingNames.Reopen] = (System.nanoTime() - started) / 1_000_000
        if (expected != null) report.check("reopened", shows(again.state.value, expected))
        withContext(NonCancellable) { withTimeoutOrNull(END_MILLIS) { runCatching { again.close() } } }
        this.library = null
    }

    /** [state] shows the titles and chapters that [expected] names. */
    private fun shows(state: LibraryState, expected: ExpectedCounts): Boolean {
        if (!state.loaded || !state.categoriesCurrent) return false
        val listed = state.editions + listOfNotNull(state.unlisted)
        return listed.size == expected.titles && listed.sumOf { it.chapters.size } == expected.chapters
    }

    /**
     * Records the preview's refusal of the file. Only the refusal that the scenario expects of that reason is
     * accepted; any other one is a failure, with its reason kept.
     */
    private fun refusedBy(controller: RestoreController, frame: RestoreFrame): RestoreStatus {
        refusedByPreview = true
        val problem = (frame.state as? BackupState.Idle)?.problem
        val expected = expectedRefusal(problem)
        if (expected == null) {
            report.fail(CapacityResult.OUTCOME_FAILED, "the preview was refused with ${problem ?: frame.step}")
        } else {
            report.acceptable += expected
            report.fail(expected, problem?.name ?: "it was refused")
        }
        report.check("refused", true)
        report.check("noWrite", driver.writeCount == 0)
        return controller.status.value
    }

    /**
     * The refusal that the scenario expects for [problem], which is the only one it accepts, or null when it
     * expects none. Each one is asserted by what the capacity was asked and answered.
     */
    private fun expectedRefusal(problem: PreviewProblem?): String? = when (config.scenario) {
        // A small class reads less of a file than it holds, and the preview says so before the write.
        Scenario.Restore, Scenario.Cold, Scenario.Merge, Scenario.Rollback ->
            CapacityResult.OUTCOME_REFUSED_BY_PREVIEW_LIMITS.takeIf { problem == PreviewProblem.TooLarge }
        Scenario.NoCapacity ->
            CapacityResult.OUTCOME_REFUSED.takeIf { problem == PreviewProblem.NotEnoughMemory && capacity?.declinedEveryAsk == true }
        Scenario.OverCap ->
            CapacityResult.OUTCOME_REFUSED.takeIf { problem == PreviewProblem.NotEnoughMemory && capacity?.declinedPastCap == true }
    }

    /**
     * Records an import that ended without importing. No scenario of a first import expects one: a refusal
     * belongs before the write, so one here has written already. A refusal the preview made is recorded
     * already, with its own reason.
     */
    private fun refused(status: RestoreStatus) {
        report.check("noWrite", driver.writeCount == 0)
        if (refusedByPreview) return
        val why = when (status) {
            is RestoreStatus.NotMerged -> "the library turned it down: ${status.reason}"
            else -> "the import ended as ${status::class.simpleName}"
        }
        report.fail(CapacityResult.OUTCOME_FAILED, why)
    }

    private fun RestoreStatus.isSettled(): Boolean =
        this is RestoreStatus.Imported || this == RestoreStatus.NotApplied || this is RestoreStatus.NotMerged || this == RestoreStatus.Unknown

    /** What is compared is settled once the preview belongs to the choices that are shown. */
    private fun MergeFrame.isSettled(): Boolean = preview?.let { it.revision == choices.revision } == true

    private suspend fun close() {
        withTimeoutOrNull(END_MILLIS) { runCatching { controller?.end() } }
        controller = null
        withTimeoutOrNull(END_MILLIS) { runCatching { library?.close() } }
        library = null
    }

    /** Opens the file on its own connection, as nothing of the library holds it, and says whether it is sound. */
    private fun integrity(): Boolean {
        val rows = rawQuery("PRAGMA integrity_check")
        return rows.size == 1 && rows.single() == "ok"
    }

    private fun foreignKeys(): Boolean = rawQuery("PRAGMA foreign_key_check").isEmpty()

    private fun receipts(): Long = rawCount("SELECT count(*) FROM import_receipt")

    private fun receiptsHistory(): Long =
        rawCount("SELECT coalesce(sum(count), 0) FROM import_receipt_count WHERE record = 'history' AND outcome = 'stored'")

    private fun receiptsSearches(): Long =
        rawCount("SELECT coalesce(sum(count), 0) FROM import_receipt_count WHERE record = 'saved_search' AND outcome = 'stored'")

    private fun rawCounts(): ExpectedCounts = ExpectedCounts(
        titles = rawCount("SELECT count(*) FROM series").toInt(),
        chapters = rawCount("SELECT count(*) FROM chapter").toInt(),
        // The generator writes a last-read time and no duration, so the history it stores is the rows with a time.
        history = rawCount("SELECT count(*) FROM imported_chapter WHERE read_at IS NOT NULL").toInt(),
        categories = rawCount("SELECT count(*) FROM category").toInt(),
        assignments = rawCount("SELECT count(*) FROM edition_category").toInt(),
        searches = rawCount("SELECT count(*) FROM imported_saved_search").toInt(),
        localChapters = rawCount(
            """
            SELECT count(*) FROM chapter WHERE edition_id IN (
                SELECT e.id FROM edition e WHERE NOT EXISTS (SELECT 1 FROM imported_edition i WHERE i.edition_id = e.id)
            )
            """.trimIndent(),
        ).toInt(),
    )

    private fun rawCount(sql: String): Long = rawQuery(sql).firstOrNull()?.toLongOrNull() ?: 0L

    private fun rawQuery(sql: String): List<String> =
        BundledSQLiteDriver().open(config.databasePath.toAbsolutePath().toString()).use { connection ->
            connection.prepare(sql).use { statement ->
                buildList { while (statement.step()) add(statement.getText(0)) }
            }
        }

    private suspend fun <T> timed(block: suspend () -> T): Long {
        val started = System.nanoTime()
        block()
        return (System.nanoTime() - started) / 1_000_000
    }

    private fun check(name: String, holds: Boolean) = report.check(name, holds)
}

/** Records every ask of the import capacity, and admits what the budget leaves for it. */
private class RecordingCapacity(
    private val report: CapacityReport,
    private val sampler: Sampler,
    private val config: CapacityConfig,
    private val deny: Boolean,
) : RestoreCapacity {

    @Volatile
    var asked = 0
        private set

    @Volatile
    var declined = 0
        private set

    /** Whether every ask returned null, which is what a library without capacity answers. */
    val declinedEveryAsk: Boolean get() = asked > 0 && declined == asked

    /** Whether an ask saw more chapters than the cap admits, and was declined for it. */
    @Volatile
    var declinedPastCap = false
        private set

    override suspend fun admit(target: RestoreTarget, usage: RestoreUsage): RestoreSpace? {
        asked++
        sampler.at("restore.${usage.phase.name}")
        report.restoreUsage += RestoreUsageRow(
            phase = usage.phase.name,
            atMillis = report.at(),
            physicalBytes = usage.physicalBytes,
            inflatedBytes = usage.inflatedBytes,
            records = usage.records.toLong(),
            titles = usage.titles.toLong(),
            chapters = usage.chapters,
            history = usage.history,
            assignments = usage.assignments,
            categories = usage.categories.toLong(),
            sources = usage.sources.toLong(),
            searches = usage.searches.toLong(),
            maxChapters = usage.maxChapters.toLong(),
            residentTitles = usage.residentTitles.toLong(),
            residentChapters = usage.residentChapters,
            residentCategories = usage.residentCategories.toLong(),
            residentHistory = usage.residentHistory.toLong(),
            projectedCharacters = usage.projectedCharacters,
            largestTitleCharacters = usage.largestTitleCharacters,
        )
        if (deny) {
            declined++
            return null
        }
        val cap = config.capChapters
        if (cap != null && usage.chapters > cap.toLong()) {
            declined++
            declinedPastCap = true
            return null
        }
        return space()
    }

    /** Keeps the preview's share and a scratch share apart, so that a comparison has room of its own. */
    private fun space(): RestoreSpace {
        val share = config.shares.previewBytes
        val reserved = PreviewLimits.within(maxOf(share, 1L)).reservedBytes
        val retained = minOf(reserved, share) * 3 / 4
        val scratch = maxOf(1L, (share - retained) / 8)
        return RestoreSpace(retained, scratch)
    }
}

/**
 * Records every ask of the merge capacity, and answers each with what the policy asks a comparison to hold.
 * Whether those bytes fit the merge share is the library's answer and not this run's: it reserves them
 * itself, and refuses the comparison where they do not fit, so a refusal is what the library answered
 * rather than predicted here.
 */
private class RecordingMergeCapacity(
    private val report: CapacityReport,
    private val sampler: Sampler,
    private val config: CapacityConfig,
) : MergeCapacity {

    /** What the last ask was answered with, which a run compares with the refusal that the library gave. */
    @Volatile
    var offered = 0L
        private set

    /** What the limits of the last ask say a comparison must hold at least, which is what it is measured against. */
    @Volatile
    var asked = 0L
        private set

    override suspend fun admit(target: RestoreTarget, usage: MergeUsage): Long? {
        sampler.at("merge.${usage.phase.name}")
        report.mergeUsage += MergeUsageRow(
            phase = usage.phase.name,
            atMillis = report.at(),
            effects = usage.effects.toLong(),
            titles = usage.file.titles.toLong(),
            chapters = usage.file.chapters,
            residentChapters = usage.file.residentChapters,
            maxQueries = usage.limits.maxQueries,
            maxRows = usage.limits.maxRows,
            maxTextBytes = usage.limits.maxTextBytes,
            maxTitleBytes = usage.limits.maxTitleBytes,
            maxKeptBytes = usage.limits.maxKeptBytes,
        )
        // The least the limits allow, which leaves the rest of the share to what a review prepares.
        asked = usage.limits.maxKeptBytes + usage.limits.maxTitleBytes
        offered = config.mergeAnswer?.invoke(usage.phase) ?: asked
        return offered
    }
}

/** Android's file system has no file stores, so this asks the file, which both platforms answer. */
private fun usableSpace(path: Path?): Long = checkNotNull(path).toFile().usableSpace

/** One page, so that a chapter file is a chapter. */
private fun writeArchive(file: Path) {
    val page = page()
    val crc = CRC32().apply { update(page) }.value
    ZipOutputStream(Files.newOutputStream(file)).use { zip ->
        val entry = ZipEntry("page.png").apply {
            method = ZipEntry.STORED
            size = page.size.toLong()
            compressedSize = page.size.toLong()
            this.crc = crc
        }
        zip.putNextEntry(entry)
        zip.write(page)
        zip.closeEntry()
    }
}

private fun page(): ByteArray {
    val width = 4
    val height = 4
    val line = 1 + width * 3
    val scanlines = ByteArray(height * line)
    for (row in 0 until height) for (at in 1 until line) {
        scanlines[row * line + at] = ((row * 7 + at * 13) and 0xFF).toByte()
    }
    val header = byteArrayOf(
        (width ushr 24).toByte(), (width ushr 16).toByte(), (width ushr 8).toByte(), width.toByte(),
        (height ushr 24).toByte(), (height ushr 16).toByte(), (height ushr 8).toByte(), height.toByte(),
        8, 2, 0, 0, 0,
    )
    return byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10) +
        chunk("IHDR", header) + chunk("IDAT", zlib(scanlines)) + chunk("IEND", ByteArray(0))
}

private fun chunk(type: String, data: ByteArray): ByteArray {
    val typeBytes = type.encodeToByteArray()
    val crc = CRC32().apply { update(typeBytes); update(data) }.value
    return uint32(data.size) + typeBytes + data + uint32(crc.toInt())
}

private fun uint32(value: Int): ByteArray = byteArrayOf(
    (value ushr 24).toByte(),
    (value ushr 16).toByte(),
    (value ushr 8).toByte(),
    value.toByte(),
)

private fun zlib(data: ByteArray): ByteArray {
    val deflater = Deflater(4)
    try {
        deflater.setInput(data)
        deflater.finish()
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(4096)
        while (!deflater.finished()) out.write(buffer, 0, deflater.deflate(buffer))
        return out.toByteArray()
    } finally {
        deflater.end()
    }
}

/**
 * Whether [save] stored a reading place: false when the library refused it with the [LibraryStaleStateException] a
 * place in a chapter it doesn't have meets, and null when it failed any other way, which no scenario expects.
 */
internal suspend fun placeSaveOutcome(save: suspend () -> Unit): Boolean? = try {
    save()
    true
} catch (failure: Exception) {
    if (failure is CancellationException) throw failure
    if (failure::class == LibraryStaleStateException::class) false else null
}
