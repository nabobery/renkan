package app.renkan.source

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Properties
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.inputStream
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** The executable of Virtualization.framework's per-VM service, which launchd starts for the owner's VM. */
internal const val VZ_SERVICE = "/System/Library/Frameworks/Virtualization.framework/Versions/A/XPCServices/" +
    "com.apple.Virtualization.VirtualMachine.xpc/Contents/MacOS/com.apple.Virtualization.VirtualMachine"

/**
 * How far a process start time may sit before the wall clock Renkan read just before it started an owner. It
 * covers the millisecond the table rounds away and small clock corrections, and only widens what counts as ours.
 */
internal val CLOCK_MARGIN: Duration = 2.seconds

/**
 * What the macOS guest needs: the signed [owner], the guest's [kernel] and read-only [root], and a [state]
 * directory that holds only the guest's record and each run's scratch directory.
 */
internal class MacGuest(val owner: Path, val kernel: Path, val root: Path, val state: Path) {
    internal val runs: Path get() = state.resolve("runs")
    internal val record: Path get() = state.resolve("run.json")
}

/** The owner as the system started it. Its reports are the owner's JSON lines on its error stream. */
internal interface OwnerProcess {
    val pid: Long
    val input: InputStream
    val output: OutputStream
    val reports: InputStream

    fun kill()

    fun waitFor(timeout: Duration): Boolean
}

internal fun interface OwnerSpawner {
    /** Starts [command] with no environment, or throws [IOException]. */
    fun spawn(command: List<String>): OwnerProcess
}

internal object SystemOwnerSpawner : OwnerSpawner {
    override fun spawn(command: List<String>): OwnerProcess {
        val builder = ProcessBuilder(command)
        builder.environment().clear()
        val process = builder.start()
        return object : OwnerProcess {
            override val pid = process.pid()
            override val input: InputStream = process.inputStream
            override val output: OutputStream = process.outputStream
            override val reports: InputStream = process.errorStream

            override fun kill() {
                process.destroyForcibly()
            }

            override fun waitFor(timeout: Duration) = process.waitFor(timeout.inWholeMilliseconds, TimeUnit.MILLISECONDS)
        }
    }
}

/**
 * One source run as [GuestLedger] keeps it, so that a later start of Renkan can account for it. [notBefore] is
 * the wall clock, less [CLOCK_MARGIN], just before the owner started: no process of this run started earlier.
 */
internal data class GuestRun(val directory: String, val notBefore: Instant, val owner: ProcessFacts? = null, val vm: ProcessFacts? = null)

/** The record of the run that may still be going, in one file that is replaced whole. */
internal class GuestLedger(private val file: Path) {
    /** The run left in the record, or null when there is none. Throws [IOException] when the record cannot be read. */
    fun read(): GuestRun? {
        if (!file.exists()) return null
        return try {
            val run = Properties().apply { file.inputStream().use(::load) }
            require(run.getProperty("version") == "1")
            GuestRun(
                directory = run.getProperty("directory").also(::requireRunName),
                notBefore = Instant.ofEpochMilli(run.getProperty("notBefore").toLong()),
                owner = facts(run, "owner"),
                vm = facts(run, "vm"),
            )
        } catch (failure: RuntimeException) {
            throw IOException("The record of an earlier guest cannot be read.", failure)
        }
    }

