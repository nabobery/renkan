package app.renkan.backup

import app.renkan.library.LibraryController
import app.renkan.library.agreesToListing
import app.renkan.library.storage.ExportLimits
import app.renkan.library.storage.ExportScope
import app.renkan.library.storage.ImportCollectionId
import app.renkan.library.storage.MergeLimits
import app.renkan.library.storage.MergeTooLargeException
import app.renkan.reader.ResourceBudget
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.NotDirectoryException
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.WRITE
import java.security.MessageDigest
import java.time.LocalDate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Asks the person where to save a file, in a dialog owned by the window that asked. Null when they cancel. */
fun interface ExportDestinationPicker {
    suspend fun pickDestination(suggestedName: String): Path?
}

/**
 * Exports the desktop [library], or one of its collections, as a Mihon, Komikku or Aidoku backup. Reading and saving
 * reserve their heap from [memory], the budget of backup previews, restores and scheduled copies, so that none of them
 * holds the same heap at once. Nothing is reserved between a review and the save.
 *
 * A file for Aidoku has its own limits in [aidoku]. A library with more chapters than its target's
 * [ExportCapacity.chapters] is refused before anything is written.
 */
class DesktopBackupExports internal constructor(
    private val library: LibraryController,
    private val memory: ResourceBudget,
    private val scope: CoroutineScope,
    private val destinations: ExportDestinationPicker,
    private val capacity: ExportCapacity = DESKTOP_EXPORT_CAPACITY,
    private val format: (Long) -> String = ::localTime,
    private val today: () -> LocalDate = LocalDate::now,
    /** Runs with the checked file staged next to the destination, before it is moved there. */
    private val beforePublish: suspend (Path) -> Unit = {},
    private val aidoku: ExportCapacity = DESKTOP_AIDOKU_CAPACITY,
    private val now: () -> Long = System::currentTimeMillis,
) : BackupExports {
    constructor(library: LibraryController, restores: DesktopRestores, scope: CoroutineScope, destinations: ExportDestinationPicker) :
        this(library, restores.memory, scope, destinations)

    override fun chapterLimit(target: ExportTarget) = capacityOf(target).chapters

    private fun capacityOf(target: ExportTarget) = if (target == ExportTarget.Aidoku) aidoku else capacity

    private val mutableState = MutableStateFlow(ExportState())
    override val state: StateFlow<ExportState> = mutableState.asStateFlow()

    /**
     * What a save has to find again: the request, the listing it was read from and a digest of the file. An Aidoku
     * file holds its [stamp], so the save writes the one the review made.
     */
    private class Reviewed(val review: ExportReview, val scope: ExportScope, val listingVersion: Long, val stamp: Stamp, val digest: ByteArray)

    /** The name and time an Aidoku file records. */
    private class Stamp(val name: String, val createdAtMillis: Long)

    /** A file prepared for one target. */
    private sealed interface Prepared {
        class Android(val export: AndroidExport) : Prepared

        class Aidoku(val plan: AidokuExportPlan) : Prepared
    }

    private val lock = Any()
    private var running: Job? = null
    private var closed = false
    @Volatile private var reviewed: Reviewed? = null
    @Volatile private var collections = emptyMap<Int, ImportCollectionId>()
    private var directory: CollectionDirectory? = null

    /**
     * Starts [block] unless other work runs, and applies the change it returns once that work no longer counts as
     * running, so that whoever sees the change can start the next work. Only [cancel] and [close] stop it. Work that
     * is stopped, even before it began, shows nothing in progress and leaves no review to save.
     */
    private fun start(block: suspend () -> ((ExportState) -> ExportState)?) {
        synchronized(lock) {
            if (closed || running != null) return
            var change: ((ExportState) -> ExportState)? = null
            val job = scope.launch(start = CoroutineStart.LAZY) { change = block() }
            running = job
            job.invokeOnCompletion { failure ->
                synchronized(lock) {
                    if (running === job) running = null
                    // Work that finished before a late cancellation still shows what it found.
                    if (failure != null && change == null) {
                        reviewed = null
                        mutableState.update { state ->
                            val step = state.step
                            if (step is ExportStep.Reading || step is ExportStep.Saving || step is ExportStep.Reviewed) state.copy(step = ExportStep.Idle) else state
                        }
                    }
                    change?.let(mutableState::update)
                }
            }
            job.start()
        }
    }

    private fun show(step: ExportStep) = mutableState.update { it.copy(step = step) }

    private fun shown(step: ExportStep): (ExportState) -> ExportState = { it.copy(step = step) }

    override fun findSources() = start {
        val found = try {
            val db = library.openDatabase()
            (directory ?: CollectionDirectory(db).also { directory = it }).find().listed
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            emptyList()
        }
        collections = found.associate { it.number to it.id }
        val sources = listOf(ExportSource.Library) + found.map { ExportSource.Collection(it.number, moment(it.since.toEpochMilliseconds())) }
        return@start { it.copy(loaded = true, sources = sources) }
    }

    override fun review(request: ExportRequest) = start {
        reviewed = null
        refusal(request)?.let { return@start shown(ExportStep.Refused(it)) }
        val scope = when (val source = request.source) {
            ExportSource.Library -> ExportScope.Library()
            is ExportSource.Collection -> collections[source.number]?.let(ExportScope::Collection)
        } ?: return@start shown(ExportStep.Refused(ExportProblem.Changed))
        show(ExportStep.Reading)
        shown(
            attempt {
                val listing = library.state.value
                if (!listing.agreesToListing(listing.listingVersion) || !listing.canStartAction) throw ExportRefusal(ExportProblem.Changed)
                val version = listing.listingVersion
                val stamp = Stamp("Renkan ${today()}", now())
                reserved(request.target) {
                    val prepared = prepare(request, scope, stamp)
                    val review = when (prepared) {
                        is Prepared.Android -> prepared.export.let { export ->
                            ExportReview(
                                request, export.snapshot.series.size, export.snapshot.series.sumOf { it.chapters.size }, export.titlesLeftOut,
                                export.snapshot.savedSearches.size, export.searchesLeftOut, export.datesAtRisk,
                            )
                        }
                        is Prepared.Aidoku -> prepared.plan.let { plan ->
                            ExportReview(request, plan.export.books.size, plan.export.books.sumOf { it.chapters.size }, plan.titlesLeftOut, 0, 0, 0)
                        }
                    }
                    reviewed = Reviewed(review, scope, version, stamp, digest(prepared))
                    ExportStep.Reviewed(review)
                }
            },
        )
    }

    override fun save() {
        val current = reviewed ?: return
        if (state.value.step != ExportStep.Reviewed(current.review)) return
        start {
            if (reviewed !== current) return@start null
            val request = current.review.request
            val destination = try {
                destinations.pickDestination(suggestedName(request.target))?.toAbsolutePath()?.normalize()
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                reviewed = null
                return@start shown(ExportStep.Refused(ExportProblem.Failed))
            } ?: return@start null
            if (!withContext(Dispatchers.IO) { usable(destination) }) {
                reviewed = null
                return@start shown(ExportStep.Refused(ExportProblem.LostAccess))
            }
            show(ExportStep.Saving(current.review))
            var published = false
            val step = try {
                attempt {
                    reserved(request.target) {
                        val listing = library.state.value
                        if (!listing.agreesToListing(current.listingVersion) || !listing.canStartAction) throw ExportRefusal(ExportProblem.Changed)
                        val prepared = prepare(request, current.scope, current.stamp)
                        if (!MessageDigest.isEqual(digest(prepared), current.digest)) throw ExportRefusal(ExportProblem.Changed)
                        publish(prepared, capacityOf(request.target), destination) { published = true }
                        ExportStep.Saved(current.review)
                    }
                }
            } catch (failure: CancellationException) {
                // A file moved into place is reported as saved, even when cancelling came too late to stop it.
                if (!published) throw failure
                ExportStep.Saved(current.review)
            }
            if (step !is ExportStep.Reviewed) reviewed = null
            shown(step)
        }
    }

    override fun cancel() {
        synchronized(lock) { running }?.cancel()
    }

    override fun dismiss() = start {
        reviewed = null
        shown(ExportStep.Idle)
    }

    /** Stops reading or saving, waiting until a staged file is removed, before the library closes. */
    suspend fun close() {
        val job = synchronized(lock) {
            closed = true
            running
        }
        job?.cancelAndJoin()
    }

    /** The agreements are checked here as well as on the screen. */
    private fun refusal(request: ExportRequest): ExportProblem? = when {
        !request.paths -> ExportProblem.NeedsPathAgreement
        request.target.warning != null && !request.acknowledged -> ExportProblem.NeedsAcknowledgement
        else -> null
    }

    private suspend fun prepare(request: ExportRequest, scope: ExportScope, stamp: Stamp): Prepared {
        refusal(request)?.let { throw ExportRefusal(it) }
        val limits = capacityOf(request.target)
        val db = library.openDatabase()
        val projection = db.readExport(scope, limits.read)
        if (projection.titles.sumOf { it.chapters.size } > limits.chapters) throw ExportRefusal(ExportProblem.TooLarge)
        val choices = ExportChoices(
            privatePaths = request.paths,
            categories = request.categories,
            notes = request.notes && request.target.savesNotes,
            searches = request.searches && request.target.savesSearches,
        )
        val prepared = when (request.target) {
            ExportTarget.Mihon -> projection.prepare(AndroidBackupApp.Mihon, choices)?.let(Prepared::Android)
            ExportTarget.Komikku -> projection.prepare(AndroidBackupApp.Komikku, choices)?.let(Prepared::Android)
            ExportTarget.Aidoku ->
                projection.prepareAidoku(choices, JavaCanonicalText, limits.file, stamp.name, stamp.createdAtMillis)?.let(Prepared::Aidoku)
        }
        return prepared ?: throw ExportRefusal(ExportProblem.NothingToExport)
    }

    private suspend fun digest(prepared: Prepared): ByteArray = when (prepared) {
        is Prepared.Android -> {
            val digest = MessageDigest.getInstance("SHA-256")
            try {
                AndroidBackupEncoder(capacity.file).encode(prepared.export) { bytes, count -> digest.update(bytes, 0, count) }
            } catch (_: IllegalArgumentException) {
                throw ExportRefusal(ExportProblem.TooLarge)
            }
            digest.digest()
        }
        is Prepared.Aidoku -> aidokuDigest(prepared.plan.export, aidoku.file)
    }

    /**
     * A file can be saved in an existing folder outside the app's own data, after following links, where nothing but a
     * file has that name. The data holds the library itself.
     */
    private fun usable(destination: Path): Boolean = try {
        val folder = destination.parent
        folder != null && Files.isDirectory(folder) && !Files.isDirectory(destination) && !real(folder).startsWith(real(data))
    } catch (_: IOException) {
        false
    } catch (_: SecurityException) {
        false
    }

    private val data = Path.of(library.databasePath).toAbsolutePath().normalize().parent

    /**
     * Stages the checked file in the destination's folder, then moves it into place in one step. A file over the
     * limits is refused as too large, and one that reads back differently as invalid.
     */
    private suspend fun publish(prepared: Prepared, limits: ExportCapacity, destination: Path, moved: () -> Unit) {
        val folder = destination.parent
        if (!withContext(Dispatchers.IO) { usable(destination) }) throw ExportRefusal(ExportProblem.LostAccess)
        val place: suspend (Path) -> Unit = { staged ->
            withContext(Dispatchers.IO) { FileChannel.open(staged, WRITE).use { it.force(true) } }
            beforePublish(staged)
            withContext(NonCancellable + Dispatchers.IO) {
                Files.move(staged, destination, ATOMIC_MOVE, REPLACE_EXISTING)
                moved()
            }
        }
        try {
            when (prepared) {
                is Prepared.Android -> prepared.export.withVerifiedFile(folder, limits.file, place)
                // The encoder checks its own file with a budget of its own, inside the heap reserved for this export.
                is Prepared.Aidoku -> AidokuBackupEncoder(folder, ResourceBudget(limits.heapBytes), limits.file).stage(prepared.plan.export) { staged, _ -> place(staged) }
            }
        } catch (failure: CancellationException) {
            throw failure
        } catch (_: AidokuExportTooLargeException) {
            throw ExportRefusal(ExportProblem.TooLarge)
        } catch (_: IllegalArgumentException) {
            if (prepared is Prepared.Aidoku) throw ExportRefusal(ExportProblem.Invalid)
            throw ExportRefusal(ExportProblem.TooLarge)
        } catch (_: IllegalStateException) {
            throw ExportRefusal(ExportProblem.Invalid)
        }
    }

    private suspend fun <T> reserved(target: ExportTarget, block: suspend () -> T): T {
        val lease = memory.tryReserve(capacityOf(target).heapBytes) ?: throw ExportRefusal(ExportProblem.CapacityUnavailable)
        try {
            return block()
        } finally {
            lease.release()
        }
    }

    private suspend fun attempt(block: suspend () -> ExportStep): ExportStep = try {
        block()
    } catch (failure: Exception) {
        ExportStep.Refused(
            when (failure) {
                is CancellationException -> throw failure
                is ExportRefusal -> failure.problem
                is MergeTooLargeException, is AidokuExportTooLargeException -> ExportProblem.TooLarge
                is AccessDeniedException, is NoSuchFileException, is NotDirectoryException, is SecurityException -> ExportProblem.LostAccess
                else -> ExportProblem.Failed
            },
        )
    }

    private fun suggestedName(target: ExportTarget): String {
        val app = when (target) {
            ExportTarget.Mihon -> "mihon"
            ExportTarget.Komikku -> "komikku"
            ExportTarget.Aidoku -> "aidoku"
        }
        return "renkan-$app-${today()}.${target.fileExtension}"
    }

    private fun moment(epochMillis: Long) = Moment(epochMillis, format(epochMillis))
}

