package app.renkan.backup

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Keeps the recovery secret of each encrypted schedule in this device's secret store, so that it is never written to a
 * plain file, a log or a copy. [name] identifies the schedule and is never secret.
 */
internal interface SecretStore {
    /** Whether this device has a secret store Renkan can use. Checking writes nothing. */
    val available: Boolean

    /** Saves [secret] under [name], replacing what was there. */
    fun save(name: String, secret: RecoverySecret)

    /** The secret saved under [name], or null when nothing is. */
    fun load(name: String): RecoverySecret?

    /** Removes what is saved under [name]. Removing nothing succeeds. */
    fun delete(name: String)
}

/** The store failed. It never carries the secret, a path or what a store tool printed. */
internal class SecretStoreFailed : Exception()

/** A name can't start with a hyphen, which a store tool would read as an option. */
private val storedName = Regex("[A-Za-z0-9][A-Za-z0-9-]{0,63}")

internal fun requireStoredName(name: String) = require(storedName.matches(name))

/**
 * Saves [secret] and reads it back. False when the store can't keep it, after passing [name] to [remove] so that
 * nothing stays saved under it.
 */
internal fun SecretStore.keep(name: String, secret: RecoverySecret, remove: (String) -> Unit = { forget(it) }): Boolean {
    val kept = try {
        save(name, secret)
        load(name)?.identifier() == secret.identifier()
    } catch (_: SecretStoreFailed) {
        false
    }
    if (!kept) remove(name)
    return kept
}

/** The secret saved under [name], or null when it is missing or the store can't be read. */
internal fun SecretStore.loadOrNull(name: String): RecoverySecret? = try {
    load(name)
} catch (_: SecretStoreFailed) {
    null
}

/** Removes what is saved under [name] where the store allows it. */
internal fun SecretStore.forget(name: String) {
    try {
        delete(name)
    } catch (_: SecretStoreFailed) {
    }
}

/**
 * Records in [file] the names of secrets that are about to stop being used, before anything that can't be undone, and
 * removes them from [keys]. A name leaves the record only once its secret is removed or its schedule is in use, so
 * [retry] can finish removals that failed or were cut short. The file holds only names.
 */
