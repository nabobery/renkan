package app.renkan.backup

import app.renkan.library.LibraryController
import app.renkan.library.storage.ExportLimits
import app.renkan.library.storage.ExportScope
import app.renkan.library.storage.MergeLimits
import app.renkan.library.storage.MergeTooLargeException
import app.renkan.reader.ResourceBudget
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.WRITE
import kotlin.time.Clock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** What one Aidoku export may read and write, and the heap it holds from start to end. */
internal class AidokuExportCapacity(val read: ExportLimits, val file: BackupLimits, val heapBytes: Long) {
    init {
        require(heapBytes > 0)
    }
}

internal sealed interface AidokuExportResult {
    /** The file at the chosen path holds [titles] titles and [titlesLeftOut] stayed out. */
    data class Saved(val titles: Int, val titlesLeftOut: Int, val bytes: Long) : AidokuExportResult

    /** Paths go in every Aidoku backup, so nothing is read before the person agrees to them. */
    data object ConsentNeeded : AidokuExportResult

    /** No title can be written. */
    data object NothingToExport : AidokuExportResult

    /** The library or the file would pass the limits. Nothing was written. */
    data object TooLarge : AidokuExportResult

    /** A preview, a restore or a scheduled copy holds the heap. Nothing was read. */
    data object CapacityUnavailable : AidokuExportResult
}

/**
 * Writes an Aidoku backup of the desktop [library] to a file the person chose. One bounded read of the library ends
 * before anything is encoded. The backup is staged in [staging], a private folder only the export uses, decoded again, and then copied
 * beside the chosen file and moved over it, so a failure leaves the chosen file as it was. Only the export's own
 * staged and partial copies are ever deleted.
 *
 * The heap comes from the same [memory] as a backup preview, a restore and a scheduled copy, so no two hold it at once.
 * One export runs at a time, and each first deletes staged copies an interrupted export left in [staging].
 */
internal class DesktopAidokuExport(
    private val library: LibraryController,
    private val staging: Path,
    private val memory: ResourceBudget,
    private val capacity: AidokuExportCapacity = DESKTOP_AIDOKU_CAPACITY,
    private val canonical: CanonicalText = JavaCanonicalText,
    private val now: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) {
    constructor(library: LibraryController, staging: Path, restores: DesktopRestores) : this(library, staging, restores.memory)

    private val running = Mutex()

    /** @throws IllegalArgumentException when [name] can't name an Aidoku backup, before anything is reserved or read. */
    suspend fun export(scope: ExportScope, choices: ExportChoices, name: String, destination: Path): AidokuExportResult {
        require(isAidokuBackupName(name, capacity.file))
        if (!choices.privatePaths) return AidokuExportResult.ConsentNeeded
        return running.withLock { exportAlone(scope, choices, name, destination) }
    }

    private suspend fun exportAlone(scope: ExportScope, choices: ExportChoices, name: String, destination: Path): AidokuExportResult {
        val lease = memory.tryReserve(capacity.heapBytes) ?: return AidokuExportResult.CapacityUnavailable
        try {
            clearStaging()
            val plan = try {
                val projection = library.openDatabase().readExport(scope, capacity.read)
                projection.prepareAidoku(choices, canonical, capacity.file, name, now())
            } catch (_: MergeTooLargeException) {
                return AidokuExportResult.TooLarge
            } catch (_: AidokuExportTooLargeException) {
                return AidokuExportResult.TooLarge
            } ?: return AidokuExportResult.NothingToExport
            return try {
                AidokuBackupEncoder(staging, ResourceBudget(capacity.heapBytes), capacity.file).stage(plan.export) { staged, size ->
                    publish(staged, size, destination)
                    AidokuExportResult.Saved(plan.export.books.size, plan.titlesLeftOut, size)
                }
            } catch (_: AidokuExportTooLargeException) {
                AidokuExportResult.TooLarge
            }
        } finally {
            lease.release()
        }
    }

    /** Staged copies are named by `AidokuBackupEncoder`, and only an export writes in [staging]. */
    private suspend fun clearStaging() = withContext(Dispatchers.IO) {
        Files.createDirectories(staging)
        Files.newDirectoryStream(staging, "renkan-*.aib").use { stale -> stale.forEach(Files::deleteIfExists) }
    }

    private suspend fun publish(staged: Path, size: Long, destination: Path) = withContext(Dispatchers.IO) {
        val target = destination.toAbsolutePath().normalize()
        val folder = target.parent ?: throw IOException("The chosen file has no folder.")
        val partial = Files.createTempFile(folder, ".renkan-", ".aib.part")
        try {
            Files.copy(staged, partial, REPLACE_EXISTING)
            FileChannel.open(partial, WRITE).use { it.force(true) }
            if (Files.size(partial) != size) throw IOException("The copy beside the chosen file is incomplete.")
            ensureActive()
            Files.move(partial, target, ATOMIC_MOVE, REPLACE_EXISTING)
        } catch (failure: Throwable) {
            try {
                Files.deleteIfExists(partial)
            } catch (cleanup: IOException) {
                failure.addSuppressed(cleanup)
            }
            throw failure
        }
    }
}

/**
 * The desktop's limits for one Aidoku export, which stay within the largest measured library and are described in
 * docs/capacity/aidoku-export.md. That library held 2,000 titles and 198,000 written chapters in 34.75 MB of JSON, and
 * the heap pools rose at most 321 MiB above the start of the read.
 */
internal val DESKTOP_AIDOKU_CAPACITY = AidokuExportCapacity(
    read = ExportLimits(
        MergeLimits(maxQueries = 30_100, maxRows = 2_240_000, maxTextBytes = 16_500_000, maxTitleBytes = 7_900_000, maxKeptBytes = 74_300_000),
        maxPatternNodes = 500_000,
        maxScanSteps = 50_000_000,
    ),
    file = BackupLimits(maxCompressedBytes = 36L * 1024 * 1024, maxInflatedBytes = 36L * 1024 * 1024, maxRecords = 272_100, maxSeries = 2_000),
    heapBytes = 384L * 1024 * 1024,
)