private class ExportRefusal(val problem: ExportProblem) : Exception()

/** [path] with its links followed, as far as it exists. */
private fun real(path: Path): Path {
    var existing = path
    while (Files.notExists(existing)) existing = existing.parent ?: return path
    return existing.toRealPath().resolve(existing.relativize(path))
}

/** What one desktop export may read, hold and write. */
internal class ExportCapacity(val chapters: Int, val heapBytes: Long, val read: ExportLimits, val file: BackupLimits) {
    init {
        require(chapters > 0 && heapBytes > 0)
    }
}

private const val MIB = 1024L * 1024

/** The desktop's export limits, from the measurements in docs/capacity/android-export.md. */
internal val DESKTOP_EXPORT_CAPACITY = ExportCapacity(
    chapters = 20_000,
    heapBytes = 128 * MIB,
    read = ExportLimits(
        MergeLimits(maxQueries = 200_000, maxRows = 1_000_000, maxTextBytes = 64 * MIB, maxTitleBytes = 16 * MIB, maxKeptBytes = 32 * MIB),
        maxPatternNodes = 500_000,
        maxScanSteps = 50_000_000,
    ),
    file = BackupLimits(),
)

/**
 * The desktop's limits for one Aidoku export, which stay within the largest measured library and are described in
 * docs/capacity/aidoku-export.md. That library held 2,000 titles and 198,000 written chapters of 200,000 in 34.75 MB
 * of JSON, and the heap pools rose at most 321 MiB above the start of the read.
 */
internal val DESKTOP_AIDOKU_CAPACITY = ExportCapacity(
    chapters = 200_000,
    heapBytes = 384 * MIB,
    read = ExportLimits(
        MergeLimits(maxQueries = 30_100, maxRows = 2_240_000, maxTextBytes = 16_500_000, maxTitleBytes = 7_900_000, maxKeptBytes = 74_300_000),
        maxPatternNodes = 500_000,
        maxScanSteps = 50_000_000,
    ),
    file = BackupLimits(maxCompressedBytes = 36 * MIB, maxInflatedBytes = 36 * MIB, maxRecords = 272_100, maxSeries = 2_000),
)
