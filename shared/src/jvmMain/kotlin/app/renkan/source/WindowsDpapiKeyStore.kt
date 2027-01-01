package app.renkan.source

import app.renkan.backup.DataProtection
import app.renkan.backup.DpapiFailure
import app.renkan.backup.WindowsDataProtection
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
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
            if (attributes.size() > MAX_SEALED_BYTES) return HOLDS_NO_KEY
            Files.newInputStream(file, NOFOLLOW_LINKS).use { it.readNBytes(MAX_SEALED_BYTES + 1) }
        } catch (_: NoSuchFileException) {
            return WrappingKeyLookup.Missing
        } catch (_: IOException) {
            return WrappingKeyLookup.Unavailable(KeyStoreProblem.Unavailable)
        } catch (_: SecurityException) {
            return WrappingKeyLookup.Unavailable(KeyStoreProblem.Denied)
        }
        if (sealed.isEmpty() || sealed.size > MAX_SEALED_BYTES) return HOLDS_NO_KEY
        val key = try {
            dpapi.unprotect(sealed, ENTROPY)
        } catch (failure: DpapiFailure) {
            return WrappingKeyLookup.Unavailable(problemOf(failure.code))
        }
        try {
            return if (key.size == WrappingKeyLookup.KEY_BYTES) WrappingKeyLookup.Present(key) else HOLDS_NO_KEY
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
                // On Windows this is `MoveFileEx` without `MOVEFILE_REPLACE_EXISTING`, which fails when a key is there.
                // `ATOMIC_MOVE` would replace it, there and on Unix.
                Files.move(pending, file)
            } finally {
                Files.deleteIfExists(pending)
            }
        } catch (_: FileAlreadyExistsException) {
            return kept()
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

    /** The key another writer kept first, which is used and never replaced. A file that holds none is left as it is. */
    private fun kept(): WrappingKeyLookup.Present = when (val lookup = load()) {
        is WrappingKeyLookup.Present -> lookup
        is WrappingKeyLookup.Unavailable -> throw SourceSecretsUnavailableException(lookup.problem)
        WrappingKeyLookup.Missing -> throw SourceSecretsUnavailableException(KeyStoreProblem.Unavailable)
    }

    internal companion object {
        /** DPAPI seals 32 bytes in a few hundred. A larger file is damaged and is not read. */
        const val MAX_SEALED_BYTES = 4096

        private val ENTROPY = "Renkan source secrets wrapping key".encodeToByteArray()

        /**
         * A key file that is damaged, holds a key of another length, or was sealed with other entropy. It is never
         * replaced, since every secret sealed with what it held would be lost; the person removes it by hand.
         */
        private val HOLDS_NO_KEY = WrappingKeyLookup.Unavailable(KeyStoreProblem.Unavailable)

        private const val ERROR_ACCESS_DENIED = 5
        private const val ERROR_CANCELLED = 1223
        private const val NTE_BAD_KEY_STATE = 0x8009000B.toInt()

        /**
         * Why DPAPI could not answer. `NTE_BAD_KEY_STATE` says it can't unlock the user's master key, as after the
         * password was reset from outside the account, or that the file isn't this user's. A file it calls damaged,
         * and any other code, can't be told from a failing store. None of them counts as a lost key.
         */
        fun problemOf(code: Int): KeyStoreProblem = when (code) {
            ERROR_ACCESS_DENIED, ERROR_CANCELLED -> KeyStoreProblem.Denied
            NTE_BAD_KEY_STATE -> KeyStoreProblem.Unreadable
            else -> KeyStoreProblem.Unavailable
        }
    }
}
