package app.renkan.backup

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A store tool that answers at once, fails with or without a message on standard error, floods standard error, or
 * writes its process ID to the file it is given and then holds its output open without finishing.
 */
internal object SilentTool {
    @JvmStatic
    fun main(args: Array<String>) {
        when (args[0]) {
            "answer" -> return print("ready")
            "quiet" -> System.exit(1)
            "complain" -> {
                System.err.print("secret-tool: the service failed")
                System.exit(1)
            }
            "flood" -> {
                System.err.write(ByteArray(1 shl 20) { 'x'.code.toByte() })
                System.err.flush()
                System.exit(1)
            }
        }
        val target = Path.of(args[1])
        val pending = target.resolveSibling("pid.tmp")
        Files.writeString(pending, ProcessHandle.current().pid().toString())
        Files.move(pending, target, ATOMIC_MOVE)
        Thread.sleep(120_000)
    }
}

/**
 * Answers as `secret-tool` does: a lookup or a removal that matches nothing exits 1 and prints nothing to standard
 * error, and a failing service exits 1 with a message there.
 */
internal class FakeSecretTool : Commands {
    val stored = java.util.concurrent.ConcurrentHashMap<String, String>()
    @Volatile var lookupFails = false
    @Volatile var serviceFails = false

    override fun run(command: List<String>, input: ByteArray): CommandResult {
        val name = command.last()
        val action = command[1]
        if (serviceFails || lookupFails && action == "lookup") return CommandResult(1, ByteArray(0), complained = true)
        return when (action) {
            "store" -> CommandResult(0, ByteArray(0)).also { stored[name] = input.decodeToString() }
            "lookup" -> stored[name]?.let { CommandResult(0, it.encodeToByteArray()) } ?: CommandResult(1, ByteArray(0))
            "clear" -> CommandResult(if (stored.remove(name) != null) 0 else 1, ByteArray(0))
            else -> error("Unexpected $command")
        }
    }
}

internal val foundTools = Tools { tool -> if (tool.startsWith("/")) tool else "/usr/bin/$tool" }

class SecretStoreTest {
    private class Recorded(val command: List<String>, val input: String)

    private class FakeCommands(var answer: (List<String>) -> CommandResult) : Commands {
        val runs = mutableListOf<Recorded>()
        override fun run(command: List<String>, input: ByteArray): CommandResult {
            runs += Recorded(command, input.decodeToString())
            return answer(command)
        }
    }

    private val name = "0b0c2e7e-4c43-4f1e-9d55-5c7b0c1f9a10"
    private val found = foundTools

    private fun ok(output: String = "") = CommandResult(0, output.encodeToByteArray())

    @Test
    fun theKeychainGetsTheSecretOnlyThroughStandardInput() {
        val secret = RecoverySecret.generate()
        val commands = FakeCommands { ok() }
        val store = KeychainSecretStore(commands, found)
        assertTrue(store.available)
        store.save(name, secret)
        val saved = commands.runs.single()
        assertEquals(listOf("/usr/bin/security", "-i"), saved.command)
        assertEquals("add-generic-password -U -a $name -s app.renkan.scheduled-backups -w ${secret.export()}\n", saved.input)

        commands.answer = { ok(secret.export() + "\n") }
        assertEquals(secret.identifier(), store.load(name)?.identifier())
        assertEquals(listOf("/usr/bin/security", "find-generic-password", "-a", name, "-s", "app.renkan.scheduled-backups", "-w"), commands.runs.last().command)

        commands.answer = { CommandResult(44, ByteArray(0)) }
        assertNull(store.load(name))
        store.delete(name)
        assertEquals(listOf("/usr/bin/security", "delete-generic-password", "-a", name, "-s", "app.renkan.scheduled-backups"), commands.runs.last().command)

        commands.answer = { CommandResult(51, ByteArray(0)) }
        assertFailsWith<SecretStoreFailed> { store.load(name) }
        assertFailsWith<SecretStoreFailed> { store.delete(name) }
        commands.answer = { ok("not a secret") }
        assertFailsWith<SecretStoreFailed> { store.load(name) }
        for (run in commands.runs) assertFalse(run.command.any { secret.export() in it }, "${run.command}")
    }

