package app.renkan.backup

import app.renkan.library.access.syncDirectoryIfSupported
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.WRITE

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
internal class SecretRemovals(
    private val keys: SecretStore,
    private val file: Path,
    private val syncDirectory: (Path) -> Unit = Path::syncDirectoryIfSupported,
) {
    /** A failed directory sync can leave the names readable. Retry the sync before relying on them. */
    fun record(vararg names: String): Boolean = synchronized(LOCK) {
        try {
            val recorded = read()
            val added = names.filter { it !in recorded }
            if (added.isNotEmpty()) write(recorded + added)
            if (names.isNotEmpty()) syncDirectory(file.parent)
            true
        } catch (_: IOException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    /** Whether a name is recorded, or the record can't be read. */
    fun pending(): Boolean = synchronized(LOCK) {
        try {
            read().isNotEmpty()
        } catch (_: IOException) {
            true
        } catch (_: SecurityException) {
            true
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

/** The recovery secret the person typed or pasted, or null when it isn't one. Spaces around it are ignored. */
internal fun typedSecret(text: String): RecoverySecret? = try {
    RecoverySecret.parse(text.trim())
} catch (_: IllegalArgumentException) {
    null
}
