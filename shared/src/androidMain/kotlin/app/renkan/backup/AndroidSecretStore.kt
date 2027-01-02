package app.renkan.backup

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import app.renkan.library.access.syncDirectoryIfSupported
import java.io.DataInputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.BasicFileAttributes
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Save under a fresh name before changing schedules. Delete the old entry only after the change commits. */
internal class AndroidSecretStore(
    private val directory: File,
    private val keys: BackupKeys,
    private val syncDirectory: (Path) -> Unit = Path::syncDirectoryIfSupported,
) : SecretStore {
    constructor(context: Context) : this(
        context.noBackupFilesDir.resolve("scheduled-backup-keys"),
        AndroidBackupKeys("app.renkan.scheduled-backups."),
    )

    override val available get() = keys.available

    fun supplier(name: String): suspend () -> RecoverySecret? = {
        withContext(Dispatchers.IO) { loadOrNull(name) }
    }

    /**
     * Null when the entry is gone, or when its key is and [BackupKeys.reportsMissing] holds, since a key store that answers
     * without the key can't bring it back. Otherwise a missing key throws [SecretStoreFailed], which reads as temporary.
     */
    override fun load(name: String): RecoverySecret? = access(name) { file ->
        if (Files.notExists(file, NOFOLLOW_LINKS)) return@access null
        val key = keys.read(name) ?: if (keys.reportsMissing) return@access null else throw SecretStoreFailed()
        read(file, name, key)
    }

    override fun save(name: String, secret: RecoverySecret) = access(name) { file ->
        Files.createDirectories(file.parent)
        syncDirectory(file.parent.parent)
        val pending = file.resolveSibling("$name.new")
        Files.deleteIfExists(pending)
        val existing = keys.read(name)
        if (!Files.notExists(file, NOFOLLOW_LINKS)) read(file, name, existing ?: throw SecretStoreFailed())
        val key = existing ?: keys.create(name)
        try {
            val cipher = Cipher.getInstance(CIPHER).apply {
                init(Cipher.ENCRYPT_MODE, key)
                updateAAD(name.encodeToByteArray())
            }
            val plain = secret.export().encodeToByteArray()
            val sealed = try {
                cipher.doFinal(plain)
            } finally {
                plain.fill(0)
            }
            check(cipher.iv.size == IV_BYTES)
            FileChannel.open(pending, CREATE_NEW, WRITE, NOFOLLOW_LINKS).use { channel ->
                val bytes = ByteBuffer.wrap(cipher.iv + sealed)
                while (bytes.hasRemaining()) channel.write(bytes)
                channel.force(true)
            }
            if (read(pending, name).identifier() != secret.identifier()) throw SecretStoreFailed()
            Files.move(pending, file, ATOMIC_MOVE, REPLACE_EXISTING)
        } catch (failure: Exception) {
            try {
                Files.deleteIfExists(pending)
            } finally {
                if (existing == null) keys.delete(name)
            }
            throw failure
        }
        syncDirectory(file.parent)
    }

    override fun delete(name: String) = access(name) { file ->
        Files.deleteIfExists(file.resolveSibling("$name.new"))
        Files.deleteIfExists(file)
        keys.delete(name)
        if (keys.read(name) != null) throw SecretStoreFailed()
    }

    private fun read(file: Path, name: String, key: SecretKey = keys.read(name) ?: throw SecretStoreFailed()): RecoverySecret {
        val attributes = Files.readAttributes(file, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        if (!attributes.isRegularFile || attributes.size() != FILE_BYTES.toLong()) throw SecretStoreFailed()
        val bytes = ByteArray(FILE_BYTES)
        DataInputStream(Files.newInputStream(file, NOFOLLOW_LINKS)).use {
            it.readFully(bytes)
            if (it.read() != -1) throw SecretStoreFailed()
        }
        val plain = Cipher.getInstance(CIPHER).run {
            init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, bytes, 0, IV_BYTES))
            updateAAD(name.encodeToByteArray())
            doFinal(bytes, IV_BYTES, bytes.size - IV_BYTES)
        }
        return try {
            RecoverySecret.parse(plain.decodeToString())
        } finally {
            plain.fill(0)
        }
    }

    private inline fun <T> access(name: String, block: (Path) -> T): T = synchronized(lock) {
        requireStoredName(name)
        try {
            block(directory.toPath().toAbsolutePath().normalize().resolve("$name.key"))
        } catch (_: Exception) {
            throw SecretStoreFailed()
        }
    }

    private companion object {
        val lock = Any()
        const val CIPHER = "AES/GCM/NoPadding"
        const val IV_BYTES = 12
        const val TAG_BITS = 128
        const val FILE_BYTES = IV_BYTES + 43 + TAG_BITS / 8
    }
}

internal interface BackupKeys {
    val available: Boolean

    /** Whether [read] answers null only when no key is kept under the name, and never when the lookup failed. */
    val reportsMissing: Boolean
    fun read(name: String): SecretKey?
    fun create(name: String): SecretKey
    fun delete(name: String)
}

internal class AndroidBackupKeys(private val prefix: String) : BackupKeys {
    private fun store() = KeyStore.getInstance(PROVIDER).apply { load(null) }

    override val available: Boolean
        get() = try {
            store()
            KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER)
            true
        } catch (_: Exception) {
            false
        }

    /**
     * From Android 12, `getKey` answers null when the alias is absent or holds only a certificate, and throws when the
     * lookup fails. This store never saves a certificate under its aliases. On Android 11, `getKey`, `containsAlias` and
     * `aliases` answer null, false or nothing when the Keystore service fails.
     */
    override val reportsMissing get() = Build.VERSION.SDK_INT >= 31

    override fun read(name: String) = store().getKey(prefix + name, null) as SecretKey?

    override fun create(name: String): SecretKey {
        val alias = prefix + name
        check(!store().containsAlias(alias))
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER).run {
            init(
                KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build(),
            )
            generateKey()
        }
    }

    override fun delete(name: String) = store().deleteEntry(prefix + name)

    private companion object {
        const val PROVIDER = "AndroidKeyStore"
    }
}
