package app.renkan.library.offline

import app.renkan.library.storage.LibraryDatabase
import app.renkan.library.storage.OfflineCopyId
import app.renkan.library.storage.OfflineCopyPages
import app.renkan.library.storage.OfflineCopyStaleException
import app.renkan.library.storage.OfflineCopyState
import app.renkan.library.storage.PageId
import java.io.Closeable
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * The downloaded pages of this device, as private files under [root]: a folder per copy, named by its ID, and a file
 * per page, named by its ordinal. The library's rows decide what is kept. See ADR 0029.
 *
 * One process owns a store. [open] compares the files with the rows before it returns, so nothing reads, adds or
 * deletes before that.
 */
class OfflineStore private constructor(
    private val root: Path,
    private val rows: OfflineRows,
    private val owner: FileChannel,
    private val ownership: FileLock,
    private val files: OfflineFiles,
    private val headroomBytes: Long,
    private val clock: () -> Instant,
) : Closeable {

    /** Held while a lease is taken and while a copy is marked for deletion, so the two never overlap. */
    private val selection = Mutex()
    private val leases = HashMap<OfflineCopyId, Int>()
    private val idle = HashMap<OfflineCopyId, CompletableDeferred<Unit>>()
    private val releasing = HashSet<OfflineCopyId>()

    /**
     * Holds [copy] for reading or adding pages until the lease is closed. Deleting the copy waits for it.
     *
     * @throws OfflineCopyStaleException when the copy is being deleted.
     */
    suspend fun lease(copy: OfflineCopyId): OfflineLease = selection.withLock {
        synchronized(leases) {
            if (copy in releasing) throw OfflineCopyStaleException("The download is being deleted.")
            leases[copy] = (leases[copy] ?: 0) + 1
        }
        OfflineLease(this, copy)
    }

    /**
     * A sink for page [ordinal] of the leased copy, whose bytes must have the digest [sha256]. Pass it to [keep] once
     * the page was read completely, and close it in any case.
     */
    fun sink(lease: OfflineLease, ordinal: Int, sha256: String): PartialFileSink {
        lease.requireOpen()
        val folder = root.resolve(lease.copy.value)
        try {
            if (Files.isSymbolicLink(folder)) throw IOException("The copy's folder is a link.")
            Files.createDirectories(folder)
        } catch (failure: IOException) {
            throw OfflineStorageException(OfflineStorageFailure.Unavailable, "The download's folder could not be made.", failure)
        }
        return PartialFileSink(folder, ordinal, sha256, headroomBytes, files)
    }

    /**
     * Moves the page of [sink] into place and records it as [page] of the leased copy, and returns the copy's state.
     * When the record is refused or its outcome is unknown, the file is deleted unless a row names it.
     *
     * @throws OfflineStorageException when the page could not be kept.
     * @throws OfflineCopyStaleException when the library refused the page.
     */
    suspend fun keep(lease: OfflineLease, page: PageId, ordinal: Int, sink: PartialFileSink): OfflineCopyState {
        lease.requireOpen()
        val byteCount = withContext(Dispatchers.IO) { sink.finish() }
        try {
            return rows.keepPage(lease.copy, page, byteCount, clock())
        } catch (failure: Throwable) {
            withContext(NonCancellable) {
                val named = try {
                    rows.copy(lease.copy)?.pages.orEmpty().any { it.ordinal == ordinal }
                } catch (readFailure: Throwable) {
                    failure.addSuppressed(readFailure)
                    null
                }
                if (named == false) {
                    try {
                        withContext(Dispatchers.IO) { Files.deleteIfExists(root.resolve(lease.copy.value).resolve(ordinal.toString())) }
                    } catch (deleteFailure: IOException) {
                        failure.addSuppressed(deleteFailure)
                    }
                }
            }
            throw failure
        }
    }

    /** The kept pages of the leased copy, or null when it has no rows or is being deleted. */
    suspend fun pages(lease: OfflineLease): StoredPages? {
        lease.requireOpen()
        val stored = rows.copy(lease.copy)?.takeIf { it.copy.state != OfflineCopyState.Releasing } ?: return null
        return StoredPages(root.resolve(lease.copy.value), stored.copy, stored.pages)
    }

    /**
     * Deletes [copy]: marks it for deletion, waits for its leases to end, deletes its files and then its rows. When this
     * is cancelled or fails after the mark, the next start finishes the deletion, and until then the copy is not leased.
     */
    suspend fun release(copy: OfflineCopyId) {
        val leased = selection.withLock {
            synchronized(leases) { releasing += copy }
            rows.markReleasing(copy)
            synchronized(leases) { if ((leases[copy] ?: 0) > 0) idle.getOrPut(copy, ::CompletableDeferred) else null }
        }
        leased?.await()
        withContext(Dispatchers.IO) { deleteTree(root.resolve(copy.value)) }
        rows.forget(listOf(copy))
        synchronized(leases) { releasing -= copy }
    }

    internal fun endLease(copy: OfflineCopyId) = synchronized(leases) {
        val remaining = (leases[copy] ?: 1) - 1
        if (remaining > 0) {
            leases[copy] = remaining
        } else {
            leases -= copy
            idle.remove(copy)?.complete(Unit)
        }
    }

    /** Gives up ownership. Leases taken before stop working. */
    override fun close() {
        try {
            ownership.release()
        } finally {
            owner.close()
        }
    }

    /** Settles what earlier runs left: see ADR 0029. Rows are read first, files are deleted before rows. */
    private suspend fun reconcile() {
        val copies = rows.all().associateBy { it.copy.id }
        val missing = HashMap<OfflineCopyId, Collection<PageId>>()
        val finished = mutableListOf<OfflineCopyId>()
        withContext(Dispatchers.IO) {
            val names = Files.newDirectoryStream(root).use { entries -> entries.map { it.fileName.toString() } }
            for (name in names) {
                val id = copyIdOrNull(name) ?: continue
                val stored = copies[id]
                val folder = root.resolve(name)
                if (stored == null || stored.copy.state == OfflineCopyState.Releasing || !isFolder(folder)) {
                    deleteTree(folder)
                } else {
                    keepOnlyNamedPages(folder, stored)
                }
            }
            for ((id, stored) in copies) {
                if (stored.copy.state == OfflineCopyState.Releasing) {
                    finished += id
                    continue
                }
                val folder = root.resolve(id.value)
                val gone = stored.pages.filterNot { Files.isRegularFile(folder.resolve(it.ordinal.toString()), NOFOLLOW_LINKS) }
                if (gone.isNotEmpty()) missing[id] = gone.map { it.pageId }
            }
        }
        if (missing.isNotEmpty()) rows.dropPages(missing)
        if (finished.isNotEmpty()) rows.forget(finished)
    }

    /** Deletes every file of the copy's [folder] that is not a kept page of the size its row records. */
    private fun keepOnlyNamedPages(folder: Path, stored: OfflineCopyPages) {
        val sizes = stored.pages.associate { it.ordinal.toString() to it.byteCount }
        val entries = Files.newDirectoryStream(folder).use { it.toList() }
        for (entry in entries) {
            val size = sizes[entry.fileName.toString()]
            val attributes = Files.readAttributes(entry, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            if (size == null || !attributes.isRegularFile || attributes.size() != size) deleteTree(entry)
        }
    }

    private fun isFolder(path: Path) = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS).isDirectory

    companion object {
        /** Free space left for SQLite and the reader's spill files when a page is written. To be measured on a phone. */
        const val DEFAULT_HEADROOM_BYTES = 200L * 1024 * 1024

        private const val OWNER_LOCK = "owner.lock"

        /**
         * Takes ownership of the store at [root], creating it when needed, and settles it against [library]'s rows.
         *
         * @throws OfflineStoreBusyException when another process, or another store in this one, owns it. Nothing is changed then.
         */
        suspend fun open(root: Path, library: LibraryDatabase, headroomBytes: Long = DEFAULT_HEADROOM_BYTES): OfflineStore =
            open(root, LibraryOfflineRows(library), headroomBytes)

        internal suspend fun open(
            root: Path,
            rows: OfflineRows,
            headroomBytes: Long = DEFAULT_HEADROOM_BYTES,
            files: OfflineFiles = OfflineFiles.System,
            clock: () -> Instant = Clock.System::now,
        ): OfflineStore {
            require(headroomBytes >= 0)
            val (channel, lock) = withContext(Dispatchers.IO) {
                Files.createDirectories(root)
                val channel = FileChannel.open(root.resolve(OWNER_LOCK), CREATE, WRITE)
                val lock = try {
                    channel.tryLock()
                } catch (_: OverlappingFileLockException) {
                    null
                } catch (failure: Throwable) {
                    channel.close()
                    throw failure
                }
                if (lock == null) {
                    channel.close()
                    throw OfflineStoreBusyException()
                }
                channel to lock
            }
            val store = OfflineStore(root, rows, channel, lock, files, headroomBytes, clock)
            try {
                store.reconcile()
            } catch (failure: Throwable) {
                try {
                    store.close()
                } catch (closeFailure: IOException) {
                    failure.addSuppressed(closeFailure)
                }
                throw failure
            }
            return store
        }

        private fun copyIdOrNull(name: String): OfflineCopyId? = try {
            OfflineCopyId(name)
        } catch (_: IllegalArgumentException) {
            null
        }

        /** Deletes [path] and, when it is a folder and not a link, everything in it. Follows no link. */
        private fun deleteTree(path: Path) {
            if (!Files.exists(path, NOFOLLOW_LINKS)) return
            Files.walkFileTree(
                path,
                object : SimpleFileVisitor<Path>() {
                    override fun visitFile(file: Path, attributes: BasicFileAttributes): FileVisitResult {
                        Files.delete(file)
                        return FileVisitResult.CONTINUE
                    }

                    override fun postVisitDirectory(directory: Path, failure: IOException?): FileVisitResult {
                        if (failure != null) throw failure
                        Files.delete(directory)
                        return FileVisitResult.CONTINUE
                    }
                },
            )
        }
    }
}

/** Holds a copy until it is closed. See [OfflineStore.lease]. */
class OfflineLease internal constructor(private val store: OfflineStore, val copy: OfflineCopyId) : Closeable {
    private val open = AtomicBoolean(true)

    internal fun requireOpen() = check(open.get()) { "The lease has ended." }

    override fun close() {
        if (open.compareAndSet(true, false)) store.endLease(copy)
    }
}

/** Another process, or another store in this process, owns the offline store. */
class OfflineStoreBusyException : Exception("Another window is using the downloads.")