    @Test
    fun theSecretServiceGetsTheSecretOnlyThroughStandardInput() {
        val secret = RecoverySecret.generate()
        val commands = FakeCommands { ok() }
        val store = SecretServiceStore(commands, found)
        assertTrue(store.available)
        store.save(name, secret)
        val attributes = listOf("application", "app.renkan.scheduled-backups", "schedule", name)
        val saved = commands.runs.single()
        assertEquals(listOf("/usr/bin/secret-tool", "store", "--label=Renkan backup recovery secret") + attributes, saved.command)
        assertEquals(secret.export(), saved.input)

        commands.answer = { ok(secret.export()) }
        assertEquals(secret.identifier(), store.load(name)?.identifier())
        assertEquals(listOf("/usr/bin/secret-tool", "lookup") + attributes, commands.runs.last().command)
        commands.answer = { CommandResult(1, ByteArray(0)) }
        assertNull(store.load(name))
        commands.answer = { ok() }
        store.delete(name)
        assertEquals(listOf("/usr/bin/secret-tool", "clear") + attributes, commands.runs.last().command)

        commands.answer = { CommandResult(1, "x".encodeToByteArray()) }
        assertFailsWith<SecretStoreFailed> { store.load(name) }
        commands.answer = { CommandResult(2, ByteArray(0)) }
        assertFailsWith<SecretStoreFailed> { store.save(name, secret) }
        for (run in commands.runs) assertFalse(run.command.any { secret.export() in it }, "${run.command}")
    }

    @Test
    fun theSecretServiceRemovesNothingWithoutFailingButReportsAFailingService() {
        val tool = FakeSecretTool()
        val store = SecretServiceStore(tool, foundTools)
        val secret = RecoverySecret.generate()
        store.save(name, secret)
        assertEquals(secret.identifier(), store.load(name)?.identifier())
        store.delete(name)
        store.delete(name)
        assertNull(store.load(name))
        store.save(name, secret)
        tool.lookupFails = true
        assertFailsWith<SecretStoreFailed> { store.load(name) }
        tool.serviceFails = true
        assertFailsWith<SecretStoreFailed> { store.delete(name) }
        tool.serviceFails = false
        tool.lookupFails = false
        assertEquals(secret.identifier(), store.load(name)?.identifier())
    }

    @Test
    fun aToolsStandardErrorSaysOnlyWhetherItPrintedAnything() {
        val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        val tool = listOf(java, "-cp", System.getProperty("java.class.path"), SilentTool::class.java.name)
        val commands = ProcessCommands(seconds = 60)
        val quiet = commands.run(tool + "quiet", ByteArray(0))
        assertEquals(1, quiet.exit)
        assertFalse(quiet.complained)
        for (mode in listOf("complain", "flood")) {
            val loud = commands.run(tool + mode, ByteArray(0))
            assertEquals(1, loud.exit, mode)
            assertTrue(loud.complained, mode)
            assertEquals(0, loud.output.size, mode)
        }
    }

    @Test
    fun aMissingToolLeavesTheStoreUnavailableWithoutRunningAnything() {
        val commands = FakeCommands { error("Nothing should run") }
        for (store in listOf(KeychainSecretStore(commands) { null }, SecretServiceStore(commands) { null })) {
            assertFalse(store.available)
            assertFailsWith<SecretStoreFailed> { store.save(name, RecoverySecret.generate()) }
            assertFailsWith<SecretStoreFailed> { store.load(name) }
        }
        assertTrue(commands.runs.isEmpty())
    }

    @Test
    fun namesThatCouldReachAnotherFileOrArgumentAreRefused() {
        val commands = FakeCommands { ok() }
        val stores = listOf(
            KeychainSecretStore(commands, found),
            SecretServiceStore(commands, found),
            WindowsSecretStore(Files.createTempDirectory("keys"), ReversingDpapi),
        )
        for (store in stores) for (bad in listOf("../other", "a b", "-w", "", "x".repeat(65))) {
            assertFailsWith<IllegalArgumentException>(bad) { store.load(bad) }
            assertFailsWith<IllegalArgumentException>(bad) { store.delete(bad) }
        }
        assertTrue(commands.runs.isEmpty())
    }

    @Test
    fun keepingASecretChecksItReadsBackAndLeavesNothingWhenItDoesNot() {
        val secret = RecoverySecret.generate()
        val keys = MemorySecretStore()
        assertTrue(keys.keep(name, secret))
        assertEquals(secret.export(), keys.entries[name])
        val wrong = object : SecretStore by keys {
            override fun load(name: String) = RecoverySecret.generate()
        }
        assertFalse(wrong.keep("other", secret))
        assertNull(keys.entries["other"])
        keys.failing = true
        assertNull(keys.loadOrNull(name))
        keys.forget(name)
    }

