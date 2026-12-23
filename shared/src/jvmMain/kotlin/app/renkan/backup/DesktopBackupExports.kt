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
 * Exports the desktop [library], or one of its collections, as a Mihon or Komikku backup. Reading and saving reserve
 * their heap from [memory], the budget of backup previews, restores and scheduled copies, so that none of them holds
 * the same heap at once. Nothing is reserved between a review and the save.
 *
 * A library with more than [ExportCapacity.chapters] chapters is refused before anything is written.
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
) : BackupExports {
    constructor(library: LibraryController, restores: DesktopRestores, scope: CoroutineScope, destinations: ExportDestinationPicker) :
        this(library, restores.memory, scope, destinations)

    override val chapterLimit = capacity.chapters

    private val mutableState = MutableStateFlow(ExportState())
    override val state: StateFlow<ExportState> = mutableState.asStateFlow()

    /** What a save has to find again: the request, the listing it was read from and a digest of the file. */
    private class Reviewed(val review: ExportReview, val scope: ExportScope, val listingVersion: Long, val digest: ByteArray)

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
                reserved {
                    val export = prepare(request, scope)
                    val review = ExportReview(
                        request, export.snapshot.series.size, export.snapshot.series.sumOf { it.chapters.size }, export.titlesLeftOut,
                        export.snapshot.savedSearches.size, export.searchesLeftOut, export.datesAtRisk,
                    )
                    reviewed = Reviewed(review, scope, version, digest(export))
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
                    reserved {
                        val listing = library.state.value
                        if (!listing.agreesToListing(current.listingVersion) || !listing.canStartAction) throw ExportRefusal(ExportProblem.Changed)
                        val export = prepare(request, current.scope)
                        if (!MessageDigest.isEqual(digest(export), current.digest)) throw ExportRefusal(ExportProblem.Changed)
                        publish(export, destination) { published = true }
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

    private suspend fun prepare(request: ExportRequest, scope: ExportScope): AndroidExport {
        refusal(request)?.let { throw ExportRefusal(it) }
        val db = library.openDatabase()
        val projection = db.readExport(scope, capacity.read)
        if (projection.titles.sumOf { it.chapters.size } > capacity.chapters) throw ExportRefusal(ExportProblem.TooLarge)
        val choices = ExportChoices(
            privatePaths = request.paths,
            categories = request.categories,
            notes = request.notes,
            searches = request.searches && request.target.savesSearches,
        )
        return projection.prepare(request.target.android, choices) ?: throw ExportRefusal(ExportProblem.NothingToExport)
    }

    private suspend fun digest(export: AndroidExport): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        try {
            AndroidBackupEncoder(capacity.file).encode(export) { bytes, count -> digest.update(bytes, 0, count) }
        } catch (_: IllegalArgumentException) {
            throw ExportRefusal(ExportProblem.TooLarge)
        }
        return digest.digest()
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
    private suspend fun publish(export: AndroidExport, destination: Path, moved: () -> Unit) {
        val folder = destination.parent
        if (!withContext(Dispatchers.IO) { usable(destination) }) throw ExportRefusal(ExportProblem.LostAccess)
        try {
            export.withVerifiedFile(folder, capacity.file) { staged ->
                withContext(Dispatchers.IO) { FileChannel.open(staged, WRITE).use { it.force(true) } }
                beforePublish(staged)
                withContext(NonCancellable + Dispatchers.IO) {
                    Files.move(staged, destination, ATOMIC_MOVE, REPLACE_EXISTING)
                    moved()
                }
            }
        } catch (failure: CancellationException) {
            throw failure
        } catch (_: IllegalArgumentException) {
            throw ExportRefusal(ExportProblem.TooLarge)
        } catch (_: IllegalStateException) {
            throw ExportRefusal(ExportProblem.Invalid)
        }
    }

    private suspend fun <T> reserved(block: suspend () -> T): T {
        val lease = memory.tryReserve(capacity.heapBytes) ?: throw ExportRefusal(ExportProblem.CapacityUnavailable)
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
                is MergeTooLargeException -> ExportProblem.TooLarge
                is AccessDeniedException, is NoSuchFileException, is NotDirectoryException, is SecurityException -> ExportProblem.LostAccess
                else -> ExportProblem.Failed
            },
        )
    }

    private fun suggestedName(target: ExportTarget): String {
        val app = when (target) {
            ExportTarget.Mihon -> "mihon"
            ExportTarget.Komikku -> "komikku"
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

private val ExportTarget.android: AndroidBackupApp
    get() = when (this) {
        ExportTarget.Mihon -> AndroidBackupApp.Mihon
        ExportTarget.Komikku -> AndroidBackupApp.Komikku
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