    fun write(run: GuestRun) {
        val record = Properties()
        record["version"] = "1"
        record["directory"] = run.directory
        record["notBefore"] = run.notBefore.toEpochMilli().toString()
        run.owner?.let { put(record, "owner", it) }
        run.vm?.let { put(record, "vm", it) }
        val text = java.io.StringWriter().also { record.store(it, null) }.toString()
        val partial = file.resolveSibling(file.fileName.toString() + ".partial")
        FileChannel.open(partial, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE).use { channel ->
            val bytes = ByteBuffer.wrap(text.encodeToByteArray())
            while (bytes.hasRemaining()) channel.write(bytes)
            channel.force(true)
        }
        try {
            Files.move(partial, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (failure: AtomicMoveNotSupportedException) {
            throw IOException("The guest's record cannot be replaced whole.", failure)
        }
    }

    fun clear() {
        Files.deleteIfExists(file)
    }

    private fun put(record: Properties, name: String, facts: ProcessFacts) {
        record["$name.pid"] = facts.pid.toString()
        record["$name.start"] = facts.start.toEpochMilli().toString()
        record["$name.command"] = facts.command
    }

    private fun facts(record: Properties, name: String): ProcessFacts? {
        val pid = record.getProperty("$name.pid") ?: return null
        return ProcessFacts(pid.toLong(), Instant.ofEpochMilli(record.getProperty("$name.start").toLong()), record.getProperty("$name.command")!!)
    }
}

private fun requireRunName(name: String) = require(Regex("run-[0-9a-f-]{36}").matches(name))

/**
 * The fields of one report line from the owner, a flat JSON object of strings and numbers, or null for any other
 * line. The owner is Renkan's own signed code, and nothing the guest sends reaches its error stream.
 */
internal fun ownerReport(line: String): Map<String, String>? {
    val fields = mutableMapOf<String, String>()
    var at = 0

    fun skipSpace() {
        while (at < line.length && line[at].isWhitespace()) at++
    }

    fun string(): String? {
        if (line.getOrNull(at) != '"') return null
        val text = StringBuilder()
        at++
        while (at < line.length) {
            val next = line[at++]
            when {
                next == '"' -> return text.toString()
                next != '\\' -> text.append(next)
                at < line.length && line[at] in "\"\\/" -> text.append(line[at++])
                else -> return null
            }
        }
        return null
    }

    skipSpace()
    if (line.getOrNull(at++) != '{') return null
    while (true) {
        skipSpace()
        if (line.getOrNull(at) == '}' && fields.isEmpty()) break
        val key = string() ?: return null
        skipSpace()
        if (line.getOrNull(at++) != ':') return null
        skipSpace()
        val value = if (line.getOrNull(at) == '"') string() ?: return null else {
            val from = at
            while (at < line.length && (line[at].isDigit() || line[at] in "-.eE+")) at++
            line.substring(from, at).takeIf { it.isNotEmpty() } ?: return null
        }
        fields[key] = value
        skipSpace()
        when (line.getOrNull(at++)) {
            ',' -> continue
            '}' -> break
            else -> return null
        }
    }
    skipSpace()
    return fields.takeIf { at == line.length }
}

/** Removes [path] and everything under it without following links. What cannot be removed stays. */
private fun removeTree(path: Path) {
    try {
        Files.walkFileTree(
            path,
            object : SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, attributes: BasicFileAttributes): FileVisitResult {
                    Files.deleteIfExists(file)
                    return FileVisitResult.CONTINUE
                }

                override fun postVisitDirectory(directory: Path, failure: IOException?): FileVisitResult {
                    Files.deleteIfExists(directory)
                    return FileVisitResult.CONTINUE
                }
            },
        )
    } catch (_: NoSuchFileException) {
    } catch (_: IOException) {
        // Whoever removes scratch checks afterwards whether it is gone.
    }
}

/**
 * Starts the macOS guest's owner for one source run. Before it does, it accounts for any run an earlier start of
 * Renkan left: it ends that run's owner if it is still the same process, waits for the owner and its VM to be gone,
 * and removes every run's scratch. While any of that stays unconfirmed, it throws [IOException] and starts nothing.
 *
 * It starts owners only on an arm64 host whose macOS version is in [verified].
 */