    @Test
    fun aVisibleRecordStillNeedsDirectorySyncBeforeRemoval() {
        val directory = Files.createTempDirectory("removals")
        val file = directory.resolve("names")
        try {
            var canSync = false
            var syncs = 0
            val removals = SecretRemovals(MemorySecretStore(), file) { parent ->
                assertEquals(directory, parent)
                assertEquals(listOf(name), Files.readAllLines(file))
                syncs++
                if (!canSync) throw IOException()
            }
            assertFalse(removals.record(name))
            assertFalse(removals.record(name))
            canSync = true
            assertTrue(removals.record(name))
            assertEquals(3, syncs)
        } finally {
            Files.deleteIfExists(file)
            Files.deleteIfExists(directory)
        }
    }

    @Test
    fun aNameRecordedBeforeItsSecretIsRemovedStaysUntilTheRemovalSucceeds() {
        val keys = MemorySecretStore()
        val data = Files.createTempDirectory("data")
        val file = data.resolve("secret-removals.txt")
        val removals = SecretRemovals(keys, file)
        val other = "1d0c2e7e-4c43-4f1e-9d55-5c7b0c1f9a10"
        val secret = RecoverySecret.generate()
        keys.save(name, secret)
        keys.save(other, RecoverySecret.generate())
        assertTrue(removals.record(name))
        assertTrue(removals.record(name, other))
        assertEquals(listOf(name, other), Files.readAllLines(file))
        assertFalse(secret.export() in Files.readString(file))
        keys.failingDeletes = true
        removals.remove(name)
        val misreading = object : SecretStore by keys {
            override fun load(name: String) = RecoverySecret.generate()
        }
        assertFalse(misreading.keep(other, RecoverySecret.generate(), removals::remove))
        assertEquals(listOf(name, other), Files.readAllLines(file))
        removals.retry(emptySet())
        assertEquals(listOf(name, other), Files.readAllLines(file))
        keys.failingDeletes = false
        removals.retry(setOf(other))
        assertEquals(listOf(other), Files.readAllLines(file))
        assertNull(keys.entries[name])
        assertTrue(keys.entries.containsKey(other))
        removals.drop(other)
        assertFalse(Files.exists(file))
        assertTrue(keys.entries.containsKey(other))
        assertTrue(removals.record(other))
        removals.remove(other)
        assertFalse(Files.exists(file))
        assertTrue(keys.entries.isEmpty())
        val calls = keys.calls.get()
        removals.retry(emptySet())
        assertEquals(calls, keys.calls.get())
    }

    @Test
    fun aSecretStillReadableAfterItsRemovalStaysRecorded() {
        val keys = MemorySecretStore()
        val file = Files.createTempDirectory("data").resolve("secret-removals.txt")
        keys.save(name, RecoverySecret.generate())
        val ignoringDeletes = object : SecretStore by keys {
            override fun delete(name: String) = Unit
        }
        val removals = SecretRemovals(ignoringDeletes, file)
        assertTrue(removals.record(name))
        removals.remove(name)
        assertEquals(listOf(name), Files.readAllLines(file))
        val unreadable = object : SecretStore by keys {
            override fun load(name: String): RecoverySecret? = throw SecretStoreFailed()
        }
        SecretRemovals(unreadable, file).retry(emptySet())
        assertEquals(listOf(name), Files.readAllLines(file))
        SecretRemovals(keys, file).retry(emptySet())
        assertFalse(Files.exists(file))
        assertNull(keys.entries[name])
    }

    @Test
    fun aRecordedNameInUseKeepsItsSecretThroughEveryRetry() {
        val keys = MemorySecretStore()
        val removals = SecretRemovals(keys, Files.createTempDirectory("data").resolve("secret-removals.txt"))
        val secret = RecoverySecret.generate()
        keys.save(name, secret)
        assertTrue(removals.record(name))
        repeat(2) { removals.retry(setOf(name)) }
        assertEquals(secret.export(), keys.entries[name])
        removals.remove(name)
        assertNull(keys.entries[name])
    }

