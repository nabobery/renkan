package app.renkan.source

import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.CharacterCodingException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.OpenOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.PosixFileAttributes
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Properties
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread
import kotlin.io.path.name
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/** The executable of Virtualization.framework's per-VM service, which launchd starts for the owner's VM. */
internal const val VZ_SERVICE = "/System/Library/Frameworks/Virtualization.framework/Versions/A/XPCServices/" +
    "com.apple.Virtualization.VirtualMachine.xpc/Contents/MacOS/com.apple.Virtualization.VirtualMachine"

/**
 * How far the wall clock may drift from the monotonic clock during a run before the run's process inventory is no
 * longer trusted. Process start times come from the wall clock, so a step could make a new process look like one
 * that was already there.
 */
internal val CLOCK_TOLERANCE: Duration = 2.seconds

/**
 * What the macOS guest needs: the signed [owner], the guest's [kernel] and read-only [root], and a [state]
 * directory that holds only the ledger's lock, one record per run and each run's scratch directory.
 */
internal class MacGuest(val owner: Path, val kernel: Path, val root: Path, val state: Path) {
    internal val runs: Path get() = state.resolve(RUNS)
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
 * One source run as [GuestLedger] keeps it, so that a later start of Renkan can account for it. [began] is the wall
 * clock just before the run took its inventories. [ownersBefore] and [vmsBefore] are the processes that ran the
 * owner's executable or the VZ service, or whose executable the table did not show, before the owner started: none
 * of them is this run's.
 */
internal data class GuestRun(
    val directory: String,
    val began: Instant,
    val ownersBefore: Set<ProcessId>,
    val vmsBefore: Set<ProcessId>,
    val owner: ProcessFacts? = null,
    val vm: ProcessFacts? = null,
    val vmPidVersion: Int? = null,
) {
    /** Throws [IOException] unless this record could have come from a start with [ownerCommand]. */
    fun requireConsistent(ownerCommand: String) {
        val consistent = RUN_NAME.matches(directory) &&
            owner?.let { it.command == ownerCommand && it.id !in ownersBefore } != false &&
            vm?.let { it.command == VZ_SERVICE && it.id !in vmsBefore && owner != null && !it.start.isBefore(owner.start) } != false &&
            (vm == null) == (vmPidVersion == null)
        if (!consistent) throw IOException("The record of guest run $directory is inconsistent.")
    }
}

/**
 * The guest's state directory, anchored where it first resolved. It holds a lock file that serializes every change
 * across Renkan's launchers and processes, one record per run, each replaced whole, and each run's scratch
 * directory under [RUNS]. A run writes and removes only its own record. The directory and everything in it must
 * belong to Renkan's user, be writable by nobody else and contain no links.
 */
internal open class GuestLedger(private val configured: Path) {
    @Volatile
    private var anchored: Path? = null

    /** The anchored directory, once it still resolves there and checks out. */
    private fun root(): Path {
        val real = configured.toRealPath()
        val root = anchored ?: real.also { anchored = it }
        if (real != root) throw IOException("The guest's state directory moved.")
        requirePrivate(root, directory = true)
        return root
    }

    private fun runs(root: Path): Path {
        val runs = root.resolve(RUNS)
        if (!present(runs)) Files.createDirectory(runs, PosixFilePermissions.asFileAttribute(PRIVATE_DIRECTORY))
        requirePrivate(runs, directory = true)
        return runs
    }

    /**
     * Runs [block] while this JVM and every other process hold the ledger. Throws [IOException] instead when
     * [deadline] passes before both locks are held.
     */
    open fun <T> locked(deadline: TimeMark, block: () -> T): T {
        val root = root()
        val local = LOCKS.computeIfAbsent(root) { ReentrantLock() }
        if (!local.tryLock(remaining(deadline).inWholeMilliseconds, TimeUnit.MILLISECONDS)) throw IOException("The guest's ledger stayed busy.")
        try {
            val file = root.resolve(LOCK)
            FileChannel.open(file, setOf<OpenOption>(CREATE, READ, WRITE, NOFOLLOW_LINKS), PosixFilePermissions.asFileAttribute(PRIVATE_FILE)).use { channel ->
                requirePrivate(file, directory = false)
                var held = channel.tryLock()
                while (held == null) {
                    if (deadline.hasPassedNow()) throw IOException("Another process held the guest's ledger.")
                    Thread.sleep(POLL.inWholeMilliseconds)
                    held = channel.tryLock()
                }
                return held.use {
                    if (deadline.hasPassedNow()) throw IOException("The guest's ledger was taken after its deadline.")
                    block()
                }
            }
        } finally {
            local.unlock()
        }
    }