internal class MacGuestLauncher(
    private val guest: MacGuest,
    private val verified: Set<String>,
    private val table: ProcessTable = SystemProcessTable,
    private val spawner: OwnerSpawner = SystemOwnerSpawner,
    private val limits: HelperLimits = HelperLimits(),
    private val host: String = System.getProperty("os.version"),
    private val architecture: String = System.getProperty("os.arch"),
    private val clock: () -> Instant = Instant::now,
) : HelperLauncher {
    private val ledger = GuestLedger(guest.record)

    override fun start(): HelperProcess {
        if (architecture != "aarch64" || host !in verified) throw IOException("The guest has not been verified on macOS $host ($architecture).")
        recover()
        val run = GuestRun("run-${UUID.randomUUID()}", clock().minusMillis(CLOCK_MARGIN.inWholeMilliseconds))
        ledger.write(run)
        val directory = guest.runs.resolve(run.directory)
        Files.createDirectory(directory)
        val process = try {
            spawner.spawn(
                listOf(
                    guest.owner.toString(), "--kernel", guest.kernel.toString(), "--root", guest.root.toString(),
                    "--scratch", directory.resolve("scratch.img").toString(),
                ),
            )
        } catch (failure: IOException) {
            removeTree(directory)
            ledger.clear()
            throw failure
        }
        val started = run.copy(owner = table.find(process.pid))
        ledger.write(started)
        return MacGuestProcess(process, started, directory)
    }

    /** Accounts for the run an earlier start left, then removes every run's scratch. */
    private fun recover() {
        Files.createDirectories(guest.runs)
        ledger.read()?.let { earlier ->
            earlier.owner?.let { owner -> if (table.find(owner.pid) == owner) table.kill(owner) }
            val deadline = TimeSource.Monotonic.markNow() + limits.exitConfirm
            while (!ownerGone(earlier) || !vmGone(earlier.vm, earlier.notBefore)) {
                if (deadline.hasPassedNow()) throw IOException("A guest from an earlier run may still be running.")
                Thread.sleep(POLL.inWholeMilliseconds)
            }
        }
        guest.runs.listDirectoryEntries().forEach(::removeTree)
        if (guest.runs.listDirectoryEntries().isNotEmpty()) throw IOException("Scratch from an earlier run is still there.")
        ledger.clear()
    }

    private fun ownerGone(run: GuestRun): Boolean = run.owner?.let { table.find(it.pid) != it }
        ?: table.running(guest.owner.toRealPath().toString()).none { !it.start.isBefore(run.notBefore) }

    /**
     * Whether the run's VM is gone. Once the owner named it, that process must be gone. Before then, any VZ service
     * that started during the run may be its VM, so none may be left.
     */
    private fun vmGone(vm: ProcessFacts?, notBefore: Instant): Boolean = vm?.let { table.find(it.pid) != it }
        ?: table.running(VZ_SERVICE).none { !it.start.isBefore(notBefore) }

    /**
     * One owner and its VM. Its [input] stays shut until the owner has named its VM and that process checks out, so
     * no frame reaches the guest from a run whose VM nobody could account for.
     */
    private inner class MacGuestProcess(private val owner: OwnerProcess, started: GuestRun, private val directory: Path) : HelperProcess {
        @Volatile
        private var run = started
        private val attribution = CompletableFuture<ProcessFacts>()
        private val reportsEnded = CountDownLatch(1)

        override val pid: Long get() = owner.pid
        override val output: OutputStream get() = owner.output
        override val input: InputStream = object : InputStream() {
            override fun read(): Int = attributed().let { owner.input.read() }

            override fun read(buffer: ByteArray, offset: Int, length: Int): Int = attributed().let { owner.input.read(buffer, offset, length) }

            override fun close() = owner.input.close()
        }

        init {
            thread(isDaemon = true, name = "Renkan guest owner reports") {
                try {
                    owner.reports.bufferedReader().useLines { lines -> lines.forEach(::report) }
                } catch (_: IOException) {
                } finally {
                    attribution.completeExceptionally(IOException("The owner ended before it named its VM."))
                    reportsEnded.countDown()
                }
            }
        }

        private fun attributed(): ProcessFacts = try {
            attribution.get()
        } catch (failure: ExecutionException) {
            throw failure.cause as? IOException ?: IOException(failure.cause)
        }

        private fun report(line: String) {
            val report = ownerReport(line) ?: return
            when (report["event"]) {
                "attributed" -> name(report)
                "attribution-failed" -> attribution.completeExceptionally(IOException("The owner could not name its VM."))
            }
        }

        private fun name(report: Map<String, String>) {
            if (attribution.isDone) return
            val found = runCatching {
                val pid = report.getValue("vm").toLong()
                val start = Instant.ofEpochSecond(report.getValue("vmStartSec").toLong(), report.getValue("vmStartUsec").toLong() * 1000)
                table.find(pid)?.takeIf { facts ->
                    facts.command == VZ_SERVICE && facts.start == start.truncatedTo(ChronoUnit.MILLIS) &&
                        !facts.start.isBefore(run.notBefore) && run.owner?.let { !facts.start.isBefore(it.start) } != false
                }
            }.getOrNull()
            if (found == null) {
                attribution.completeExceptionally(IOException("The VM the owner named is not one it started."))
                return
            }
            run = run.copy(vm = found)
            try {
                ledger.write(run)
                attribution.complete(found)
            } catch (failure: IOException) {
                attribution.completeExceptionally(failure)
            }
        }

        override fun killTree() = owner.kill()

        override fun awaitExit(timeout: Duration): Boolean {
            val deadline = TimeSource.Monotonic.markNow() + timeout
            if (!owner.waitFor(timeout)) return false
            // A report the owner wrote before it ended may still be on its way.
            if (!reportsEnded.await((-deadline.elapsedNow()).inWholeMilliseconds.coerceAtLeast(0), TimeUnit.MILLISECONDS)) return false
            val vm = if (attribution.isCompletedExceptionally) null else attribution.getNow(null)
            while (!vmGone(vm, run.notBefore)) {
                if (deadline.hasPassedNow()) return false
                Thread.sleep(POLL.inWholeMilliseconds)
            }
            removeTree(directory)
            if (directory.exists()) return false
            ledger.clear()
            return true
        }
    }

    private companion object {
        val POLL = 5.milliseconds
    }
}
