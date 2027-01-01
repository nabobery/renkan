package app.renkan.capacity

import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.locks.LockSupport

/** What the platform can say about memory at one moment. A figure it cannot read is null. */
data class MemorySample(val javaUsed: Long, val nativeBytes: Long? = null)

/** The heaps a platform tells apps apart by, in MiB, or null for the one it names none of. */
data class MemoryClasses(val memoryClassMiB: Long? = null, val largeMemoryClassMiB: Long? = null)

/** What only the platform knows how to read. [sample] must return quickly and never wait for a lock. */
interface Probe {
    /** Where the run happened, named in its result. */
    val platform: String

    val memoryClasses: MemoryClasses get() = MemoryClasses()

    /** The heap and the native bytes of the process, which are cheap to read. */
    fun sample(): MemorySample

    /**
     * The pages the process holds, which needs the kernel and takes far longer than [sample], so the sampler
     * reads it on a thread of its own. Null where this platform cannot say.
     */
    fun pages(): Long? = null
}

/**
 * Takes the part of the heap above a class with 1 MiB blocks, so that a run on a large heap measures a
 * smaller one. It catches what it cannot take, and keeps how much it took for the result.
 */
class Ballast(bytes: Long) {

    private val blocks = ArrayList<ByteArray>()

    /** What was taken, which stays the same after [drop]. */
    var bytes: Long = 0
        private set

    @get:Synchronized
    internal val heldBytes: Long get() = blocks.size * BLOCK_BYTES

    init {
        var taken = 0L
        while (taken + BLOCK_BYTES <= bytes) {
            val block = try {
                ByteArray(BLOCK_BYTES.toInt())
            } catch (_: OutOfMemoryError) {
                break
            }
            // A heap this full may leave no room for the list itself, so what it holds is what was taken.
            val kept = try {
                blocks.add(block)
                true
            } catch (_: OutOfMemoryError) {
                false
            }
            if (!kept) break
            taken += BLOCK_BYTES
        }
        this.bytes = taken
    }

    /** Lets the heap go, which a run that has run out of it needs before it can record anything. */
    @Synchronized
    fun drop() {
        blocks.clear()
    }

    private companion object {
        const val BLOCK_BYTES = 1024L * 1024
    }
}

/** The highest figure seen while one phase ran. */
data class Peak(
    val javaBytes: Long = 0,
    val nativeBytes: Long? = null,
    val pssOrRssBytes: Long? = null,
    val ballastBytes: Long = 0,
) {
    fun higher(sample: MemorySample) = Peak(
        maxOf(javaBytes, sample.javaUsed),
        higher(nativeBytes, sample.nativeBytes),
        pssOrRssBytes,
        ballastBytes,
    )

    /** The highest of [bytes] and the pages seen so far, which another thread reads. */
    fun higherPages(bytes: Long?) = if (bytes == null) this else copy(pssOrRssBytes = higher(pssOrRssBytes, bytes))

    fun higher(ballast: Long) = copy(ballastBytes = maxOf(ballastBytes, ballast))

    private fun higher(one: Long?, other: Long?) = when {
        one == null -> other
        other == null -> one
        else -> maxOf(one, other)
    }
}

/** The largest files of one run, in bytes. [initialDb] is what the database took before the run. */
data class DiskPeaks(
    val db: Long = 0,
    val journal: Long = 0,
    val wal: Long = 0,
    val staging: Long = 0,
    val initialDb: Long = 0,
) {
    /** What the database's growth may have had to fit, since a journal exists while it commits. */
    val dbPlusJournal: Long get() = db + journal

    internal fun higher(sizes: DiskSizes) = copy(
        db = maxOf(db, sizes.db),
        journal = maxOf(journal, sizes.journal),
        wal = maxOf(wal, sizes.wal),
        staging = maxOf(staging, sizes.staging),
    )
}

internal class DiskSizes(val db: Long, val journal: Long, val wal: Long, val staging: Long)

/**
 * Samples [probe] and the files of the run on its own daemon threads, so that it keeps sampling while the
 * measured work waits, and keeps the highest figure of every phase it was told about. The pages a process
 * holds take far longer to read than its heap does, so a second thread reads them and keeps their peaks.
 */
class Sampler(private val probe: Probe, private val database: Path, private val staging: Path) {

    private val lock = Any()
    private val phasePeaks = HashMap<String, Peak>()
    private val phasePages = HashMap<String, Long>()
    private var overall = Peak()
    private var pagesOverall: Long? = null
    private var disk = DiskPeaks(initialDb = size(database, null))
    private var ballast = 0L

    /** Whether the sampling thread read the heap since [start], and whether it measured the files once. Guarded by [lock]. */
    private var heapSampled = false
    private var diskSampled = false

    /** The phase that a figure belongs to. Every measurement of the recorded capacities sets it. */
    @Volatile
    private var phase = Phase(START)

    private class Phase(val name: String)

