package app.renkan.library.access

import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.WRITE
import java.util.Properties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** A scheduled destination needs both modes. Local chapters only own read access. */
interface TreePermissions : GrantStore {
    fun heldWrites(): Set<String>
    fun takeTree(tree: String)
    fun releaseWrite(tree: String)
}

internal fun Path.syncDirectoryIfSupported() {
    if (System.getProperty("os.name").startsWith("Windows")) return
    try {
        FileChannel.open(this).use { it.force(true) }
    } catch (_: UnsupportedOperationException) {
        // The provider has no directory channel.
    }
}

internal open class TreeJournal(private val path: Path) {
    fun read(): Properties? {
        val input = try {
            Files.newInputStream(path)
        } catch (_: NoSuchFileException) {
            return null
        }
        val settings = Properties()
        input.use(settings::load)
        if (settings.getProperty("disabled") == "true" && settings.size == 1) return null
        check(!settings.getProperty("tree").isNullOrBlank())
        return settings
    }

    open fun save(settings: Properties) {
        val directory = path.toAbsolutePath().parent
        val temp = Files.createTempFile(directory, "schedule-", ".tmp")
        try {
            Files.newOutputStream(temp).use { settings.store(it, null) }
            FileChannel.open(temp, WRITE).use { it.force(true) }
            Files.move(temp, path, ATOMIC_MOVE, REPLACE_EXISTING)
            directory.syncDirectoryIfSupported()
        } finally {
            Files.deleteIfExists(temp)
        }
    }
}

/** One per library. Replacement waits for active copies, then takes the same lock as chapter picks. */
internal class TreeAccess(
    private val grants: TreePermissions,
    val journal: TreeJournal,
    private val serial: Mutex,
    val operations: Mutex = Mutex(),
    private val bindings: suspend () -> Set<String>,
) {
    fun requireAccess(tree: String) {
        if (tree !in grants.held() || tree !in grants.heldWrites()) throw SecurityException()
    }

    suspend fun replace(settings: Properties?) = update { settings }

    suspend fun update(change: (Properties?) -> Properties?) = operations.withLock {
        serial.withLock {
            withContext(Dispatchers.IO) {
                val settings = change(journal.read())
                try {
                    if (settings != null) {
                        val tree = requireNotNull(settings.getProperty("tree")).also { require(it.isNotBlank()) }
                        grants.takeTree(tree)
                        requireAccess(tree)
                    }
                    currentCoroutineContext().ensureActive()
                    journal.save(settings ?: Properties().apply { setProperty("disabled", "true") })
                    settings
                } finally {
                    withContext(NonCancellable) { settle() }
                }
            }
        }
    }

    /** Called under the library action lock. If ownership is unknown keep both modes until the next check. */
    suspend fun settle() {
        try {
            val reads = grants.held()
            val writes = grants.heldWrites()
            if (reads.isEmpty() && writes.isEmpty()) return
            val tree = journal.read()?.getProperty("tree")
            val used = bindings()
            for (uri in writes) if (uri != tree) runCatching { grants.releaseWrite(uri) }
            for (uri in reads) if (uri != tree && uri !in used) runCatching { grants.release(uri) }
        } catch (_: Exception) {
            return
        }
    }
}
