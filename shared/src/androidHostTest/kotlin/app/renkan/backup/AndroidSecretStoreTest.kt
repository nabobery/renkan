package app.renkan.backup

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.security.InvalidKeyException
import java.security.ProviderException
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class AndroidSecretStoreTest {
    private val root = Files.createTempDirectory("backup-secret-test").toFile()
    private val directory = root.resolve("keys").apply { mkdir() }
    private val keys = TestKeys()
    private val name = "schedule-test"

    private fun store() = AndroidSecretStore(directory, keys)

    @AfterTest
    fun cleanUp() {
        root.deleteRecursively()
    }

    @Test
    fun aSupplierReopensTheEntryAndSeesReplacementAndDeletion() = runBlocking {
        val read = store().supplier(name)
        assertTrue(store().available)
        assertNull(read())
        assertTrue(keys.entries.isEmpty())
        assertTrue(directory.listFiles()!!.isEmpty())
        val first = RecoverySecret.generate()
        store().save(name, first)
        assertTrue(read()?.identifier() == first.identifier())
        val bytes = directory.listFiles()!!.single().readBytes()
        assertFalse(first.export() in bytes.decodeToString())
        val second = RecoverySecret.generate()
        store().save(name, second)
        assertTrue(read()?.identifier() == second.identifier())
        store().delete(name)
        store().delete(name)
        assertNull(read())
        assertTrue(keys.entries.isEmpty())
        assertTrue(directory.listFiles()!!.isEmpty())
    }

    @Test
    fun aFailedReadBackLeavesThePreviousSecretInPlace() = runBlocking {
        val original = RecoverySecret.generate()
        store().save(name, original)
        val saved = directory.listFiles()!!.single()
        val bytes = saved.readBytes()
        keys.onRead = {
            if (directory.listFiles()!!.size == 2) throw ProviderException("private detail")
        }
        val failure = assertFailsWith<SecretStoreFailed> { store().save(name, RecoverySecret.generate()) }
        assertNull(failure.cause)
        assertNull(failure.message)
        assertTrue(directory.listFiles()!!.single().readBytes().contentEquals(bytes))
        assertTrue(store().supplier(name)()?.identifier() == original.identifier())
    }

    @Test
    fun firstSaveSyncsTheNewDirectoryAndThePublishedEntry() {
        val folder = directory.resolve("new")
        val synced = mutableListOf<Path>()
        val fresh = AndroidSecretStore(folder.resolve("."), keys) { synced.add(it) }
        fresh.save(name, RecoverySecret.generate())
        assertTrue(synced == listOf(directory.toPath(), folder.toPath()))
    }

    @Test
    fun aLaterSetupStillSyncsTheParentAfterDirectoryCreationFailedToSync() {
        val folder = root.resolve("new")
        val failing = AndroidSecretStore(folder, keys) { throw IOException() }
        assertFailsWith<SecretStoreFailed> { failing.save(name, RecoverySecret.generate()) }
        assertTrue(folder.isDirectory)
        assertTrue(keys.entries.isEmpty())
        val synced = mutableListOf<Path>()
        AndroidSecretStore(folder, keys) { synced.add(it) }.save(name, RecoverySecret.generate())
        assertTrue(synced == listOf(root.toPath(), folder.toPath()))
    }

    @Test
    fun directorySyncFailureReportsUncertainPublicationAndKeepsThePublishedKey() {
        val secret = RecoverySecret.generate()
        val failing = AndroidSecretStore(directory, keys) { path ->
            if (path == directory.toPath()) {
                assertTrue(store().load(name)?.identifier() == secret.identifier())
                throw IOException("private detail")
            }
        }
        assertFailsWith<SecretStoreFailed> { failing.save(name, secret) }
        assertTrue(store().load(name)?.identifier() == secret.identifier())
        store().delete(name)
        assertTrue(keys.entries.isEmpty())
    }

    @Test
    fun aLostKeyIsNeverRecreatedForAnExistingEntry() = runBlocking {
        store().save(name, RecoverySecret.generate())
        keys.entries.clear()
        assertNull(store().load(name))
        assertNull(store().supplier(name)())
        assertFailsWith<SecretStoreFailed> { store().save(name, RecoverySecret.generate()) }
        assertTrue(keys.entries.isEmpty())
        assertTrue(directory.listFiles()!!.single().isFile)
    }

    @Test
    fun aKeyStoreWhoseEmptyAnswerCanMeanAFailureNeverReportsTheKeyLost() = runBlocking {
        val secret = RecoverySecret.generate()
        store().save(name, secret)
        // On Android 11 the Keystore answers a lookup that failed in the service the same way as one that found nothing.
        keys.reportsMissing = false
        keys.answerNothing = true
        assertFailsWith<SecretStoreFailed> { store().load(name) }
        assertNull(store().supplier(name)())
        assertFailsWith<SecretStoreFailed> { store().save(name, RecoverySecret.generate()) }
        keys.entries.clear()
        assertFailsWith<SecretStoreFailed> { store().load(name) }
        keys.answerNothing = false
        keys.reportsMissing = true
        assertNull(store().load(name))
        assertTrue(directory.listFiles()!!.single().isFile)
    }

    @Test
    fun failedSetupRemovesTheNewKeyAndStagedFile() {
        var failedReadBack = false
        keys.onRead = {
            if (keys.entries.isNotEmpty()) {
                failedReadBack = directory.listFiles()!!.single().isFile
                throw ProviderException()
            }
        }
        assertFailsWith<SecretStoreFailed> { store().save(name, RecoverySecret.generate()) }
        assertTrue(failedReadBack)
        assertTrue(directory.listFiles()!!.isEmpty())
        assertTrue(keys.entries.isEmpty())
    }

    @Test
    fun setupVerifiesTheBytesOnDiskBeforePublishing() {
        var damaged = false
        keys.onRead = {
            directory.listFiles()!!.singleOrNull()?.let {
                it.writeBytes(ByteArray(1))
                damaged = true
            }
        }
        assertFailsWith<SecretStoreFailed> { store().save(name, RecoverySecret.generate()) }
        assertTrue(directory.listFiles()!!.isEmpty())
        assertTrue(keys.entries.isEmpty())
        assertTrue(damaged)
    }

    @Test
    fun deletionReportsAnAliasThatSurvivesAndCanFinishAfterReopening() {
        store().save(name, RecoverySecret.generate())
        keys.retainOnDelete = true
        assertFailsWith<SecretStoreFailed> { store().delete(name) }
        keys.retainOnDelete = false
        store().delete(name)
        assertTrue(keys.entries.isEmpty())
        assertTrue(directory.listFiles()!!.isEmpty())
    }

    @Test
    fun anInvalidatedKeyMakesTheSupplierUnavailableAndCannotBeOverwritten() = runBlocking {
        val first = RecoverySecret.generate()
        store().save(name, first)
        keys.onRead = { throw InvalidKeyException("private detail") }
        assertFailsWith<SecretStoreFailed> { store().load(name) }
        assertNull(store().supplier(name)())
        assertFailsWith<SecretStoreFailed> { store().save(name, RecoverySecret.generate()) }
        keys.onRead = {}
        val originalKey = keys.entries.getValue(name)
        keys.entries[name] = SecretKeySpec(ByteArray(1), "AES")
        assertNull(store().supplier(name)())
        assertFailsWith<SecretStoreFailed> { store().save(name, RecoverySecret.generate()) }
        keys.entries[name] = originalKey
        assertTrue(store().supplier(name)()?.identifier() == first.identifier())
    }

    @Test
    fun damagedOrWrongLengthFilesAreRefusedWithoutReplacement() = runBlocking {
        store().save(name, RecoverySecret.generate())
        val file = directory.listFiles()!!.single()
        val bytes = file.readBytes()
        val damaged = bytes.copyOf().apply { this[lastIndex] = (last() + 1).toByte() }
        for (bad in listOf(damaged, bytes.copyOf(bytes.size - 1), bytes.copyOf(bytes.size + 1))) {
            file.writeBytes(bad)
            assertNull(store().supplier(name)())
            assertFailsWith<SecretStoreFailed> { store().save(name, RecoverySecret.generate()) }
            assertTrue(file.readBytes().contentEquals(bad))
        }
    }

    @Test
    fun evenWithTheSameKeyFilesCannotBeRelabelled() = runBlocking {
        val other = "other"
        val first = RecoverySecret.generate()
        store().save(name, first)
        val file = directory.listFiles()!!.single()
        store().save(other, RecoverySecret.generate())
        keys.entries[other] = keys.entries.getValue(name)
        file.copyTo(directory.listFiles()!!.single { it != file }, overwrite = true)
        assertNull(store().supplier(other)())
        store().delete(other)
        assertTrue(store().supplier(name)()?.identifier() == first.identifier())
    }

    @Test
    fun rejectsNamesOutsideTheStore() {
        for (bad in listOf("", "../outside", "a/b", "x".repeat(65))) {
            assertFailsWith<IllegalArgumentException> { store().save(bad, RecoverySecret.generate()) }
            assertFailsWith<IllegalArgumentException> { store().load(bad) }
            assertFailsWith<IllegalArgumentException> { store().delete(bad) }
        }
        assertTrue(keys.entries.isEmpty())
        assertTrue(directory.listFiles()!!.isEmpty())
    }

    private class TestKeys : BackupKeys {
        val entries = mutableMapOf<String, SecretKey>()
        var onRead: () -> Unit = {}
        var retainOnDelete = false
        var answerNothing = false
        override val available = true
        override var reportsMissing = true

        override fun read(name: String): SecretKey? {
            onRead()
            return if (answerNothing) null else entries[name]
        }

        override fun create(name: String): SecretKey {
            assertFalse(name in entries)
            return KeyGenerator.getInstance("AES").generateKey().also { entries[name] = it }
        }

        override fun delete(name: String) {
            if (!retainOnDelete) entries.remove(name)
        }
    }
}
