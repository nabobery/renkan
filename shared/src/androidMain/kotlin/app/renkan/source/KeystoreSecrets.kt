package app.renkan.source

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import app.renkan.library.storage.SourceInstanceId
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.ProviderException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Keeps each source's secret as a file in [directory], which must be private to the app and left
 * out of backups. It is encrypted with a key that the Android Keystore never hands out, and bound to
 * its source, so a file moved to another source's name cannot be read.
 */
class KeystoreSecrets(private val directory: File) : SourceSecrets {
    private val files = Mutex()

    override suspend fun read(id: SourceInstanceId): String? = access {
        val file = fileOf(id)
        if (!file.exists()) return@access null
        val stored = file.readBytes()
        if (stored.size <= IV_BYTES) return@access null
        val key = key() ?: return@access null
        try {
            cipher(id) { init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, stored, 0, IV_BYTES)) }.doFinal(stored, IV_BYTES, stored.size - IV_BYTES).decodeToString()
        } catch (_: GeneralSecurityException) {
            // Damaged, or the device lost the key, as after restoring it from elsewhere.
            null
        }
    }

    override suspend fun write(id: SourceInstanceId, secret: String) = access {
        val cipher = cipher(id) { init(Cipher.ENCRYPT_MODE, key() ?: newKey()) }
        val content = cipher.doFinal(secret.encodeToByteArray())
        check(cipher.iv.size == IV_BYTES)
        Files.createDirectories(directory.toPath())
        val written = File(directory, "${id.value}.new")
        written.outputStream().use {
            it.write(cipher.iv + content)
            it.fd.sync()
        }
        Files.move(written.toPath(), fileOf(id).toPath(), ATOMIC_MOVE)
        Unit
    }

    override suspend fun delete(id: SourceInstanceId) = access {
        Files.deleteIfExists(File(directory, "${id.value}.new").toPath())
        Files.deleteIfExists(fileOf(id).toPath())
        Unit
    }

    /** The Android Keystore never answers that it can't give the key now, so there is nothing to wait for. */
    override suspend fun checkKeyStore(): KeyStoreCheck = KeyStoreCheck.Ready

    private fun fileOf(id: SourceInstanceId) = File(directory, id.value)

    private inline fun cipher(id: SourceInstanceId, init: Cipher.() -> Unit): Cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
        init()
        updateAAD(id.value.encodeToByteArray())
    }

    private fun key(): SecretKey? = KeyStore.getInstance(PROVIDER).apply { load(null) }.getKey(KEY, null) as SecretKey?

    private fun newKey(): SecretKey = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER).run {
        init(
            KeyGenParameterSpec.Builder(KEY, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        generateKey()
    }

    private suspend fun <T> access(block: () -> T): T = withContext(Dispatchers.IO) {
        files.withLock {
            try {
                block()
            } catch (failure: GeneralSecurityException) {
                throw IOException("The device's key storage failed.", failure)
            } catch (failure: ProviderException) {
                throw IOException("The device's key storage failed.", failure)
            }
        }
    }

    private companion object {
        const val PROVIDER = "AndroidKeyStore"
        const val KEY = "source-secrets"
        const val IV_BYTES = 12
        const val TAG_BITS = 128
    }
}
