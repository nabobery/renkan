package app.renkan.backup

import app.renkan.library.index.BlockingCalls
import java.io.FileNotFoundException
import java.io.InputStream
import java.io.OutputStream
import java.security.DigestInputStream
import java.security.DigestOutputStream
import java.security.MessageDigest
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException

internal interface TreeDocuments {
    /** Whether this provider can ever report the free space a copy needs. Without it, no copy is written there. */
    val supportsCopies: Boolean

    fun available(): Long?

    /**
     * Return all entries at the top of the tree by id, with each directory's name ending in `/`. Throw on incomplete
     * results and refuse counts above [limit] with [CopyResult.TooLarge].
     */
    fun children(limit: Int): Map<String, String>

    /** The entries of [folder], a directory at the top of the tree, as [children] gives those at the top. */
    fun children(folder: String, limit: Int): Map<String, String>
    fun create(name: String): String
    fun output(id: String): OutputStream
    fun input(id: String): InputStream

    /** Whether the provider says [id] can be moved to another directory of the tree and deleted there. */
    fun claimable(id: String): Boolean

    /** Creates the directory [name] at the top of the tree and returns its id. Throws unless it has exactly that name. */
    fun createFolder(name: String): String

    /** Moves [id] from the top of the tree into [folder] and returns its id there. Throws when the provider refuses. */
    fun move(id: String, folder: String): String

    /** Deletes [id]. A provider may delete a directory's contents with it, so a directory is deleted only once it lists as empty. */
    fun delete(id: String)
}

/** The directory a cleanup moves a copy into before it checks and deletes it, named as the desktop's. */
internal fun claimFolderName(cleanup: Uuid) = "$CLAIM_PREFIX$cleanup"
private const val CLAIM_PREFIX = ".renkan-cleanup-"

/**
 * What became of a copy that cleanup claimed. [Deleted] after the claimed document read back as the copy recorded.
 * [Mismatched] when it didn't, or the claim folder held something else: it stays in the claim folder, which [TreeFolder.scan]
 * lists. [Waiting] when the claimed document matches but newer copies no longer make up the count kept, so it stays
 * claimed until a later cleanup. [Unclaimed] when nothing was moved and the copy is where it was.
 */
internal enum class Claim { Deleted, Mismatched, Waiting, Unclaimed }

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

    fun claimable(copy: TreeCopy): Boolean {
        calls.checkpoint()
        return documents.claimable(copy.id)
    }

    /**
     * Moves [copy] into a new private claim folder named after [cleanup], then deletes it there only if it still reads
     * as [copy]'s digest. A document provider has no conditional delete, so the claimed document after the move is what
     * is checked. Whatever doesn't match stays in the claim folder. The caller records [cleanup] first, so that
     * [reconcile] finishes a claim that was interrupted.
     */
    fun remove(copy: TreeCopy, cleanup: Uuid): Claim {
        calls.checkpoint()
        val folder = documents.createFolder(claimFolderName(cleanup))
        val claimed = try {
            documents.move(copy.id, folder)
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            // The move may have happened before it failed, so the claim folder decides.
            return settle(folder, copy.digest) { true }
        }
        calls.checkpoint()
        if (digestOf(claimed) != copy.digest) return Claim.Mismatched
        documents.delete(claimed)
        deleteIfEmpty(folder)
        return Claim.Deleted
    }

    /**
     * Finishes or clears the claim folder of [cleanup], which an interrupted [remove] may have left. Deletes a claimed
     * document only when it reads as [digest] and [retained] still holds, and deletes the folder only once it is empty.
     */
    fun reconcile(cleanup: Uuid, digest: String?, retained: () -> Boolean): Claim {
        val name = "${claimFolderName(cleanup)}/"
        val folder = documents.children(capacity.maxFiles).entries.singleOrNull { it.value == name }?.key ?: return Claim.Unclaimed
        return settle(folder, digest, retained)
    }

    private fun settle(folder: String, digest: String?, retained: () -> Boolean): Claim {
        val entries = documents.children(folder, 2)
        val claimed = entries.keys.singleOrNull()
        if (claimed == null) {
            if (entries.isNotEmpty()) return Claim.Mismatched
            documents.delete(folder)
            return Claim.Unclaimed
        }
        if (digest == null || digestOf(claimed) != digest) return Claim.Mismatched
        if (!retained()) return Claim.Waiting
        documents.delete(claimed)
        deleteIfEmpty(folder)
        return Claim.Deleted
    }

    private fun deleteIfEmpty(folder: String) {
        if (documents.children(folder, 1).isEmpty()) documents.delete(folder)
    }

    /** The SHA-256 of [id]'s bytes, or null when it holds more than any copy can. */
    private fun digestOf(id: String): String? {
        val digest = MessageDigest.getInstance("SHA-256")
        var remaining = encryptedFileBytes(capacity.limits.totalBytes)
        documents.input(id).use { input ->
            val block = ByteArray(8192)
            while (true) {
                calls.checkpoint()
                val count = calls.run(input::close) { input.read(block) }
                if (count < 0) break
                remaining -= count
                if (remaining < 0) return null
                digest.update(block, 0, count)
            }
        }
        return digest.digest().toHexString()
    }

    /**
     * Every copy at the top of the tree and in the claim folders cleanup left there: a document that didn't read back
     * as the copy cleanup meant to delete, or a claimed copy kept while too few newer ones remained. A fresh install
     * has no records of them, so recovery reads them from here.
     */
    private fun candidates(): Set<String> {
        val entries = documents.children(capacity.maxFiles)
        var remaining = capacity.maxFiles - entries.size
        val copies = TreeListing(entries, capacity.maxFiles).copyIds.toMutableSet()
        for ((folder, name) in entries) {
            if (!name.startsWith(CLAIM_PREFIX) || !name.endsWith("/")) continue
            calls.checkpoint()
            val claimed = documents.children(folder, remaining.coerceAtLeast(0))
            remaining -= claimed.size
            copies += claimed.filterValues { it.endsWith(".rkn", ignoreCase = true) }.keys
        }
        return copies
    }

    fun scan(): TreeScan {
        val groups = mutableMapOf<Uuid, MutableList<TreeCopy>>()
        val manual = mutableListOf<TreeCopy>()
        val problems = mutableMapOf<String, CopyProblem>()
        for (id in candidates()) {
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
