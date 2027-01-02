package app.renkan.reader

import app.renkan.library.access.ArchiveStaging
import app.renkan.library.access.StagedFile
import app.renkan.library.index.ChapterPages
import app.renkan.library.index.CheckedImage
import app.renkan.library.index.PageSink
import app.renkan.library.storage.PageReference
import java.io.Closeable
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.StandardOpenOption.WRITE
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Limits on what reading may hold at once across the whole process, whichever sessions hold it.
 *
 * [decoders] counts pages open for decoding. [inputBytes] counts verified page bytes kept in
 * memory, and a page larger than [pageInMemoryBytes] or one that does not fit in [inputBytes] is
 * kept in a private file instead. [tileBytes] counts decoded pixels, including tiles being decoded,
 * tiles kept for display and any whole-image state a decoder needs. [tileBytesTarget] is the size a
 * tile aims for, so the number of rows in a tile depends on its width.
 */
data class ReaderLimits(
    val decoders: Int,
    val inputBytes: Long,
    val pageInMemoryBytes: Long,
    val tileBytes: Long,
    val tileBytesTarget: Long = 2L * 1024 * 1024,
) {
    init {
        require(decoders > 0 && inputBytes > 0 && pageInMemoryBytes > 0 && tileBytes > 0 && tileBytesTarget > 0)
        require(tileBytesTarget <= tileBytes) { "A tile must fit in the tile budget." }
    }

    companion object {
        /** For phones and tablets, whose apps get a few hundred megabytes. */
        val Android = ReaderLimits(decoders = 2, inputBytes = 48L * MiB, pageInMemoryBytes = 32L * MiB, tileBytes = 64L * MiB)

        /** For desktop computers, where a tile exists in more than one form while it is made ready to draw. */
        val Desktop = ReaderLimits(decoders = 3, inputBytes = 96L * MiB, pageInMemoryBytes = 64L * MiB, tileBytes = 128L * MiB)

        private const val MiB = 1024L * 1024
    }
}

/**
 * What every reading session in the process shares: the budgets of [limits], a private directory
 * for pages kept in files, and the threads that decode. Create one per process. Files an earlier
 * process left in [pageStaging] are deleted before the first page is kept. While a visible band of
 * any session waits in the pixel queue, no other session keeps bands outside its view.
 *
 * Each session showing a view claims the pixels its view needs. A session whose view cannot fit
 * beside what the others claim waits in a line, claiming and holding nothing, so it never holds up
 * the others. Whenever a claim, the line or the turn changes, the first in line whose needs fit
 * beside what the others claim takes the one turn, and counts its view again until it gives the
 * turn back. Smaller needs later in the line may take the turn before a larger one earlier in it.
 */
class ReaderResources(val limits: ReaderLimits, internal val pageStaging: ArchiveStaging) {
    private val leftovers = Mutex()
    @Volatile
    private var leftoversDeleted = false

    val decoders = ResourceBudget(limits.decoders.toLong())
    val inputBytes = ResourceBudget(limits.inputBytes)
    val tileBytes = ResourceBudget(limits.tileBytes)

    /**
     * What one session showing a view asks of [tileBytes], as it last said under its own lock: the
     * [visible] bytes of the bands its view needs, and what it [needs] to decode them, those and what
     * decoding the most costly of them works with beside them. [place] is its place in the line while
     * it waits for pixels other views need, or holds the turn.
     */
    private class Claim(var visible: Long, var needs: Long) {
        var place: Place? = null
        var mayHoldBands = false
    }

    /** One wait of [session] in the line, which only that wait can end. */
    internal class Place(val session: ReaderSession)

    // Guarded by room. Each session changes its own entries with its own lock held, which it takes before this one.
    private val room = Any()
    private val claims = LinkedHashMap<ReaderSession, Claim>()
    private val line = ArrayList<Place>()
    private var turn: Place? = null
    private val changes = MutableStateFlow(0L)

    /** Counts changes to what any session claims, to the line and to the turn, and to the bands any view needs. */
    internal val roomChanges: StateFlow<Long> = changes.asStateFlow()

    /** Called with [room] held, after the change. */
    private fun changed() {
        assignTurn()
        changes.value += 1
    }

    /** What [claim] counts against the others: nothing while it waits in line without the turn. Called with [room] held. */
    private fun counted(claim: Claim): Long = if (claim.place != null && claim.place !== turn) 0 else claim.visible

    /** What every session but [session] counts. Called with [room] held. */
    private fun claimedBesides(session: ReaderSession): Long = claims.entries.sumOf { (other, claim) -> if (other === session) 0 else counted(claim) }

