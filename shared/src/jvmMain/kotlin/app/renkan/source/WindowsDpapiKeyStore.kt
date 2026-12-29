package app.renkan.source

import app.renkan.backup.DataProtection
import app.renkan.backup.DpapiFailure
import app.renkan.backup.WindowsDataProtection
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.BasicFileAttributes

/**
 * Keeps the wrapping key in [file], sealed with DPAPI for the signed-in Windows user, without the machine-wide flag and
 * with entropy of its own. DPAPI is called with prompts forbidden. Only that user on this machine can unseal it.
 */
internal class WindowsDpapiKeyStore(internal val file: Path, private val dpapi: DataProtection = WindowsDataProtection) : WrappingKeyStore {
    override fun load(): WrappingKeyLookup {
        if (!dpapi.available) return WrappingKeyLookup.Unavailable(KeyStoreProblem.Unavailable)
        val sealed = try {
            val attributes = Files.readAttributes(file, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            if (!attributes.isRegularFile) return WrappingKeyLookup.Unavailable(KeyStoreProblem.Unavailable)
            // Larger than DPAPI makes of a key, so damaged.
            if (attributes.size() > MAX_SEALED_BYTES) return WrappingKeyLookup.Missing
            Files.newInputStream(file, NOFOLLOW_LINKS).use { it.readNBytes(MAX_SEALED_BYTES + 1) }
        } catch (_: NoSuchFileException) {
            return WrappingKeyLookup.Missing
        } catch (_: IOException) {
            return WrappingKeyLookup.Unavailable(KeyStoreProblem.Unavailable)
        } catch (_: SecurityException) {
            return WrappingKeyLookup.Unavailable(KeyStoreProblem.Denied)
        }
        if (sealed.isEmpty() || sealed.size > MAX_SEALED_BYTES) return WrappingKeyLookup.Missing
        val key = try {
            dpapi.unprotect(sealed, ENTROPY)
        } catch (failure: DpapiFailure) {
            return if (failure.code in DAMAGED) WrappingKeyLookup.Missing else WrappingKeyLookup.Unavailable(problemOf(failure.code))
        }
        try {
            return if (key.size == WrappingKeyLookup.KEY_BYTES) WrappingKeyLookup.Present(key) else WrappingKeyLookup.Missing
        } finally {
            key.fill(0)
        }
    }

    override fun save(key: ByteArray): WrappingKeyLookup.Present {
        if (!dpapi.available) throw SourceSecretsUnavailableException(KeyStoreProblem.Unavailable)
        val sealed = try {
            dpapi.protect(key, ENTROPY)
        } catch (failure: DpapiFailure) {
            throw SourceSecretsUnavailableException(problemOf(failure.code))
        }
        try {
            // Never moved over a folder or a link that took the key's place.
            if (Files.exists(file, NOFOLLOW_LINKS) && !Files.isRegularFile(file, NOFOLLOW_LINKS)) throw SourceSecretsUnavailableException(KeyStoreProblem.Unavailable)
            val folder = file.toAbsolutePath().parent
            Files.createDirectories(folder)
            val pending = Files.createTempFile(folder, "${file.fileName}-", ".new")
            try {
                Files.write(pending, sealed)
                FileChannel.open(pending, WRITE).use { it.force(true) }
                Files.move(pending, file, ATOMIC_MOVE, REPLACE_EXISTING)
            } finally {
                Files.deleteIfExists(pending)
            }
        } catch (failure: SourceSecretsUnavailableException) {
            throw failure
        } catch (_: IOException) {
            throw SourceSecretsUnavailableException(KeyStoreProblem.Unavailable)
        } catch (_: SecurityException) {
            throw SourceSecretsUnavailableException(KeyStoreProblem.Denied)
        } finally {
            sealed.fill(0)
        }
        return WrappingKeyLookup.Present(key)
    }

    internal companion object {
        /** DPAPI seals 32 bytes in a few hundred. A larger file is damaged and is not read. */
        const val MAX_SEALED_BYTES = 4096

        private val ENTROPY = "Renkan source secrets wrapping key".encodeToByteArray()

        private const val ERROR_ACCESS_DENIED = 5
        private const val ERROR_INVALID_DATA = 13
        private const val ERROR_CANCELLED = 1223
        private const val NTE_BAD_DATA = 0x80090005.toInt()

        /** Codes that say the sealed bytes are damaged or were sealed with other entropy, so the key is lost. */
        private val DAMAGED = setOf(ERROR_INVALID_DATA, NTE_BAD_DATA)

        /**
         * Why DPAPI could not answer. Any other code, such as `NTE_BAD_KEY_STATE` after the password was reset from
         * outside the account, may not pass, but can't be told from a failing store and never counts as a lost key.
         */
        fun problemOf(code: Int): KeyStoreProblem = when (code) {
            ERROR_ACCESS_DENIED, ERROR_CANCELLED -> KeyStoreProblem.Denied
            else -> KeyStoreProblem.Unavailable
        }
    }
}