    /** Every run left in the ledger, after checking that the state holds nothing else. */
    open fun records(): List<GuestRun> {
        val root = root()
        val runs = mutableListOf<GuestRun>()
        Files.newDirectoryStream(root).use { entries ->
            for (entry in entries) {
                val name = entry.name
                when {
                    name == LOCK -> requirePrivate(entry, directory = false)
                    name == RUNS -> requirePrivate(entry, directory = true)
                    RECORD.matches(name) -> runs += read(entry).also { if (recordName(it) != name) throw IOException("The record $name names another run.") }
                    PARTIAL.matches(name) -> requirePrivate(entry, directory = false)
                    else -> throw IOException("The guest's state directory holds an unexpected entry, $name.")
                }
            }
        }
        val recorded = runs.map { it.directory }.toSet()
        Files.newDirectoryStream(runs(root)).use { entries ->
            for (entry in entries) {
                if (entry.name !in recorded) throw IOException("The scratch directory ${entry.name} belongs to no recorded run.")
                scratchIn(entry)
            }
        }
        return runs
    }

    /** Removes partial records, which only an interrupted write leaves and which nothing reads. Call it while [locked]. */
    fun removePartials() {
        val root = root()
        Files.newDirectoryStream(root) { PARTIAL.matches(it.name) }.use { entries ->
            for (entry in entries) {
                requirePrivate(entry, directory = false)
                Files.delete(entry)
            }
        }
    }

    /** Writes [run] as a new record. */
    fun create(run: GuestRun) = replace(null, run)