    /** Gives the free turn to the first in line whose needs fit beside what the others count. Called with [room] held. */
    private fun assignTurn() {
        if (turn != null) return
        turn = line.firstOrNull { place -> claims.getValue(place.session).needs + claimedBesides(place.session) <= tileBytes.capacity }
    }

    /**
     * [session], open and shown, now needs [visible] bytes for its view and [needs] to decode it. With
     * [viewChanged], the bands it needs changed even if their bytes did not. Called with the
     * session's lock held, never once it closed or while it is hidden.
     */
    internal fun claim(session: ReaderSession, visible: Long, needs: Long, viewChanged: Boolean) {
        synchronized(room) {
            val claim = claims[session]
            if (claim == null) {
                claims[session] = Claim(visible, needs)
            } else {
                if (claim.visible == visible && claim.needs == needs && !viewChanged) return
                claim.visible = visible
                claim.needs = needs
            }
            changed()
        }
    }

    /** [session] closed or hid: it claims nothing and leaves the line. Called with the session's lock held. */
    internal fun withdraw(session: ReaderSession) {
        synchronized(room) {
            val claim = claims.remove(session) ?: return
            claim.place?.let { line.remove(it) }
            if (turn === claim.place) turn = null
            changed()
        }
    }

    /**
     * Whether [session], which claims what it told, may wait for [needed] bytes of its own beside what
     * the others count: null when it may, and otherwise its place in line. A place without the turn
     * stays as it is. Otherwise, when they do not fit, [session] gives up any turn and waits at the end
     * of the line with a new place. Called with the session's lock held.
     */
    internal fun admit(session: ReaderSession, needed: Long): Place? {
        synchronized(room) {
            val claim = claims.getValue(session)
            claim.place?.let { if (it !== turn) return it }
            if (needed + claimedBesides(session) <= tileBytes.capacity) return null
            claim.place?.let { line.remove(it) }
            if (turn === claim.place) turn = null
            return Place(session).also {
                line += it
                claim.place = it
                changed()
            }
        }
    }

    /** [place] no longer waits, as once its view is drawn. An older place of the same session changes nothing. Called with the session's lock held. */
    internal fun leave(place: Place) {
        synchronized(room) {
            val claim = claims[place.session]
            if (claim?.place !== place) return
            claim.place = null
            line.remove(place)
            if (turn === place) turn = null
            changed()
        }
    }

    /** Whether [place] waits in line without the turn. */
    internal fun waitsForTurn(place: Place): Boolean = synchronized(room) { claims[place.session]?.place === place && turn !== place }

    /** Whether [needed] bytes of [session]'s own fit beside what every other session counts. */
    internal fun fitsBesideOthers(session: ReaderSession, needed: Long): Boolean = synchronized(room) { needed + claimedBesides(session) <= tileBytes.capacity }

    /**
     * Suspends until [check] returns a result, calling it now and again after every change of
     * [roomChanges]. The count is read before each call, so a change during one is never missed.
     */
    internal suspend fun <T : Any> awaitRoom(check: () -> T?): T {
        while (true) {
            val seen = synchronized(room) { changes.value }
            check()?.let { return it }
            changes.first { it != seen }
        }
    }

    /** Whether any set here lists [session]: the sessions that claim pixels, the line or the turn. */
    internal fun lists(session: ReaderSession): Boolean = synchronized(room) {
        session in claims || line.any { it.session === session } || turn?.session === session
    }

    /** What one session claims, as [roomState] reports it, with what it [counted] against the others, and the wait it is [waitingAt] in line without the turn. */
    internal class ClaimState(val visible: Long, val needs: Long, val counted: Long, val waitingAt: Any?) {
        val waiting: Boolean get() = waitingAt != null
    }

    /** What every session claims, the sessions in line in order, and the session that holds the turn. */
    internal class RoomState(val claims: Map<ReaderSession, ClaimState>, val line: List<ReaderSession>, val turn: ReaderSession?)

    internal fun roomState(): RoomState = synchronized(room) {
        RoomState(
            claims.mapValues { (_, claim) -> ClaimState(claim.visible, claim.needs, counted(claim), claim.place?.takeIf { it !== turn }) },
            line.map { it.session },
            turn?.session,
        )
    }

    /**
     * Runs first in [holdsBands], with the lock of the session it is given held, before that session
     * counts as holding bands. Does nothing unless a test sets it.
     */
    @Volatile
    internal var beforeHolding: (ReaderSession) -> Unit = {}

    /**
     * Runs after each pass of [makeRoomForVisible] over the sessions holding bands. Does nothing
     * unless a test sets it.
     */
    @Volatile
    internal var swept: () -> Unit = {}

    internal fun holdsBands(session: ReaderSession) {
        beforeHolding(session)
        synchronized(room) { claims.getValue(session).mayHoldBands = true }
    }