    @Test
    fun aRecordThatCannotBeWrittenSaysSoAndChangesNothing() {
        val keys = MemorySecretStore()
        val notAFolder = Files.createTempFile("data", ".file")
        val removals = SecretRemovals(keys, notAFolder.resolve("secret-removals.txt"))
        assertFalse(removals.record(name))
        removals.drop(name)
        removals.retry(emptySet())
        assertEquals(0, keys.calls.get())
    }

    @Test
    fun aToolThatNeverFinishesIsStoppedRatherThanWaitedOnForever() {
        val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        val tool = listOf(java, "-cp", System.getProperty("java.class.path"), SilentTool::class.java.name)
        assertEquals("ready", ProcessCommands(seconds = 60).run(tool + "answer", ByteArray(0)).output.decodeToString())
        val pidFile = Files.createTempDirectory("tool").resolve("pid")
        val started = System.nanoTime()
        assertFailsWith<SecretStoreFailed> { ProcessCommands(seconds = 5).run(tool + listOf("hang", pidFile.toString()), "input".encodeToByteArray()) }
        assertTrue(System.nanoTime() - started < 60_000_000_000L)
        assertTrue(Files.exists(pidFile), "The tool was stopped before it wrote its process ID")
        val pid = Files.readString(pidFile).toLong()
        ProcessHandle.of(pid).ifPresent { it.onExit().get(10, TimeUnit.SECONDS) }
        assertFalse(ProcessHandle.of(pid).map { it.isAlive }.orElse(false), "The stopped tool is still running")
        assertFailsWith<SecretStoreFailed> { SystemCommands.run(listOf("renkan-no-such-tool"), ByteArray(0)) }
    }

    @Test
    fun eachSystemGetsItsOwnStore() {
        val data = Files.createTempDirectory("data")
        assertIs<WindowsSecretStore>(platformSecretStore(data, "Windows 11"))
        assertIs<KeychainSecretStore>(platformSecretStore(data, "Mac OS X"))
        assertIs<SecretServiceStore>(platformSecretStore(data, "Linux"))
        assertEquals(NoSecretStore, platformSecretStore(data, "FreeBSD"))
        assertFalse(NoSecretStore.available)
    }

    /** Stands in for DPAPI on other systems, so the file handling is tested everywhere. */
    private object ReversingDpapi : Dpapi {
        override val available = true
        override fun protect(plain: ByteArray) = plain.reversedArray()
        override fun unprotect(sealed: ByteArray) = sealed.reversedArray()
    }

    @Test
    fun theWindowsStoreKeepsOnlyWhatDpapiSealedInItsOwnFolder() {
        val folder = Files.createTempDirectory("data").resolve("backup-keys")
        val store = WindowsSecretStore(folder, ReversingDpapi)
        val secret = RecoverySecret.generate()
        assertNull(store.load(name))
        store.save(name, secret)
        val file = folder.resolve("$name.dpapi")
        assertContentEquals(secret.export().encodeToByteArray().reversedArray(), Files.readAllBytes(file))
        assertEquals(listOf(file), Files.list(folder).use { it.toList() })
        assertEquals(secret.identifier(), store.load(name)?.identifier())
        Files.write(file, ByteArray(64 * 1024 + 1))
        assertFailsWith<SecretStoreFailed> { store.load(name) }
        store.delete(name)
        store.delete(name)
        assertNull(store.load(name))
        Files.createDirectory(file)
        assertFailsWith<SecretStoreFailed> { store.load(name) }
    }

    @Test
    fun dpapiSealsTheSecretForThisWindowsUser() {
        if (!System.getProperty("os.name").startsWith("Windows")) return println("DPAPI runs only on Windows.")
        assertTrue(WindowsDpapi.available)
        val folder = Files.createTempDirectory("data").resolve("backup-keys")
        val store = WindowsSecretStore(folder)
        val secret = RecoverySecret.generate()
        store.save(name, secret)
        val sealed = Files.readAllBytes(folder.resolve("$name.dpapi"))
        assertFalse(secret.export() in sealed.decodeToString())
        assertFalse(secret.export() in String(sealed, Charsets.UTF_16LE))
        assertEquals(secret.identifier(), store.load(name)?.identifier())
        sealed[sealed.size - 1] = (sealed.last() + 1).toByte()
        Files.write(folder.resolve("$name.dpapi"), sealed)
        assertFailsWith<SecretStoreFailed> { store.load(name) }
        store.delete(name)
        assertNull(store.load(name))
    }
}
