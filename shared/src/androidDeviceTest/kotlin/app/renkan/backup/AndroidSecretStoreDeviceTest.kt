package app.renkan.backup

import androidx.test.platform.app.InstrumentationRegistry
import java.nio.file.Files
import java.security.KeyStore
import java.util.UUID
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class AndroidSecretStoreDeviceTest {
    private val root = InstrumentationRegistry.getInstrumentation().targetContext.noBackupFilesDir
    private val workspace = Files.createTempDirectory(root.toPath(), "backup-secret-test-").toFile()
    private val directory = workspace.resolve("keys")
    private val namespace = "app.renkan.test.backup.${UUID.randomUUID()}."
    private val name = "synthetic"

    private fun store() = AndroidSecretStore(directory, AndroidBackupKeys(namespace))

    private fun keyStore() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    @AfterTest
    fun cleanUp() {
        try {
            keyStore().deleteEntry(namespace + name)
        } finally {
            workspace.deleteRecursively()
        }
    }

    @Test
    fun encryptedStorageSurvivesReopeningAndReplacementUntilDeleted() = runBlocking {
        val first = RecoverySecret.generate()
        val replacement = RecoverySecret.generate()
        assertTrue(store().available)
        assertNull(store().supplier(name)())
        assertFalse(keyStore().containsAlias(namespace + name))
        store().save(name, first)
        assertNull(checkNotNull(keyStore().getKey(namespace + name, null)).encoded)
        assertFalse(first.export() in directory.listFiles()!!.single().readBytes().decodeToString())
        assertTrue(store().supplier(name)()?.identifier() == first.identifier())

        store().save(name, replacement)
        assertTrue(store().supplier(name)()?.identifier() == replacement.identifier())
        store().delete(name)
        store().delete(name)
        assertNull(store().load(name))
        assertTrue(directory.listFiles()!!.isEmpty())
        assertFalse(keyStore().containsAlias(namespace + name))
    }

    @Test
    fun removingTheKeystoreEntryDoesNotTriggerKeyGeneration() = runBlocking {
        store().save(name, RecoverySecret.generate())
        keyStore().deleteEntry(namespace + name)
        assertNull(store().supplier(name)())
        assertFailsWith<SecretStoreFailed> { store().save(name, RecoverySecret.generate()) }
        assertFalse(keyStore().containsAlias(namespace + name))
        store().delete(name)
        assertTrue(directory.listFiles()!!.isEmpty())
    }
}