internal class SecretRemovals(private val keys: SecretStore, private val file: Path) {
    /** Adds [names] to the record durably. False, recording nothing new, when the record can't be written. */
    fun record(vararg names: String): Boolean = synchronized(LOCK) {
        try {
            val recorded = read()
            val added = names.filter { it !in recorded }
            if (added.isNotEmpty()) write(recorded + added)
            true
        } catch (_: IOException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    /** Removes the secret saved under [name] and then drops the name, which stays recorded when the store fails. */
    fun remove(name: String) {
        if (removed(name)) drop(name)
    }

    /** Drops [name] from the record where the record can be written, as once its schedule is in use. */
    fun drop(name: String) {
        synchronized(LOCK) {
            try {
                val recorded = read()
                if (name in recorded) write(recorded - name)
            } catch (_: IOException) {
            } catch (_: SecurityException) {
            }
        }
    }

    /** Removes each recorded secret again, apart from those [inUse], and keeps recording only those still not removed. */
    fun retry(inUse: Set<String>) {
        synchronized(LOCK) {
            try {
                val names = read()
                if (names.isEmpty()) return
                val left = names.filter { it in inUse || !removed(it) }
                if (left != names) write(left)
            } catch (_: IOException) {
            } catch (_: SecurityException) {
            }
        }
    }

    /** Only a read that finds nothing after the deletion counts, so a store that reports success but keeps it fails. */
    private fun removed(name: String) = try {
        keys.delete(name)
        keys.load(name) == null
    } catch (_: SecretStoreFailed) {
        false
    }

    private fun read(): List<String> = try {
        Files.readAllLines(file).filter(storedName::matches).distinct()
    } catch (_: NoSuchFileException) {
        emptyList()
    }

    private fun write(names: List<String>) {
        if (names.isEmpty()) {
            Files.deleteIfExists(file)
            return
        }
        Files.createDirectories(file.parent)
        val pending = Files.createTempFile(file.parent, "secret-removals-", ".tmp")
        try {
            Files.write(pending, names)
            FileChannel.open(pending, WRITE).use { it.force(true) }
            Files.move(pending, file, ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(pending)
        }
    }

    /** Callers hold the schedule's lock, and this keeps the file whole for one that doesn't, within the JVM. */
    private companion object {
        val LOCK = Any()
    }
}

/** The store of this machine's operating system, or [NoSecretStore] when it has none Renkan supports. */
internal fun platformSecretStore(data: Path, os: String = System.getProperty("os.name").orEmpty()): SecretStore = when {
    os.startsWith("Windows") -> WindowsSecretStore(data.toAbsolutePath().normalize().resolve("backup-keys"))
    os.startsWith("Mac") -> KeychainSecretStore(SystemCommands)
    os.startsWith("Linux") -> SecretServiceStore(SystemCommands)
    else -> NoSecretStore
}

internal object NoSecretStore : SecretStore {
    override val available = false
    override fun save(name: String, secret: RecoverySecret) = throw SecretStoreFailed()
    override fun load(name: String): RecoverySecret? = throw SecretStoreFailed()
    override fun delete(name: String) = throw SecretStoreFailed()
}

internal fun parseStored(text: String): RecoverySecret = try {
    RecoverySecret.parse(text.trimEnd('\n', '\r'))
} catch (_: IllegalArgumentException) {
    throw SecretStoreFailed()
}

/**
 * Windows keeps the secret encrypted with DPAPI for the signed-in user, in a file of its own under [folder] that only
 * that user can decrypt on this machine. The file holds no readable secret.
 */
internal class WindowsSecretStore(private val folder: Path, private val dpapi: Dpapi = WindowsDpapi) : SecretStore {
    private companion object {
        /** A sealed secret takes a few hundred bytes. A larger file is refused before it is read. */
        const val MOST_SEALED_BYTES = 64 * 1024
    }

    override val available get() = dpapi.available

    private fun file(name: String): Path {
        requireStoredName(name)
        return folder.resolve("$name.dpapi")
    }

    override fun save(name: String, secret: RecoverySecret) {
        val target = file(name)
        val plain = secret.export().encodeToByteArray()
        val sealed = try {
            dpapi.protect(plain)
        } finally {
            plain.fill(0)
        }
        try {
            Files.createDirectories(folder)
            val pending = Files.createTempFile(folder, "key-", ".tmp")
            try {
                Files.write(pending, sealed)
                FileChannel.open(pending, WRITE).use { it.force(true) }
                Files.move(pending, target, ATOMIC_MOVE, REPLACE_EXISTING)
            } finally {
                Files.deleteIfExists(pending)
            }
        } catch (_: IOException) {
            throw SecretStoreFailed()
        } catch (_: SecurityException) {
            throw SecretStoreFailed()
        }
    }

    override fun load(name: String): RecoverySecret? {
        val sealed = try {
            val file = file(name)
            val attributes = Files.readAttributes(file, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            if (!attributes.isRegularFile || attributes.size() > MOST_SEALED_BYTES) throw SecretStoreFailed()
            Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS).use { it.bounded(MOST_SEALED_BYTES) }
        } catch (_: NoSuchFileException) {
            return null
        } catch (_: IOException) {
            throw SecretStoreFailed()
        } catch (_: SecurityException) {
            throw SecretStoreFailed()
        }
        val plain = dpapi.unprotect(sealed)
        return try {
            parseStored(plain.decodeToString())
        } finally {
            plain.fill(0)
        }
    }

    override fun delete(name: String) {
        try {
            Files.deleteIfExists(file(name))
        } catch (_: IOException) {
            throw SecretStoreFailed()
        } catch (_: SecurityException) {
            throw SecretStoreFailed()
        }
    }
}

/**
 * The outcome of a store tool: its exit status, what it printed to standard output, and whether it printed anything to
 * standard error, which is never kept.
 */
internal class CommandResult(val exit: Int, val output: ByteArray, val complained: Boolean = false)

/** Runs a store tool. The secret, when there is one, goes only to [input], never to [command]. */
internal fun interface Commands {
    fun run(command: List<String>, input: ByteArray): CommandResult
}

/** Looks up [tool] on this machine, or null when it isn't there. */
internal fun interface Tools {
    fun find(tool: String): String?
}

internal object SystemTools : Tools {
    override fun find(tool: String): String? {
        if (File(tool).isAbsolute) return tool.takeIf { File(it).canExecute() }
        return System.getenv("PATH").orEmpty().split(File.pathSeparatorChar).filter(String::isNotEmpty)
            .map { File(it, tool) }.firstOrNull { it.isFile && it.canExecute() }?.path
    }
}

internal val SystemCommands = ProcessCommands(seconds = 30)

/** Runs each tool as a process, which is stopped when it hasn't finished and closed its output within [seconds]. */
internal class ProcessCommands(private val seconds: Long) : Commands {
    override fun run(command: List<String>, input: ByteArray): CommandResult {
        val process = try {
            ProcessBuilder(command).start()
        } catch (_: IOException) {
            throw SecretStoreFailed()
        }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds)
        fun left() = maxOf(0L, deadline - System.nanoTime())
        var output: CompletableFuture<ByteArray>? = null
        var complained: CompletableFuture<Boolean>? = null
        try {
            output = reading("secret-store-output") { process.inputStream.use { it.bounded(MOST_OUTPUT) } }
            complained = reading("secret-store-errors") { process.errorStream.use { it.printedAnything() } }
            process.outputStream.use { it.write(input) }
            if (!process.waitFor(left(), TimeUnit.NANOSECONDS)) throw SecretStoreFailed()
            return CommandResult(process.exitValue(), output.get(left(), TimeUnit.NANOSECONDS), complained.get(left(), TimeUnit.NANOSECONDS))
        } catch (_: IOException) {
            throw SecretStoreFailed()
        } catch (_: ExecutionException) {
            throw SecretStoreFailed()
        } catch (_: TimeoutException) {
            throw SecretStoreFailed()
        } finally {
            if (output?.isDone != true || complained?.isDone != true || process.isAlive) {
                process.descendants().forEach { it.destroyForcibly() }
                process.destroyForcibly()
                runCatching { process.inputStream.close() }
                runCatching { process.errorStream.close() }
            }
        }
    }

    /** A reader thread of its own, so that output held open by the tool or its children never blocks a shared pool. */
    private fun <T> reading(name: String, read: () -> T): CompletableFuture<T> =
        CompletableFuture.supplyAsync(read) { task -> Thread(task, name).apply { isDaemon = true }.start() }

    private companion object {
        const val MOST_OUTPUT = 4096
    }
}

/** Reads to the end, keeping nothing, and says whether there was anything to read. */
private fun InputStream.printedAnything(): Boolean {
    val block = ByteArray(1024)
    var any = false
    try {
        while (true) {
            val n = read(block)
            if (n == -1) return any
            if (n > 0) any = true
        }
    } finally {
        block.fill(0)
    }
}

/** Reads to the end, refusing more than [most] bytes before holding them. */
internal fun InputStream.bounded(most: Int): ByteArray {
    val bytes = ByteArrayOutputStream()
    val block = ByteArray(1024)
    while (true) {
        val n = read(block)
        if (n == -1) return bytes.toByteArray()
        if (bytes.size() + n > most) throw SecretStoreFailed()
        bytes.write(block, 0, n)
    }
}

private const val KEYCHAIN_SERVICE = "app.renkan.scheduled-backups"
private const val NOT_IN_KEYCHAIN = 44

/**
 * macOS keeps the secret in the login keychain through `/usr/bin/security`. The secret goes to the tool's standard
 * input in its interactive mode, so it never appears in a process listing.
 */
internal class KeychainSecretStore(private val commands: Commands, private val tools: Tools = SystemTools) : SecretStore {
    private val security get() = tools.find("/usr/bin/security") ?: throw SecretStoreFailed()

    override val available get() = tools.find("/usr/bin/security") != null

    override fun save(name: String, secret: RecoverySecret) {
        requireStoredName(name)
        val line = "add-generic-password -U -a $name -s $KEYCHAIN_SERVICE -w ${secret.export()}\n".encodeToByteArray()
        try {
            val result = commands.run(listOf(security, "-i"), line)
            result.output.fill(0)
            if (result.exit != 0) throw SecretStoreFailed()
        } finally {
            line.fill(0)
        }
    }

    override fun load(name: String): RecoverySecret? {
        requireStoredName(name)
        val result = commands.run(listOf(security, "find-generic-password", "-a", name, "-s", KEYCHAIN_SERVICE, "-w"), ByteArray(0))
        try {
            return when (result.exit) {
                0 -> parseStored(result.output.decodeToString())
                NOT_IN_KEYCHAIN -> null
                else -> throw SecretStoreFailed()
            }
        } finally {
            result.output.fill(0)
        }
    }

    override fun delete(name: String) {
        requireStoredName(name)
        val exit = commands.run(listOf(security, "delete-generic-password", "-a", name, "-s", KEYCHAIN_SERVICE), ByteArray(0)).exit
        if (exit != 0 && exit != NOT_IN_KEYCHAIN) throw SecretStoreFailed()
    }
}

/**
 * Linux keeps the secret in the Secret Service, such as GNOME Keyring or KWallet, through `secret-tool`, which reads
 * the secret from standard input.
 */
internal class SecretServiceStore(private val commands: Commands, private val tools: Tools = SystemTools) : SecretStore {
    private val tool get() = tools.find("secret-tool") ?: throw SecretStoreFailed()

    override val available get() = tools.find("secret-tool") != null

    private fun attributes(name: String): List<String> {
        requireStoredName(name)
        return listOf("application", KEYCHAIN_SERVICE, "schedule", name)
    }

    override fun save(name: String, secret: RecoverySecret) {
        val input = secret.export().encodeToByteArray()
        try {
            val command = listOf(tool, "store", "--label=Renkan backup recovery secret") + attributes(name)
            if (commands.run(command, input).exit != 0) throw SecretStoreFailed()
        } finally {
            input.fill(0)
        }
    }

    override fun load(name: String): RecoverySecret? {
        val result = commands.run(listOf(tool, "lookup") + attributes(name), ByteArray(0))
        try {
            return when {
                result.exit == 0 && result.output.isNotEmpty() -> parseStored(result.output.decodeToString())
                result.exit == 0 || result.nothingMatched() -> null
                else -> throw SecretStoreFailed()
            }
        } finally {
            result.output.fill(0)
        }
    }

    override fun delete(name: String) {
        val result = commands.run(listOf(tool, "clear") + attributes(name), ByteArray(0))
        result.output.fill(0)
        if (result.exit != 0 && !result.nothingMatched()) throw SecretStoreFailed()
    }

    /** `secret-tool` exits 1 both when nothing matches and when the service fails, and prints a message only for a failure. */
    private fun CommandResult.nothingMatched() = exit == 1 && output.isEmpty() && !complained
}
