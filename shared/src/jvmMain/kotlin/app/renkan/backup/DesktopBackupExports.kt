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
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileAttribute
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermission.OWNER_READ
import java.nio.file.attribute.PosixFilePermission.OWNER_WRITE
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.time.LocalDate
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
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
    /** Runs with the checked file copied next to the destination under [tempName], before it is moved there. */
    private val beforePublish: suspend (Path) -> Unit = {},
    private val tempName: () -> String = ::exportTempName,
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
            withContext(Dispatchers.IO) { problem(destination, request.target) }?.let {
                reviewed = null
                return@start shown(ExportStep.Refused(it))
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
                        publish(prepared, destination, request.target) { published = true }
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
     * Why nothing can be saved at [destination], or null when it can. A file can be saved in an existing folder outside
     * the app's own data, after following links, under a new name or the name of a regular file, not a link, that ends
     * in the [target]'s extension. The data holds the library itself.
     */
    private fun problem(destination: Path, target: ExportTarget): ExportProblem? = try {
        val folder = destination.parent
        when {
            folder == null || !Files.isDirectory(folder) || real(folder).startsWith(real(data)) -> ExportProblem.LostAccess
            !replaceable(destination, target) -> ExportProblem.NotABackup
            else -> null
        }
    } catch (_: IOException) {
        ExportProblem.LostAccess
    } catch (_: SecurityException) {
        ExportProblem.LostAccess
    }

    private fun replaceable(destination: Path, target: ExportTarget): Boolean {
        val existing = try {
            Files.readAttributes(destination, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        } catch (_: NoSuchFileException) {
            return true
        }
        return existing.isRegularFile && destination.fileName.toString().endsWith(".${target.fileExtension}", ignoreCase = true)
    }

    private val data = Path.of(library.databasePath).toAbsolutePath().normalize().parent
    private val staging = data.resolve("export-staging")

    /**
     * Writes and checks the file in the app's own data, copies it into a new hidden file in the destination's folder
     * and moves that into place in one step. A file over the limits is refused as too large, and one that reads back
     * differently as invalid.
     */
    private suspend fun publish(prepared: Prepared, destination: Path, target: ExportTarget, moved: () -> Unit) {
        val folder = destination.parent
        withContext(Dispatchers.IO) { problem(destination, target) }?.let { throw ExportRefusal(it) }
        try {
            verified(prepared) { verified ->
                val temp = folder.resolve(tempName())
                var created = false
                var placed = false
                try {
                    withContext(Dispatchers.IO) {
                        FileChannel.open(temp, setOf(CREATE_NEW, WRITE), *ownerOnly(folder)).use { output ->
                            created = true
                            FileChannel.open(verified, READ).use { input ->
                                val size = input.size()
                                var copied = 0L
                                while (copied < size) {
                                    ensureActive()
                                    val count = input.transferTo(copied, size - copied, output)
                                    if (count <= 0) throw IOException("The checked file ended early")
                                    copied += count
                                }
                            }
                            output.force(true)
                        }
                    }
                    beforePublish(temp)
                    problem(destination, target)?.let { throw ExportRefusal(it) }
                    currentCoroutineContext().ensureActive()
                    withContext(NonCancellable + Dispatchers.IO) {
                        Files.move(temp, destination, ATOMIC_MOVE, REPLACE_EXISTING)
                        placed = true
                        moved()
                    }
                } finally {
                    if (created && !placed) withContext(NonCancellable + Dispatchers.IO) { Files.deleteIfExists(temp) }
                }
            }
        } catch (failure: CancellationException) {
            throw failure
        } catch (_: AidokuExportTooLargeException) {
            throw ExportRefusal(ExportProblem.TooLarge)
        } catch (_: IllegalArgumentException) {
            throw ExportRefusal(if (prepared is Prepared.Aidoku) ExportProblem.Invalid else ExportProblem.TooLarge)
        } catch (_: IllegalStateException) {
            throw ExportRefusal(ExportProblem.Invalid)
        }
    }

    /** Writes [prepared] in the app's own data, checks that it reads back as written, and lends it to [use]. */
    private suspend fun verified(prepared: Prepared, use: suspend (Path) -> Unit) = when (prepared) {
        is Prepared.Android -> prepared.export.withVerifiedFile(staging, capacity.file, use)
        is Prepared.Aidoku -> {
            // Only one export runs at a time, so a staged Aidoku file found here was left by one that was interrupted.
            withContext(Dispatchers.IO) {
                Files.createDirectories(staging)
                Files.newDirectoryStream(staging, "renkan-*.aib.part").use { stale -> stale.forEach(Files::deleteIfExists) }
            }
            // The encoder checks its file with a budget of its own, inside the heap reserved for this export.
            AidokuBackupEncoder(staging, ResourceBudget(aidoku.heapBytes), aidoku.file).stage(prepared.plan.export) { staged, _ -> use(staged) }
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

internal fun exportTempName() = ".renkan-export-${UUID.randomUUID()}.part"

/** No other account can read a file created with these, where the folder's file system has such permissions. */
private fun ownerOnly(folder: Path): Array<FileAttribute<*>> =
    if (Files.getFileAttributeView(folder, PosixFileAttributeView::class.java) == null) emptyArray()
    else arrayOf(PosixFilePermissions.asFileAttribute(setOf(OWNER_READ, OWNER_WRITE)))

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