    @Volatile
    private var running = false
    private var thread: Thread? = null
    private var pagesThread: Thread? = null

    fun start() {
        synchronized(lock) {
            overall = Peak()
            pagesOverall = null
            phasePeaks.clear()
            phasePages.clear()
            disk = DiskPeaks(initialDb = size(database, null))
            heapSampled = false
            diskSampled = false
        }
        running = true
        thread = sampling("capacity-sampler", ::sampleUntilStopped)
        pagesThread = sampling("capacity-pages", ::readPagesUntilStopped)
    }

    private fun sampling(name: String, read: () -> Unit): Thread =
        Thread(read, name).also { sampler ->
            sampler.isDaemon = true
            sampler.start()
        }

    fun at(name: String) {
        phase = Phase(name)
    }

    /** Set once [stop] has told the sampling threads to end, before it waits for them. */
    internal val stopBegun = CountDownLatch(1)

    /**
     * Stops sampling, and returns once the sampling threads have ended, so nothing they read comes after. Every caller
     * that started the sampler must reach this. A run that ended before the sampling thread read the heap gets one
     * reading now, for its overall peak only. An interrupt while waiting is kept for the caller.
     */
    fun stop() {
        running = false
        val samplers = listOfNotNull(thread, pagesThread)
        thread = null
        pagesThread = null
        if (samplers.isEmpty()) return
        samplers.forEach(LockSupport::unpark)
        stopBegun.countDown()
        var interrupted = false
        for (sampler in samplers) {
            while (true) {
                try {
                    sampler.join()
                    break
                } catch (_: InterruptedException) {
                    interrupted = true
                }
            }
        }
        try {
            val (needsHeap, needsDisk) = synchronized(lock) { !heapSampled to !diskSampled }
            if (!needsHeap && !needsDisk) return
            val sample = if (needsHeap) runCatching { probe.sample() }.getOrNull() else null
            val sizes = if (needsDisk) sizes() else null
            synchronized(lock) {
                if (sample != null) overall = overall.higher(sample)
                if (sizes != null) disk = disk.higher(sizes)
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    /** Says how much of the heap the run holds above its class, so that every peak carries it. */
    fun holds(bytes: Long) = synchronized(lock) { ballast = bytes }

    fun peaks(): Map<String, Peak> = synchronized(lock) {
        buildMap {
            put(ALL, overall.higher(ballast).higherPages(pagesOverall))
            for (name in phasePeaks.keys + phasePages.keys) {
                put(name, (phasePeaks[name] ?: Peak()).higher(ballast).higherPages(phasePages[name]))
            }
        }
    }

    fun disk(): DiskPeaks = synchronized(lock) { disk }

    private fun sampleUntilStopped() {
        while (running) {
            val observedPhase = phase
            val sample = runCatching { probe.sample() }.getOrNull()
            val stayedInPhase = phase === observedPhase
            val sizes = sizes()
            synchronized(lock) {
                if (sample != null) {
                    heapSampled = true
                    overall = overall.higher(sample)
                    if (stayedInPhase) phasePeaks[observedPhase.name] = (phasePeaks[observedPhase.name] ?: Peak()).higher(sample)
                }
                diskSampled = true
                disk = disk.higher(sizes)
            }
            LockSupport.parkNanos(INTERVAL_NANOS)
        }
    }

    /** Reads the pages that the process holds, whose reading would otherwise stall the cheap figures. */
    private fun readPagesUntilStopped() {
        while (running) {
            val observedPhase = phase
            val read = runCatching { probe.pages() }.getOrNull()
            val stayedInPhase = phase === observedPhase
            if (read != null) {
                synchronized(lock) {
                    pagesOverall = maxOf(pagesOverall ?: read, read)
                    if (stayedInPhase) phasePages[observedPhase.name] = maxOf(phasePages[observedPhase.name] ?: read, read)
                }
            }
            LockSupport.parkNanos(PAGES_INTERVAL_NANOS)
        }
    }

    private fun sizes() = DiskSizes(
        size(database, null),
        size(database, "-journal"),
        size(database, "-wal"),
        directorySize(),
    )

    private fun directorySize(): Long = try {
        Files.newDirectoryStream(staging).use { entries -> entries.sumOf { it.fileSize() } }
    } catch (_: Exception) {
        0L
    }

    private fun Path.fileSize(): Long = try {
        Files.size(this)
    } catch (_: NoSuchFileException) {
        0L
    } catch (_: Exception) {
        0L
    }

    private fun size(path: Path, suffix: String?): Long =
        if (suffix == null) path.fileSize() else path.resolveSibling("${path.fileName}$suffix").fileSize()

    companion object {
        const val ALL = "all"
        const val START = "start"

        private const val INTERVAL_NANOS = 20_000_000L

        /** The pages need the kernel, so they are read far less often than the heap. */
        private const val PAGES_INTERVAL_NANOS = 250_000_000L
    }
}
