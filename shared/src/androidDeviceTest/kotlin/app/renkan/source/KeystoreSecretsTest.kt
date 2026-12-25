package app.renkan.source

import androidx.test.platform.app.InstrumentationRegistry
import app.renkan.library.storage.SourceInstanceId
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/** The device's real key storage, which no host JVM has. */
class KeystoreSecretsTest {
    private val directory = File(InstrumentationRegistry.getInstrumentation().targetContext.noBackupFilesDir, "secrets-test")
    private val one = SourceInstanceId("one")
    private val two = SourceInstanceId("two")

    @AfterTest
    fun deleteFiles() {
        directory.deleteRecursively()
    }

    @Test
    fun aSecretIsReadAgainByANewInstanceAndReplaced() = runBlocking {
        assertNull(KeystoreSecrets(directory).read(one))
        KeystoreSecrets(directory).write(one, "first")
        assertEquals("first", KeystoreSecrets(directory).read(one))
        KeystoreSecrets(directory).write(one, "second")
        assertEquals("second", KeystoreSecrets(directory).read(one))
        assertNull(KeystoreSecrets(directory).read(two))
    }

    @Test
    fun theFileDoesNotContainTheSecretAndServesNoOtherSource() = runBlocking {
        val secrets = KeystoreSecrets(directory)
        secrets.write(one, "a recognizable secret")
        assertFalse("recognizable" in directory.resolve("one").readBytes().decodeToString())

        directory.resolve("one").copyTo(directory.resolve("two"))
        assertNull(secrets.read(two))
    }

    @Test
    fun aDamagedFileHoldsNoSecret() = runBlocking {
        val secrets = KeystoreSecrets(directory)
        secrets.write(one, "secret")
        val file = directory.resolve("one")
        file.writeBytes(file.readBytes().also { it[it.lastIndex] = (it.last() + 1).toByte() })
        assertNull(secrets.read(one))
        file.writeBytes(ByteArray(3))
        assertNull(secrets.read(one))
        assertTrue(secrets.exists(one), "a secret that can no longer be read is still there")
        secrets.delete(one)
        assertFalse(secrets.exists(one))
    }
}