    /** Replaces the record of [previous] with [next], provided the record still holds [previous]. Call it while [locked]. */
    fun replace(previous: GuestRun?, next: GuestRun) {
        val root = root()
        val file = root.resolve(recordName(next))
        val current = if (present(file)) read(file) else null
        if (current != previous) throw IOException("The record of guest run ${next.directory} changed.")
        val partial = root.resolve(recordName(next) + PARTIAL_SUFFIX)
        FileChannel.open(partial, setOf<OpenOption>(CREATE_NEW, WRITE, NOFOLLOW_LINKS), PosixFilePermissions.asFileAttribute(PRIVATE_FILE)).use { channel ->
            try {
                val bytes = ByteBuffer.wrap(encode(next).toByteArray(Charsets.UTF_8))
                while (bytes.hasRemaining()) channel.write(bytes)
                channel.force(true)
                Files.move(partial, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (failure: IOException) {
                Files.deleteIfExists(partial)
                throw if (failure is AtomicMoveNotSupportedException) IOException("The guest's record cannot be replaced whole.", failure) else failure
            }
        }
    }

    /** Creates [run]'s empty scratch directory. */
    fun createScratch(run: GuestRun): Path =
        Files.createDirectory(runs(root()).resolve(run.directory), PosixFilePermissions.asFileAttribute(PRIVATE_DIRECTORY))

    /**
     * Removes [run]'s scratch directory and then its record, or throws [IOException] and keeps what is left, also
     * when it cannot tell whether the scratch directory is there. Call it while [locked].
     */
    open fun remove(run: GuestRun) {
        val root = root()
        val directory = runs(root).resolve(run.directory)
        if (present(directory)) {
            scratchIn(directory)?.let(Files::delete)
            Files.delete(directory)
        }
        Files.deleteIfExists(root.resolve(recordName(run)))
    }

    /** The scratch disk in a run's [directory], or null when there is none. Throws [IOException] on anything else. */
    private fun scratchIn(directory: Path): Path? {
        if (!RUN_NAME.matches(directory.name)) throw IOException("Unexpected scratch entry ${directory.name}.")
        requirePrivate(directory, directory = true)
        var scratch: Path? = null
        Files.newDirectoryStream(directory).use { entries ->
            for (entry in entries) {
                val attributes = Files.readAttributes(entry, PosixFileAttributes::class.java, NOFOLLOW_LINKS)
                if (entry.name != SCRATCH || !attributes.isRegularFile) throw IOException("Unexpected scratch entry ${directory.name}/${entry.name}.")
                scratch = entry
            }
        }
        return scratch
    }

    /**
     * Whether [path] is there, not following a link. Only the system saying that no such file exists counts as
     * absent; any other failure to tell throws.
     */
    private fun present(path: Path): Boolean = try {
        Files.readAttributes(path, PosixFileAttributes::class.java, NOFOLLOW_LINKS)
        true
    } catch (_: NoSuchFileException) {
        false
    }

    /** Reads a record as UTF-8, the encoding [encode]'s text is written in, refusing bytes that are not. */
    private fun read(file: Path): GuestRun {
        requirePrivate(file, directory = false)
        return try {
            val record = Properties()
            InputStreamReader(Files.newInputStream(file, NOFOLLOW_LINKS), Charsets.UTF_8.newDecoder()).use(record::load)
            require(record.getProperty("version") == "2")
            require(record.stringPropertyNames().all { it in FIELDS })
            val vm = facts(record, "vm")
            GuestRun(
                directory = record.getProperty("directory").also { require(RUN_NAME.matches(it)) },
                began = Instant.ofEpochMilli(record.getProperty("began").toLong()),
                ownersBefore = ids(record.getProperty("ownersBefore")),
                vmsBefore = ids(record.getProperty("vmsBefore")),
                owner = facts(record, "owner"),
                vm = vm,
                vmPidVersion = record.getProperty("vm.pidVersion")?.toInt(),
            )
        } catch (failure: RuntimeException) {
            throw IOException("The record ${file.name} cannot be read.", failure)
        } catch (failure: CharacterCodingException) {
            throw IOException("The record ${file.name} cannot be read.", failure)
        }
    }

    private fun encode(run: GuestRun): String {
        val record = Properties()
        record["version"] = "2"
        record["directory"] = run.directory
        record["began"] = run.began.toEpochMilli().toString()
        record["ownersBefore"] = run.ownersBefore.joinToString(",") { "${it.pid}:${it.start.toEpochMilli()}" }
        record["vmsBefore"] = run.vmsBefore.joinToString(",") { "${it.pid}:${it.start.toEpochMilli()}" }
        run.owner?.let { put(record, "owner", it) }
        run.vm?.let { put(record, "vm", it) }
        run.vmPidVersion?.let { record["vm.pidVersion"] = it.toString() }
        return java.io.StringWriter().also { record.store(it, null) }.toString()
    }

    private fun put(record: Properties, name: String, facts: ProcessFacts) {
        record["$name.pid"] = facts.pid.toString()
        record["$name.start"] = facts.start.toEpochMilli().toString()
        record["$name.command"] = facts.command
    }

    private fun facts(record: Properties, name: String): ProcessFacts? {
        val fields = listOf("pid", "start", "command").map { record.getProperty("$name.$it") }
        if (fields.all { it == null }) return null
        val (pid, start, command) = fields.map { requireNotNull(it) }
        return ProcessFacts(pid.toLong(), Instant.ofEpochMilli(start.toLong()), command)
    }

    private fun ids(text: String): Set<ProcessId> = if (text.isEmpty()) emptySet() else text.split(',').map { item ->
        val (pid, start) = item.split(':').also { require(it.size == 2) }
        ProcessId(pid.toLong(), Instant.ofEpochMilli(start.toLong()))
    }.toSet()

    private fun recordName(run: GuestRun) = run.directory + RECORD_SUFFIX

    private companion object {
        val LOCKS = ConcurrentHashMap<Path, ReentrantLock>()
        val USER: String = System.getProperty("user.name")
        val PRIVATE_DIRECTORY: Set<PosixFilePermission> = PosixFilePermissions.fromString("rwx------")
        val PRIVATE_FILE: Set<PosixFilePermission> = PosixFilePermissions.fromString("rw-------")
        const val LOCK = "lock"
        const val SCRATCH = "scratch.img"
        const val RECORD_SUFFIX = ".record"
        const val PARTIAL_SUFFIX = ".partial"
        val RECORD = Regex("run-[0-9a-f-]{36}\\.record")
        val PARTIAL = Regex("run-[0-9a-f-]{36}\\.record\\.partial")
        val FIELDS = setOf(
            "version", "directory", "began", "ownersBefore", "vmsBefore", "owner.pid", "owner.start", "owner.command",
            "vm.pid", "vm.start", "vm.command", "vm.pidVersion",
        )

        /** Throws [IOException] unless [path] is a directory or regular file, not a link, of Renkan's user, that only that user can write. */
        fun requirePrivate(path: Path, directory: Boolean) {
            val attributes = Files.readAttributes(path, PosixFileAttributes::class.java, NOFOLLOW_LINKS)
            val kind = if (directory) attributes.isDirectory else attributes.isRegularFile
            val shared = PosixFilePermission.GROUP_WRITE in attributes.permissions() || PosixFilePermission.OTHERS_WRITE in attributes.permissions()
            if (!kind || attributes.isSymbolicLink || attributes.owner().name != USER || shared) {
                throw IOException("${path.name} in the guest's state is not a private ${if (directory) "directory" else "file"} of $USER.")
            }
        }
    }
}

private const val RUNS = "runs"
private val RUN_NAME = Regex("run-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
private val POLL = 5.milliseconds

private fun remaining(deadline: TimeMark): Duration = (-deadline.elapsedNow()).coerceAtLeast(Duration.ZERO)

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

/**
 * Starts the macOS guest's owner for one source run. Before it does, it accounts for every run the ledger holds: it
 * waits for each run's owner and VM to be gone and removes each run's scratch and record. It never signals a process
 * it knows only from a record. An owner ends itself once its parent has exited, so a run left by an earlier app goes
 * on its own. While any of that stays unconfirmed at [HelperLimits.exitConfirm] from the start's call, it throws
 * [IOException], keeps the records and starts nothing. It signals only an owner it spawned itself, through that
 * process's handle.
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
    private val time: TimeSource = TimeSource.Monotonic,
    private val ledger: GuestLedger = GuestLedger(guest.state),
) : HelperLauncher {
    @Volatile
    private var ownerCommand: String? = null

    /** The owner this launcher was configured with, resolved once. */
    private fun ownerCommand(): String = ownerCommand ?: guest.owner.toRealPath().toString().also { ownerCommand = it }

    override fun start(): HelperProcess {
        val deadline = time.markNow() + limits.exitConfirm
        if (architecture != "aarch64" || host !in verified) throw IOException("The guest has not been verified on macOS $host ($architecture).")
        val ownerCommand = ownerCommand()
        return ledger.locked(deadline) {
            recover(ownerCommand, deadline)
            if (deadline.hasPassedNow()) throw IOException("The ledger was accounted for after the start's deadline.")
            val began = time.markNow()
            val run = GuestRun(
                "run-${UUID.randomUUID()}", clock().truncatedTo(ChronoUnit.MILLIS),
                ownersBefore = inventory(ownerCommand), vmsBefore = inventory(VZ_SERVICE),
            )
            ledger.create(run)
            val directory = try {
                ledger.createScratch(run)
            } catch (failure: IOException) {
                ledger.remove(run)
                throw failure
            }
            val process = try {
                spawner.spawn(
                    listOf(
                        guest.owner.toString(), "--kernel", guest.kernel.toString(), "--root", guest.root.toString(),
                        "--scratch", directory.resolve("scratch.img").toString(),
                    ),
                )
            } catch (failure: IOException) {
                ledger.remove(run)
                throw failure
            }
            try {
                val facts = (table.observe(process.pid) as? Observation.Running)?.facts?.takeIf { it.command == ownerCommand }
                    ?: throw IOException("The owner that started cannot be identified.")
                val started = run.copy(owner = facts)
                ledger.replace(run, started)
                MacGuestProcess(process, started, began)
            } catch (failure: Exception) {
                abandon(process, run, began, failure)
            }
        }
    }

    /**
     * Ends an owner that started but could not be taken on, as the supervisor would: closes its input, waits for a
     * graceful end, then kills it. Removes the run's record only once the owner and any VM it may have started are
     * confirmed gone. Always throws.
     */
    private fun abandon(process: OwnerProcess, run: GuestRun, began: TimeMark, failure: Exception): Nothing {
        runCatching { process.output.close() }
        val deadline = time.markNow() + limits.gracefulEnd + limits.exitConfirm
        if (!process.waitFor(limits.gracefulEnd)) process.kill()
        val confirmed = process.waitFor(remaining(deadline)) && settled(deadline) { vmPresence(run, null, began) }
        if (confirmed) runCatching { ledger.remove(run) }
        throw IOException("The guest's owner could not be taken on.", failure)
    }

    /**
     * Accounts for every run the ledger holds, signalling none of them and waiting no later than [deadline] for them
     * to be gone. Call it while the ledger is locked, and check [deadline] once it returns.
     */
    private fun recover(ownerCommand: String, deadline: TimeMark) {
        val earlier = ledger.records()
        ledger.removePartials()
        if (earlier.isEmpty()) return
        earlier.forEach { it.requireConsistent(ownerCommand) }
        if (earlier.any { clock().isBefore(it.began) }) throw IOException("The clock is behind an earlier guest run.")
        val gone = settled(deadline) {
            earlier.map { run -> combine(ownerPresence(run, ownerCommand), vmPresence(run, run.vm, began = null)) }.reduce(::combine)
        }
        if (!gone) throw IOException("A guest from an earlier run may still be running.")
        earlier.forEach(ledger::remove)
    }

    /**
     * Polls [presence] until it says [Presence.Gone], and returns true only when an observation that said so ended
     * before [deadline].
     */
    private fun settled(deadline: TimeMark, presence: () -> Presence): Boolean {
        while (true) {
            if (deadline.hasPassedNow()) return false
            val observed = presence()
            if (deadline.hasPassedNow()) return false
            if (observed == Presence.Gone) return true
            Thread.sleep(minOf(POLL, remaining(deadline)).inWholeMilliseconds)
        }
    }

    private fun inventory(command: String): Set<ProcessId> = table.running(command)?.all ?: throw IOException("The process table could not be read whole.")

    private fun ownerPresence(run: GuestRun, ownerCommand: String): Presence =
        run.owner?.let { table.observe(it.pid).presenceOf(it) } ?: newProcesses(ownerCommand, run.ownersBefore)

    /**
     * Whether the run's VM is gone. Once the owner named it, that process must be gone. Before then, any process
     * that runs the VZ service, or whose executable the table does not show, and that was not there before the
     * owner started, may be its VM, so none may be left. With [began], the monotonic time the run took its
     * inventories in this process, a wall clock that drifted from it settles nothing.
     */
    private fun vmPresence(run: GuestRun, vm: ProcessFacts?, began: TimeMark?): Presence {
        if (vm != null) return table.observe(vm.pid).presenceOf(vm)
        if (began != null && !steady(run, began)) return Presence.Unknown
        return newProcesses(VZ_SERVICE, run.vmsBefore)
    }

    private fun newProcesses(command: String, before: Set<ProcessId>): Presence {
        val now = table.running(command) ?: return Presence.Unknown
        return when {
            (now.unreadable - before).isNotEmpty() -> Presence.Unknown
            (now.matching - before).isNotEmpty() -> Presence.Running
            else -> Presence.Gone
        }
    }

    private fun steady(run: GuestRun, began: TimeMark): Boolean {
        val wall = java.time.Duration.between(run.began, clock()).toMillis().milliseconds
        return (wall - began.elapsedNow()).absoluteValue <= CLOCK_TOLERANCE
    }

    private fun combine(first: Presence, second: Presence): Presence = when {
        first == Presence.Gone && second == Presence.Gone -> Presence.Gone
        first == Presence.Running || second == Presence.Running -> Presence.Running
        else -> Presence.Unknown
    }

    /**
     * One owner and its VM. Its [input] stays shut until the owner has named its VM and that process checks out, so
     * no frame reaches the guest from a run whose VM nobody could account for.
     */
    private inner class MacGuestProcess(private val owner: OwnerProcess, started: GuestRun, private val began: TimeMark) : HelperProcess {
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

        /**
         * Takes the VM the owner named. The owner read its PID version from the socket's audit token and checked
         * that the token still named the process on both sides of its table read, so the start time it reports is
         * that process's. The process must still hold that start time here, run the VZ service, have started no
         * earlier than the owner and not have been there before the owner started.
         */
        private fun name(report: Map<String, String>) {
            if (attribution.isDone) return
            val owner = run.owner ?: return
            val named = runCatching {
                val pid = report.getValue("vm").toLong()
                val start = Instant.ofEpochSecond(report.getValue("vmStartSec").toLong(), report.getValue("vmStartUsec").toLong() * 1000)
                val version = report.getValue("vmPidVersion").toInt()
                val facts = (table.observe(pid) as? Observation.Running)?.facts?.takeIf { facts ->
                    facts.command == VZ_SERVICE && facts.start == start.truncatedTo(ChronoUnit.MILLIS) &&
                        facts.id !in run.vmsBefore && !facts.start.isBefore(owner.start)
                }
                facts?.let { it to version }
            }.getOrNull()
            if (named == null) {
                attribution.completeExceptionally(IOException("The VM the owner named is not one it started."))
                return
            }
            val next = run.copy(vm = named.first, vmPidVersion = named.second)
            try {
                ledger.locked(time.markNow() + limits.connect) { ledger.replace(run, next) }
                run = next
                attribution.complete(named.first)
            } catch (failure: IOException) {
                attribution.completeExceptionally(failure)
            }
        }

        override fun killTree() = owner.kill()

        override fun awaitExit(timeout: Duration): Boolean {
            val deadline = time.markNow() + timeout
            if (!owner.waitFor(timeout) || deadline.hasPassedNow()) return false
            // A report the owner wrote before it ended may still be on its way.
            if (!reportsEnded.await(remaining(deadline).inWholeMilliseconds, TimeUnit.MILLISECONDS)) return false
            val vm = if (attribution.isCompletedExceptionally) null else attribution.getNow(null)
            if (!settled(deadline) { vmPresence(run, vm, began) }) return false
            return try {
                ledger.locked(deadline) { ledger.remove(run) }
                !deadline.hasPassedNow()
            } catch (_: IOException) {
                false
            }
        }
    }
}