    /**
     * Until cancelled, while a visible band of [waiting] waits for room: now and at every change of
     * [roomChanges], every other session drops the bands it holds outside its view.
     */
    internal suspend fun makeRoomForVisible(waiting: ReaderSession) {
        roomChanges.collect {
            val holding = synchronized(room) { claims.mapNotNull { (session, claim) -> session.takeIf { claim.mayHoldBands } } }
            for (session in holding) if (session !== waiting) session.dropBandsOutsideView()
            swept()
        }
    }

    /** Decoding runs here, one page decoder per thread at most. */
    internal val decoding: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(limits.decoders)

    /** Reads [page] through [pages] into private bytes, as [PageBytes] describes. */
    internal suspend fun readPage(pages: ChapterPages, page: PageReference): VerifiedPage {
        if (!leftoversDeleted) {
            // Every first reader waits, so no page file is created while the directory is cleared.
            leftovers.withLock {
                if (!leftoversDeleted) {
                    withContext(Dispatchers.IO) {
                        try {
                            pageStaging.clear()
                        } catch (_: IOException) {
                            // Files that cannot be deleted now are tried again at the next start.
                        }
                    }
                    leftoversDeleted = true
                }
            }
        }
        val sink = PageBytesSink(this)
        try {
            val image = pages.read(page, sink)
            return VerifiedPage(sink.finish(), image)
        } catch (failure: Throwable) {
            withContext(NonCancellable) { sink.discard() }
            throw failure
        }
    }
}

/** A page's bytes as checked, kept privately, and what the checks found. */
internal class VerifiedPage(val bytes: PageBytes, val image: CheckedImage)

/**
 * The verified bytes of one page, kept where no other process can change them, until [close]
 * releases them once. Decoders read from this copy, never from the chapter's file.
 */
sealed class PageBytes : Closeable {
    abstract val size: Long

    /**
     * Whether a decoder already reached the end of the image data in these bytes, so that decoding
     * parts of it need not look for missing data again.
     */
    @Volatile
    internal var decodedToTheEnd: Boolean = false

    /** Bytes held in memory against [ReaderResources.inputBytes]. */
    class InMemory internal constructor(val bytes: ByteArray, private val reservation: ResourceBudget.Reservation) : PageBytes() {
        override val size: Long get() = bytes.size.toLong()

        override fun close() {
            reservation.release()
        }
    }

    /** Bytes in a private file that closing deletes. */
    class InFile internal constructor(private val file: StagedFile, override val size: Long) : PageBytes() {
        val path get() = file.path

        override fun close() = file.close()
    }
}

/**
 * Keeps a page in memory when its recorded size fits [ReaderLimits.pageInMemoryBytes] and the
 * memory budget has room now, and otherwise in a private file, so it never waits for memory.
 * Pages of unknown size go to a file, whose size the read bounds.
 */
private class PageBytesSink(private val resources: ReaderResources) : PageSink {
    private var memory: ByteArray? = null
    private var reservation: ResourceBudget.Reservation? = null
    private var file: StagedFile? = null
    private var output: OutputStream? = null
    private var count = 0L

    override fun begin(declaredBytes: Long?) {
        if (declaredBytes != null && declaredBytes <= resources.limits.pageInMemoryBytes) {
            reservation = resources.inputBytes.tryReserve(declaredBytes)
            if (reservation != null) {
                memory = ByteArray(declaredBytes.toInt())
                return
            }
        }
        keepInFile { resources.pageStaging.newFile().also { file = it; output = Files.newOutputStream(it.path, WRITE) } }
    }

    override fun write(bytes: ByteArray, offset: Int, length: Int) {
        memory?.let { bytes.copyInto(it, count.toInt(), offset, offset + length) }
        output?.let { keepInFile { it.write(bytes, offset, length) } }
        count += length
    }

    fun finish(): PageBytes {
        memory?.let { bytes ->
            check(count == bytes.size.toLong()) { "The page ended early." }
            return PageBytes.InMemory(bytes, reservation!!)
        }
        keepInFile { output!!.close() }
        return PageBytes.InFile(file!!, count)
    }

    fun discard() {
        reservation?.release()
        memory = null
        try {
            output?.close()
        } catch (_: IOException) {
            // The file is deleted next.
        }
        file?.close()
    }

    /** Runs [block], reporting a failure of the private file apart from failures reading the page. */
    private inline fun <T> keepInFile(block: () -> T): T =
        try {
            block()
        } catch (failure: IOException) {
            throw PageStorageException(failure)
        }
}

/** A page could not be kept in a private file, as when the device is full. */
class PageStorageException(cause: IOException) : RuntimeException("The page could not be kept.", cause)
