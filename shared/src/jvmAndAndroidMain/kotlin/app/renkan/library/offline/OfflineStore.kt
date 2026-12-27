package app.renkan.library.offline

import app.renkan.library.storage.ChapterId
import app.renkan.library.storage.LibraryDatabase
import app.renkan.library.storage.OfflineCopyId
import app.renkan.library.storage.OfflineCopyPages
import app.renkan.library.storage.OfflineCopyStaleException
import app.renkan.library.storage.OfflineCopyState
import app.renkan.library.storage.PageId
import app.renkan.library.storage.PageToKeep
import java.io.Closeable
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * The downloaded pages of this device, as private files under its root: a folder per copy, named by its ID, and a file
 * per page, named by its ordinal. The library's rows decide what is kept. See ADR 0029.
 *
 * One process owns a store, and one store in it. [open] compares the files with the rows before it returns, so nothing
 * reads, adds or deletes before that. One page is written at a time. Close the store once the work using it has ended.
 */
class OfflineStore private constructor(
    private val root: Path,
    private val rows: OfflineRows,
    private val owner: FileChannel,
    private val ownership: FileLock,
    private val files: OfflineFiles,
    private val headroomBytes: Long,
    private val clock: () -> Instant,
    internal val onCompleted: () -> Unit,
) : Closeable {

    /** Held while a lease is taken and while a copy is marked for deletion, so the two never overlap. */
    private val selection = Mutex()

    /** Held while [dropDamaged] compares a copy's files, so a repair never judges pages another one changed meanwhile. */
    private val repairs = Mutex()

    /** Guards the fields below. Never held across a suspension. */
    private val state = Any()
    private val leases = HashMap<OfflineCopyId, Int>()
    private val idle = HashMap<OfflineCopyId, CompletableDeferred<Unit>>()
    private val releasing = HashSet<OfflineCopyId>()
    private var writing = false
    private var closed = false

    /**
     * Holds [copy] for reading or adding pages until the lease is closed. Deleting the copy waits for it.
     *
     * @throws OfflineCopyStaleException when the copy is being deleted.
     */
    suspend fun lease(copy: OfflineCopyId): OfflineLease = selection.withLock {
        synchronized(state) {
            requireOpen()
            if (copy in releasing) throw OfflineCopyStaleException("The download is being deleted.")
            leases[copy] = (leases[copy] ?: 0) + 1
        }
        OfflineLease(this, copy)
    }

    /**
     * A sink for [page] of the leased copy, which knows where the page goes. The page needs no digest yet: the read that
     * streams into the sink may establish it. Pass the sink to [keep] once the page was read completely, and close it in
     * any case.
     *
     * @throws OfflineCopyStaleException when the copy's revision has no such page.
     * @throws IllegalStateException when another page is being written.
     */
    suspend fun sink(lease: OfflineLease, page: PageId): PartialFileSink {
        requireOwn(lease)
        synchronized(state) {
            requireOpen()
            check(!writing) { "Another page is being written." }
            writing = true
        }
        try {
            val ordinal = rows.ordinal(lease.copy, page) ?: throw OfflineCopyStaleException("The download has no such page to keep.")
            val folder = root.resolve(lease.copy.value)
            withContext(Dispatchers.IO) {
                try {
                    if (files.attributes(folder)?.isSymbolicLink == true) throw IOException("The copy's folder is a link.")
                    Files.createDirectories(folder)
                } catch (failure: IOException) {
                    throw OfflineStorageException(OfflineStorageFailure.Unavailable, "The download's folder could not be made.", failure)
                }
            }
            return PartialFileSink(this, lease.copy, page, ordinal, folder, headroomBytes, files)
        } catch (failure: Throwable) {
            endWrite()
            throw failure
        }
    }

    /**
     * Moves the page of [sink] into place once it reads back with the digest the library has for it now, then has [record]
     * commit it for the leased copy, and returns the copy's state. When the commit is refused, fails or is cancelled, the
     * moved file is deleted unless a row names it. Each sink is kept once.
     *
     * @throws IllegalStateException when [sink] was kept already or is closed.
     * @throws OfflineStorageException when the page could not be kept.
     * @throws OfflineCopyStaleException when the page has no digest yet, or the library refused it.
     */
    suspend fun keep(lease: OfflineLease, sink: PartialFileSink, record: PageRecord): OfflineCopyState {
        requireOwn(lease)
        require(sink.store === this && sink.copy == lease.copy) { "The page is not one of this lease's." }
        sink.claim()
        try {
            val page = rows.pageToKeep(lease.copy, sink.page)?.takeIf { it.ordinal == sink.ordinal }
                ?: throw OfflineCopyStaleException("The page has not been read completely.")
            val byteCount = withContext(Dispatchers.IO) { sink.finish(page.sha256) }
            return record.commit(lease.copy, page, byteCount, clock())
        } catch (failure: Throwable) {
            if (sink.moved) withContext(NonCancellable) { deleteUnlessNamed(lease.copy, sink.ordinal, failure) }
            throw failure
        } finally {
            sink.endKeep()
        }
    }

    /** The kept pages of the leased copy, or null when it has no rows or is being deleted. */
    suspend fun pages(lease: OfflineLease): StoredPages? {
        requireOwn(lease)
        val stored = rows.copy(lease.copy)?.takeIf { it.copy.state != OfflineCopyState.Releasing } ?: return null
        return StoredPages(root.resolve(lease.copy.value), stored.copy, stored.pages, files)
    }

    /**
     * Forgets the kept pages of [copy] whose files no longer hold what was kept, so that a download keeps them again, and
     * returns them. Each file is read whole against its size and digest, and pages that read back intact stay. A damaged
     * page's file is deleted before its row: while the row is there nothing downloads the page, and a crash between the
     * two loses only the row at the next start. A repair cancelled before it deletes anything changes nothing, and one
     * that began deleting finishes.
     * One repair runs at a time, and a download that kept a page before it was forgotten keeps it again. [beforeDeleting]
     * runs once damaged pages were found and before anything is deleted, and when it throws, nothing is deleted or forgotten.
     *
     * @throws OfflineCopyStaleException when the copy is being deleted.
     * @throws OfflineStorageException when the copy's folder became a link. Nothing is deleted or forgotten then.
     * @throws StoredPageUnreadableException when the device failed to read a page, so what is damaged can't be told.
     *   Nothing is deleted or forgotten then.
     */
    suspend fun dropDamaged(copy: OfflineCopyId, beforeDeleting: suspend () -> Unit = {}): List<PageId> =
        repairs.withLock { lease(copy).use { lease -> repair(lease, beforeDeleting) } }

    private suspend fun repair(lease: OfflineLease, beforeDeleting: suspend () -> Unit): List<PageId> {
        val copy = lease.copy
        val stored = pages(lease) ?: return emptyList()
        val folder = root.resolve(copy.value)
        val damaged = withContext(Dispatchers.IO) {
            stored.pages.filterNot { page -> readsBack(stored, page.pageId) }
        }
        if (damaged.isEmpty()) return emptyList()
        beforeDeleting()
        currentCoroutineContext().ensureActive()
        // Once a file is deleted, its row is forgotten too, so a download keeps the page again.
        return withContext(NonCancellable + Dispatchers.IO) {
            if (files.attributes(folder)?.isSymbolicLink == true) {
                throw OfflineStorageException(OfflineStorageFailure.Unavailable, "The download's folder is a link.")
            }
            damaged.forEach { Files.deleteIfExists(folder.resolve(it.ordinal.toString())) }
            damaged.map { it.pageId }.also { rows.dropPages(mapOf(copy to it)) }
        }
    }

    private fun readsBack(stored: StoredPages, page: PageId): Boolean = try {
        stored.open(page).use { stream ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (stream.read(buffer) >= 0) Unit
        }
        true
    } catch (_: StoredPageException) {
        false
    }

    /**
     * Deletes [copy]: marks it for deletion, waits for its leases to end, deletes its files and then its rows. When this
     * fails or is cancelled once the mark may be stored, the next start finishes the deletion, and until then the copy is
     * not leased.
     */
    suspend fun release(copy: OfflineCopyId) {
        val leased = selection.withLock {
            synchronized(state) {
                requireOpen()
                releasing += copy
            }
            try {
                rows.markReleasing(copy)
            } catch (failure: Throwable) {
                withContext(NonCancellable) { endReleaseUnlessMarked(copy, failure) }
                throw failure
            }
            synchronized(state) { if ((leases[copy] ?: 0) > 0) idle.getOrPut(copy, ::CompletableDeferred) else null }
        }
        finishRelease(copy, leased)
    }

    internal suspend fun awaitSelection() = selection.withLock { }

    internal fun leasedCopies(): Set<OfflineCopyId> = synchronized(state) {
        requireOpen()
        leases.keys.toSet()
    }

    /** [mark] selects and marks copies in a single write, while no new lease can start. */
    internal suspend fun releaseSelected(mark: suspend (Set<OfflineCopyId>) -> List<OfflineCopyId>) {
        val marked = selection.withLock {
            withContext(NonCancellable) {
                val copies = mark(leasedCopies())
                synchronized(state) {
                    releasing.addAll(copies)
                    copies.map { it to if (it in leases) idle.getOrPut(it, ::CompletableDeferred) else null }
                }
            }
        }
        var firstFailure: Exception? = null
        for ((copy, leased) in marked) {
            try {
                finishRelease(copy, leased)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (firstFailure == null) firstFailure = failure
                else if (failure !== firstFailure) firstFailure.addSuppressed(failure)
            }
        }
        firstFailure?.let { throw it }
    }

    private suspend fun finishRelease(copy: OfflineCopyId, leased: CompletableDeferred<Unit>?) {
        leased?.await()
        withContext(Dispatchers.IO) { deleteTree(root.resolve(copy.value)) }
        // Once the rows are gone, whatever waits for room must hear of it, also when the deletion was cancelled meanwhile.
        withContext(NonCancellable) {
            rows.forget(listOf(copy))
            synchronized(state) { releasing -= copy }
            freed.update { it + 1 }
        }
    }

    @Volatile
    internal var withDownloadStopped: suspend (ChapterId, suspend () -> Unit) -> Unit = { _, block -> block() }

    private val freed = MutableStateFlow(0L)

    /** Counts the copies deleted, after which there may be room again. */
    val changes: StateFlow<Long> = freed.asStateFlow()

    /** Whether the device has room for a page beside the margin the library keeps free, now. */
    suspend fun hasRoom(): Boolean = withContext(Dispatchers.IO) { files.usableSpace(root) > headroomBytes }

    /** Gives up ownership. Later calls fail, also with leases taken before. */
    override fun close() {
        synchronized(state) {
            if (closed) return
            closed = true
        }
        closeOwnership(root, owner, ownership)
    }

    internal fun endLease(copy: OfflineCopyId) = synchronized(state) {
        val remaining = (leases[copy] ?: 1) - 1
        if (remaining > 0) {
            leases[copy] = remaining
        } else {
            leases -= copy
            idle.remove(copy)?.complete(Unit)
        }
    }

    internal fun endWrite() = synchronized(state) { writing = false }

    private fun requireOpen() = check(!closed) { "The downloads were closed." }

    private fun requireOwn(lease: OfflineLease) {
        require(lease.store === this) { "The lease is of another store." }
        lease.requireOpen()
        synchronized(state) { requireOpen() }
    }

    private suspend fun deleteUnlessNamed(copy: OfflineCopyId, ordinal: Int, failure: Throwable) {
        val named = try {
            rows.copy(copy)?.pages.orEmpty().any { it.ordinal == ordinal }
        } catch (readFailure: Throwable) {
            failure.addSuppressed(readFailure)
            return
        }
        if (named) return
        try {
            withContext(Dispatchers.IO) { Files.deleteIfExists(root.resolve(copy.value).resolve(ordinal.toString())) }
        } catch (deleteFailure: IOException) {
            failure.addSuppressed(deleteFailure)
        }
    }

    /** Lets [copy] be leased again when its mark for deletion was not stored. Keeps it out when that cannot be told. */
    private suspend fun endReleaseUnlessMarked(copy: OfflineCopyId, failure: Throwable) {
        val marked = try {
            rows.copy(copy)?.copy?.state == OfflineCopyState.Releasing
        } catch (readFailure: Throwable) {
            failure.addSuppressed(readFailure)
            true
        }
        if (!marked) synchronized(state) { releasing -= copy }
    }

    /** Settles what earlier runs left: see ADR 0029. Rows are read first, and files are deleted before rows. */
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
                val attributes = files.attributes(folder) ?: continue
                if (stored == null || stored.copy.state == OfflineCopyState.Releasing || !attributes.isDirectory) {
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
                val gone = stored.pages.filter { files.attributes(folder.resolve(it.ordinal.toString()))?.isRegularFile != true }
                if (gone.isNotEmpty()) missing[id] = gone.map { it.pageId }
            }
        }
        if (missing.isNotEmpty()) rows.dropPages(missing)
        if (finished.isNotEmpty()) rows.forget(finished)
    }

    /** Deletes every entry of the copy's [folder] that is not a kept page of the size its row records. */
    private fun keepOnlyNamedPages(folder: Path, stored: OfflineCopyPages) {
        val sizes = stored.pages.associate { it.ordinal.toString() to it.byteCount }
        val entries = Files.newDirectoryStream(folder).use { it.toList() }
        for (entry in entries) {
            val attributes = files.attributes(entry) ?: continue
            val size = sizes[entry.fileName.toString()]
            if (size == null || !attributes.isRegularFile || attributes.size() != size) deleteTree(entry)
        }
    }

    /** Deletes [path] and, when it is a folder and not a link, everything in it. Follows no link. */
    private fun deleteTree(path: Path) {
        if (files.attributes(path) == null) return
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

    companion object {
        /** Free space left for SQLite and the reader's spill files when a page is written. To be measured on a phone. */
        const val DEFAULT_HEADROOM_BYTES = 200L * 1024 * 1024

        private const val OWNER_LOCK = "owner.lock"

        /**
         * Stores owned by this process, by real path. A second channel to a lock file must not be opened and closed,
         * since on some systems closing it releases the lock the first one holds.
         */
        private val owned = HashSet<Path>()

        /**
         * Takes ownership of the store at [root], creating it when needed, and settles it against [library]'s rows.
         *
         * @throws OfflineStoreBusyException when another process, or another store in this one, owns it. Nothing is changed then.
         */
        suspend fun open(
            root: Path,
            library: LibraryDatabase,
            headroomBytes: Long = DEFAULT_HEADROOM_BYTES,
            onCompleted: () -> Unit = {},
        ): OfflineStore = open(root, LibraryOfflineRows(library), headroomBytes, onCompleted = onCompleted)

        internal suspend fun open(
            root: Path,
            rows: OfflineRows,
            headroomBytes: Long = DEFAULT_HEADROOM_BYTES,
            files: OfflineFiles = OfflineFiles.System,
            onCompleted: () -> Unit = {},
            clock: () -> Instant = Clock.System::now,
        ): OfflineStore {
            require(headroomBytes >= 0)
            var reserved: Path? = null
            var channel: FileChannel? = null
            var lock: FileLock? = null
            var store: OfflineStore? = null
            try {
                withContext(Dispatchers.IO) {
                    Files.createDirectories(root)
                    val real = root.toRealPath()
                    synchronized(owned) { if (!owned.add(real)) throw OfflineStoreBusyException() }
                    reserved = real
                    channel = FileChannel.open(real.resolve(OWNER_LOCK), CREATE, WRITE)
                    lock = channel?.tryLock() ?: throw OfflineStoreBusyException()
                }
                store = OfflineStore(reserved!!, rows, channel!!, lock!!, files, headroomBytes, clock, onCompleted)
                store.reconcile()
                return store
            } catch (failure: Throwable) {
                try {
                    if (store != null) store.close() else reserved?.let { closeOwnership(it, channel, lock) }
                } catch (closeFailure: Throwable) {
                    failure.addSuppressed(closeFailure)
                }
                throw failure
            }
        }

        private fun closeOwnership(root: Path, channel: FileChannel?, lock: FileLock?) {
            try {
                lock?.release()
            } finally {
                try {
                    channel?.close()
                } finally {
                    synchronized(owned) { owned.remove(root) }
                }
            }
        }

        private fun copyIdOrNull(name: String): OfflineCopyId? = try {
            OfflineCopyId(name)
        } catch (_: IllegalArgumentException) {
            null
        }
    }
}

/** Holds a copy until it is closed. See [OfflineStore.lease]. */
class OfflineLease internal constructor(internal val store: OfflineStore, val copy: OfflineCopyId) : Closeable {
    private val open = AtomicBoolean(true)

    internal fun requireOpen() = check(open.get()) { "The lease has ended." }

    override fun close() {
        if (open.compareAndSet(true, false)) store.endLease(copy)
    }
}

/**
 * Commits a page that [OfflineStore.keep] moved into place: records that [copy] has [page] in a file of [byteCount]
 * bytes, in one library write that also checks that keeping it is still permitted, and returns the copy's state then.
 */
fun interface PageRecord {
    /** @throws OfflineCopyStaleException when the library refused the page. Other refusals have their own failures. */
    suspend fun commit(copy: OfflineCopyId, page: PageToKeep, byteCount: Long, at: Instant): OfflineCopyState
}

/** Another process, or another store in this process, owns the offline store. */
class OfflineStoreBusyException : Exception("Another window is using the downloads.")
