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

    /** Creates a directory named [name] at the top of the tree and returns its id, whatever name the provider gives it. */
    fun createFolder(name: String): String

    /** Moves [id] from the top of the tree into [folder] and returns its id there. Throws when the provider refuses. */
    fun move(id: String, folder: String): String

    /**
     * Deletes the document [id], never a directory. SAF has no delete that refuses a directory that isn't empty, and
     * `FileSystemProvider` deletes a directory's contents with it, so whatever arrived after a listing would go too.
     */
    fun delete(id: String)
}

/**
 * The directory at the top of the tree that cleanup moves copies into before it checks and deletes them. Cleanup
 * never deletes it, as [TreeDocuments.delete] explains, so every cleanup reuses it.
 */
internal const val CLAIM_FOLDER = ".renkan-cleanup-claims"
private const val CLAIM_PREFIX = ".renkan-cleanup-"

/**
 * What became of a copy that cleanup claimed. [Deleted] after the document its move returned read back as the copy
 * recorded. [Kept] when whatever was moved stays in the claim folder, which [TreeFolder.scan] lists: it didn't read
 * back as the copy, the person protected it, or nothing proves what the folder holds is the copy, since the moved
 * document's id was never recorded. [Waiting] when the moved document matches but newer copies no longer make up the
 * count kept, so it stays claimed until a later cleanup. [Unclaimed] when the copy is still where it was.
 */
internal enum class Claim { Deleted, Kept, Waiting, Unclaimed }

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

    val copyIds get() = copyIds(entries)

    fun requireRoom(): Set<String> {
        if (room == TreeRoom.Blocked) throw CopyRefused(CopyResult.TooLarge)
        return entries.keys
    }
}

private fun copyIds(entries: Map<String, String>) = entries.filterValues { it.endsWith(".rkn", ignoreCase = true) }.keys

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
     * The entries at the top of the tree for cleanup and recovery. The claim folder may be one entry over the limit,
     * since a claim at the last entry makes it before it moves the copy out, and a claim interrupted between the two
     * must still be finished and its folder still searched.
     */
    private fun entriesWithClaimFolder(): Map<String, String> {
        val entries = documents.children(capacity.maxFiles + 1)
        if (entries.size > capacity.maxFiles && "$CLAIM_FOLDER/" !in entries.values) throw CopyRefused(CopyResult.TooLarge)
        return entries
    }

    /** The copies at the top of the tree, with the claim folder allowed past the limit as [entriesWithClaimFolder] says. */
    fun cleanupCopies(): Set<String> = copyIds(entriesWithClaimFolder())

    /**
     * The claim folder: the one [known] names while it is at the top of the tree, or else the directory named
     * [CLAIM_FOLDER]. Makes one when there is neither, and [found] records its id before it is checked. Null when the
     * folder [known] names is named otherwise, or an entry that isn't a directory has the name, so no claim folder is
     * used that the listing can't show is the claim folder, and none is made again.
     */
    fun claimFolder(known: String?, found: (String) -> Unit): String? {
        val wanted = "$CLAIM_FOLDER/"
        val entries = entriesWithClaimFolder()
        if (known != null) entries[known]?.let { return known.takeIf { _ -> it == wanted } }
        entries.entries.firstOrNull { it.value == wanted }?.let { return it.key.also(found) }
        if (CLAIM_FOLDER in entries.values) return null
        calls.checkpoint()
        val id = documents.createFolder(CLAIM_FOLDER)
        found(id)
        return id.takeIf { entriesWithClaimFolder()[id] == wanted }
    }

    /**
     * Moves [copy] into [folder] and returns the id the provider gives it there, or null when the provider says the
     * move failed. It may have moved the copy anyway, so [unmoved] decides what became of it.
     */
    fun move(copy: TreeCopy, folder: String): String? {
        calls.checkpoint()
        return try {
            documents.move(copy.id, folder)
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            null
        }
    }

    /**
     * What became of a claimed [copy] without a recorded moved id: [Claim.Unclaimed] while it is still at the top of
     * the tree, and otherwise [Claim.Kept], since nothing proves that anything the claim folder holds is the copy.
     */
    fun unmoved(copy: TreeCopy): Claim = if (copy.id in entriesWithClaimFolder()) Claim.Unclaimed else Claim.Kept

    /**
     * Deletes [moved], the id a move of a copy into the claim folder returned, only while it reads as [digest] and,
     * checked just before the delete, [retained] holds.
     */
    fun settle(moved: String, digest: String, retained: () -> Boolean): Claim {
        val actual = try {
            digestOf(moved)
        } catch (_: FileNotFoundException) {
            return Claim.Kept
        }
        if (actual != digest) return Claim.Kept
        if (!retained()) return Claim.Waiting
        calls.checkpoint()
        documents.delete(moved)
        return Claim.Deleted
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
     * as the copy cleanup meant to delete, one whose move was never recorded, a protected one, or a claimed copy kept
     * while too few newer ones remained. A fresh install has no records of them, so recovery reads them from here.
     */
    private fun candidates(): Set<String> {
        val entries = entriesWithClaimFolder()
        var remaining = capacity.maxFiles - entries.size
        val copies = copyIds(entries).toMutableSet()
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
