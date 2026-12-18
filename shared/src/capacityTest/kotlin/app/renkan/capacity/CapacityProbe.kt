package app.renkan.capacity

import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.util.concurrent.locks.LockSupport

/** What the platform can say about memory at one moment. A figure it cannot read is null. */
data class MemorySample(val javaUsed: Long, val nativeBytes: Long? = null, val pssOrRssBytes: Long? = null)

/** The heaps a platform tells apps apart by, in MiB, or null for the one it names none of. */
data class MemoryClasses(val memoryClassMiB: Long? = null, val largeMemoryClassMiB: Long? = null)

/** What only the platform knows how to read. [sample] must return quickly and never wait for a lock. */
interface Probe {
    /** Where the run happened, named in its result. */
    val platform: String

    val memoryClasses: MemoryClasses get() = MemoryClasses()

    fun sample(): MemorySample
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

    init {
        var taken = 0L
        while (taken + BLOCK_BYTES <= bytes) {
            blocks += try {
                ByteArray(BLOCK_BYTES.toInt())
            } catch (_: OutOfMemoryError) {
                break
            }
            taken += BLOCK_BYTES
        }
        this.bytes = taken
    }

    /** Lets the heap go, which a run that has run out of it needs before it can record anything. */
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
        higher(pssOrRssBytes, sample.pssOrRssBytes),
        ballastBytes,
    )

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
 * Samples [probe] and the files of the run on its own daemon thread, so that it keeps sampling while the
 * measured work waits, and keeps the highest figure of every phase it was told about.
 */
class Sampler(private val probe: Probe, private val database: Path, private val staging: Path) {

    private val lock = Any()
    private val phasePeaks = HashMap<String, Peak>()
    private var overall = Peak()
    private var disk = DiskPeaks(initialDb = size(database, null))
    private var ballast = 0L

    /** The phase that a figure belongs to. Every measurement of the recorded capacities sets it. */
    @Volatile
    private var phase = START

    @Volatile
    private var running = false
    private var thread: Thread? = null

    fun start() {
        synchronized(lock) {
            overall = Peak()
            phasePeaks.clear()
            disk = DiskPeaks(initialDb = size(database, null))
        }
        running = true
        thread = Thread({ sampleUntilStopped() }, "capacity-sampler").also { sampler ->
            sampler.isDaemon = true
            sampler.start()
        }
    }

    fun at(name: String) {
        phase = name
    }

    /** Stops sampling. Every caller that started the sampler must reach this. */
    fun stop() {
        running = false
        val sampler = thread ?: return
        thread = null
        LockSupport.unpark(sampler)
        runCatching { sampler.join(5_000) }
    }

    /** Says how much of the heap the run holds above its class, so that every peak carries it. */
    fun holds(bytes: Long) = synchronized(lock) { ballast = bytes }

    fun peaks(): Map<String, Peak> = synchronized(lock) {
        buildMap {
            put(ALL, overall.higher(ballast))
            for ((name, peak) in phasePeaks) put(name, peak.higher(ballast))
        }
    }

    fun disk(): DiskPeaks = synchronized(lock) { disk }

    private fun sampleUntilStopped() {
        while (running) {
            val sample = runCatching { probe.sample() }.getOrNull()
            val sizes = sizes()
            synchronized(lock) {
                if (sample != null) {
                    overall = overall.higher(sample)
                    phasePeaks[phase] = (phasePeaks[phase] ?: Peak()).higher(sample)
                }
                disk = disk.higher(sizes)
            }
            LockSupport.parkNanos(INTERVAL_NANOS)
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
    }
}
