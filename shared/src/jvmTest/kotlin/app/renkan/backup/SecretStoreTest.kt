package app.renkan.backup

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A store tool that answers at once, or holds its output open without finishing. */
internal object SilentTool {
    @JvmStatic
    fun main(args: Array<String>) {
        if (args.single() == "answer") return print("ready")
        Thread.sleep(120_000)
    }
}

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
    private val found = Tools { tool -> if (tool.startsWith("/")) tool else "/usr/bin/$tool" }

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
    fun aToolThatNeverFinishesIsStoppedRatherThanWaitedOnForever() {
        val java = java.nio.file.Path.of(System.getProperty("java.home"), "bin", "java").toString()
        val tool = listOf(java, "-cp", System.getProperty("java.class.path"), SilentTool::class.java.name)
        assertEquals("ready", ProcessCommands(seconds = 60).run(tool + "answer", ByteArray(0)).output.decodeToString())
        val started = System.nanoTime()
        assertFailsWith<SecretStoreFailed> { ProcessCommands(seconds = 2).run(tool + "hang", "input".encodeToByteArray()) }
        assertTrue(System.nanoTime() - started < 60_000_000_000L)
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
