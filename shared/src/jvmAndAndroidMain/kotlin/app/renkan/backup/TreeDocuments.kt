package app.renkan.backup

import app.renkan.library.index.BlockingCalls
import java.io.FileNotFoundException
import java.io.InputStream
import java.io.OutputStream
import java.security.DigestInputStream
import java.security.DigestOutputStream
import java.security.MessageDigest
import kotlin.uuid.Uuid

internal interface TreeDocuments {
    /** Whether this provider can ever report the free space a copy needs. Without it, no copy is written there. */
    val supportsCopies: Boolean

    fun available(): Long?
    /** Return all entries, including directories. Throw on incomplete results and refuse counts above [limit] with [CopyResult.TooLarge]. */
    fun children(limit: Int): Map<String, String>
    fun create(name: String): String
    fun output(id: String): OutputStream
    fun input(id: String): InputStream
    fun deleteIfUnchanged(id: String, digest: String): Boolean
}

/** Thrown by [TreeDocuments] when the provider says the folder itself no longer exists, not that it is out of reach for now. */
internal class FolderGone : Exception()

internal data class TreeCopy(val tree: String, val id: String, val header: CopyHeader, val digest: String)
internal class TreeScan(val scheduled: Map<Uuid, List<TreeCopy>>, val manual: List<TreeCopy>, val problems: Map<String, CopyProblem>)

/** How full a folder is. [Unsupported] when its provider can't report free space, so it takes no copy at all. */
internal enum class TreeRoom { Available, OneLeft, Blocked, Unknown, Unsupported }

internal class TreeListing(private val entries: Map<String, String>, limit: Int) {
    val room = when {
        entries.size >= limit -> TreeRoom.Blocked
        entries.size == limit - 1 -> TreeRoom.OneLeft
        else -> TreeRoom.Available
    }

    val copyIds get() = entries.filterValues { it.endsWith(".rkn", ignoreCase = true) }.keys

    fun requireRoom(): Set<String> {
        if (room == TreeRoom.Blocked) throw CopyRefused(CopyResult.TooLarge)
        return entries.keys
    }
}

internal class TreeFolder(
    private val tree: String,
    private val documents: TreeDocuments,
    private val calls: BlockingCalls,
    private val capacity: CopyCapacity,
    private val key: RecoverySecret?,
) {
    private val files = RenkanFiles(capacity.limits)

    val supportsCopies get() = documents.supportsCopies

    fun requireSpace() {
        if (!documents.supportsCopies) throw CopyRefused(CopyResult.FolderUnsupported)
        requireSpace(documents.available(), capacity.writeBytes)
    }

    fun listing() = TreeListing(documents.children(capacity.maxFiles), capacity.maxFiles)

    /** Calls [begin] before the last checks and [creating] just before the document is created, which may leave it behind. */
    fun write(copy: RenkanCopy, begin: () -> Unit, creating: () -> Unit = {}, record: (TreeCopy) -> Unit): TreeCopy {
        val existing = listing().requireRoom()
        begin()
        requireSpace()
        calls.checkpoint()
        creating()
        val id = documents.create("renkan-${copy.header.id}.rkn")
        valid(id.isNotBlank() && id !in existing)
        val digest = MessageDigest.getInstance("SHA-256")
        val expected = DigestOutputStream(documents.output(id), digest).use { output ->
            calls.run(output::close) { files.write(copy, key ?: CopyProtection.Plain, output) }
            TreeCopy(tree, id, copy.header, digest.digest().toHexString()).also(record)
        }
        calls.checkpoint()
        valid(children().contains(id))
        readSelected(expected)
        return expected
    }

    fun children() = listing().copyIds

    private fun read(id: String): Pair<TreeCopy, RenkanCopy> {
        calls.checkpoint()
        val digest = MessageDigest.getInstance("SHA-256")
        val copy = DigestInputStream(documents.input(id), digest).use { input ->
            calls.run(input::close) { files.read(input, key) }
        }
        return TreeCopy(tree, id, copy.header, digest.digest().toHexString()) to copy
    }

    fun readSelected(choice: TreeCopy): RenkanCopy {
        val (checked, copy) = read(choice.id)
        valid(checked == choice)
        return copy
    }

    fun matches(choice: TreeCopy): Boolean = try {
        read(choice.id).first == choice
    } catch (_: InvalidCopy) {
        false
    } catch (_: CopyTooLarge) {
        false
    } catch (_: UnsupportedCopyVersion) {
        false
    } catch (_: CopyAuthenticationFailed) {
        false
    } catch (_: SecretRequired) {
        false
    } catch (_: FileNotFoundException) {
        false
    }

    fun remove(copy: TreeCopy): Boolean {
        calls.checkpoint()
        return documents.deleteIfUnchanged(copy.id, copy.digest)
    }

    fun scan(): TreeScan {
        val groups = mutableMapOf<Uuid, MutableList<TreeCopy>>()
        val manual = mutableListOf<TreeCopy>()
        val problems = mutableMapOf<String, CopyProblem>()
        for (id in children()) {
            try {
                val copy = read(id).first
                val run = copy.header.run
                if (run == null) manual.add(copy) else groups.getOrPut(run.schedule) { mutableListOf() }.add(copy)
            } catch (failure: Exception) {
                problems[id] = copyProblem(failure)
            }
        }
        groups.values.forEach { copies -> copies.sortByDescending { it.header.run!!.number } }
        return TreeScan(groups, manual, problems)
    }
}
