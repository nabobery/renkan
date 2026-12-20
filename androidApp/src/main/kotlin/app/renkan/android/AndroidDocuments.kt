package app.renkan.android

import android.content.ContentResolver
import android.content.Intent
import android.database.Cursor
import android.net.Uri
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import androidx.core.net.toUri
import app.renkan.library.access.ArchiveStaging
import app.renkan.library.access.FolderChildren
import app.renkan.library.access.FolderTooLargeException
import app.renkan.library.access.ListingIncompleteException
import app.renkan.library.access.LocalDocument
import app.renkan.library.access.LocalDocuments
import app.renkan.library.access.TreePermissions
import app.renkan.library.index.BlockingCalls
import app.renkan.library.index.ChapterFolder
import app.renkan.library.index.ChapterIndex
import app.renkan.library.index.ChapterPages
import app.renkan.library.index.FolderFile
import app.renkan.library.index.LocalChapterIndexer
import app.renkan.library.index.withBlockingCalls
import java.io.FileNotFoundException
import java.io.InputStream
import java.nio.channels.FileChannel
import java.nio.channels.SeekableByteChannel
import kotlin.time.Instant

/**
 * Documents reached through the Storage Access Framework.
 *
 * A reference is the plain document URI built from the provider's authority and document ID, so a
 * file chosen directly and the same file inside a chosen tree have one reference. The grant is the
 * URI the picker returned, a document URI or a tree URI, and documents are opened through it.
 * Archives whose descriptor cannot seek, such as a provider's pipe, are copied with [staging].
 *
 * Every provider query and open carries a [CancellationSignal] that cancelling the caller
 * triggers, so a stalled provider cannot hold an action. A listing the provider reports as still
 * loading or failed is refused with [ListingIncompleteException] instead of being used in part.
 * Other provider failures surface as [FileNotFoundException]s.
 */
class AndroidDocuments(private val resolver: ContentResolver, private val staging: ArchiveStaging) : LocalDocuments {

    /** The document the picker returned: a single document, or the root of a tree. */
    suspend fun describePicked(uri: Uri, isTree: Boolean): LocalDocument = withBlockingCalls { calls ->
        val documentUri = if (isTree) {
            provider { DocumentsContract.buildDocumentUriUsingTree(uri, DocumentsContract.getTreeDocumentId(uri)) }
        } else {
            uri
        }
        describe(documentUri, uri.toString(), calls) ?: throw FileNotFoundException("The provider has no $uri.")
    }

    override suspend fun children(folder: LocalDocument, limit: Int): FolderChildren = withBlockingCalls { calls ->
        val tree = treeOf(folder)
        val found = ArrayList<LocalDocument>()
        queryChildren(tree, folder, calls) { row ->
            if (found.size == limit) throw FolderTooLargeException(folder.name)
            found += row.toDocument(tree.authority, folder.grant)
            true
        }
        FolderChildren(found, skipped = emptyList())
    }

    override suspend fun index(document: LocalDocument, indexer: LocalChapterIndexer): ChapterIndex {
        if (document.isFolder) return indexer.indexFolder(DocumentFolder(document), document.modifiedAt)
        val uri = openUri(document.reference, document.grant)
        // Kept outside the call, so a descriptor opened just as the caller is cancelled is still closed.
        var opened: ParcelFileDescriptor? = null
        try {
            withBlockingCalls { calls -> opened = openDescriptor(uri, calls) }
            val descriptor = opened!!
            return if (descriptor.statSize >= 0) {
                // The indexer reads an archive through one channel, so this descriptor serves the whole index.
                var unread: SeekableByteChannel? = ParcelFileDescriptor.AutoCloseInputStream(descriptor).channel
                indexer.indexArchive(document.modifiedAt) {
                    unread?.also { unread = null } ?: throw IllegalStateException("The archive was opened once already.")
                }
            } else {
                staging.withStagedCopy({ ParcelFileDescriptor.AutoCloseInputStream(descriptor) }) { copy ->
                    indexer.indexArchive(document.modifiedAt) { FileChannel.open(copy) }
                }
            }
        } finally {
            opened?.close()
        }
    }

    /**
     * Folder pages are opened by the document IDs of one listing. An archive is opened when the
     * first page is read and kept open for the pages that follow: in place when its descriptor can
     * seek, and otherwise copied with [staging] and read from the copy, which is deleted when the
     * archive is closed. Closing the pages closes the archive. So does a page read that is
     * interrupted, and the next read then opens it again, copying it again when it cannot be read in
     * place.
     */
    override suspend fun openPages(reference: String, grant: String?, isFolder: Boolean, indexer: LocalChapterIndexer): ChapterPages {
        val document = locate(reference, grant, isFolder) ?: throw FileNotFoundException("$reference can no longer be opened.")
        if (isFolder) return indexer.folderPages(DocumentFolder(document))
        val uri = openUri(reference, grant)
        return indexer.archivePages {
            // Kept outside the call, so a descriptor opened just as the caller is cancelled is still closed.
            var opened: ParcelFileDescriptor? = null
            try {
                withBlockingCalls { calls -> opened = openDescriptor(uri, calls) }
                val descriptor = opened!!
                if (descriptor.statSize >= 0) {
                    ParcelFileDescriptor.AutoCloseInputStream(descriptor).channel.also { opened = null }
                } else {
                    staging.stagedChannel { ParcelFileDescriptor.AutoCloseInputStream(descriptor).also { opened = null } }
                }
            } finally {
                opened?.close()
            }
        }
    }

    override suspend fun locate(reference: String, grant: String?, isFolder: Boolean): LocalDocument? = withBlockingCalls { calls ->
        if (grant == null || resolver.persistedUriPermissions.none { it.isReadPermission && it.uri.toString() == grant }) {
            null
        } else {
            try {
                describe(openUri(reference, grant), grant, calls)?.takeIf { it.isFolder == isFolder }
            } catch (_: FileNotFoundException) {
                null
            }
        }
    }

    override fun discardStagedCopies() = staging.clear()

    /** The files directly inside a chapter folder, opened by document ID. */
    private inner class DocumentFolder(private val folder: LocalDocument) : ChapterFolder {
        private val tree = treeOf(folder)

        override fun list(calls: BlockingCalls, visit: (FolderFile) -> Boolean) =
            queryChildren(tree, folder, calls) { visit(FolderFile(it.name, it.id, it.isFolder, it.size)) }

        override fun open(file: FolderFile, calls: BlockingCalls): InputStream {
            val uri = provider { DocumentsContract.buildDocumentUriUsingTree(tree, file.handle) }
            val signal = CancellationSignal()
            val asset = calls.run(signal::cancel) { provider { resolver.openAssetFileDescriptor(uri, "r", signal) } }
                ?: throw FileNotFoundException("The provider cannot open $uri.")
            return try {
                asset.createInputStream()
            } catch (failure: Throwable) {
                asset.close()
                throw failure
            }
        }
    }

    private class Row(val id: String, val name: String, val isFolder: Boolean, val size: Long?, val modifiedAt: Instant?) {
        fun toDocument(authority: String?, grant: String?) =
            LocalDocument(DocumentsContract.buildDocumentUri(authority, id).toString(), grant, name, isFolder, modifiedAt)
    }

    private fun describe(documentUri: Uri, grant: String, calls: BlockingCalls): LocalDocument? =
        query(documentUri, calls)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.row().toDocument(documentUri.authority, grant) else null
        }

    /** Passes the children of [folder] to [visit] until it returns false. */
    private fun queryChildren(tree: Uri, folder: LocalDocument, calls: BlockingCalls, visit: (Row) -> Boolean) {
        val children = provider { DocumentsContract.buildChildDocumentsUriUsingTree(tree, documentId(folder.reference)) }
        val cursor = query(children, calls) ?: throw FileNotFoundException("The provider cannot list ${folder.name}.")
        cursor.use {
            val extras = cursor.extras
            if (extras.getBoolean(DocumentsContract.EXTRA_LOADING) || extras.getString(DocumentsContract.EXTRA_ERROR) != null) {
                throw ListingIncompleteException(folder.name)
            }
            while (cursor.moveToNext()) {
                calls.checkpoint()
                if (!visit(cursor.row())) return
            }
        }
    }

    private fun query(uri: Uri, calls: BlockingCalls): Cursor? {
        val signal = CancellationSignal()
        return calls.run(signal::cancel) { provider { resolver.query(uri, COLUMNS, null, null, null, signal) } }
    }

    private fun openDescriptor(uri: Uri, calls: BlockingCalls): ParcelFileDescriptor {
        val signal = CancellationSignal()
        return calls.run(signal::cancel) { provider { resolver.openFileDescriptor(uri, "r", signal) } }
            ?: throw FileNotFoundException("The provider cannot open $uri.")
    }

    private fun Cursor.row(): Row {
        val id = getString(0)
        return Row(
            id = id,
            name = getString(1)?.takeIf { it.isNotBlank() } ?: id,
            isFolder = getString(2) == Document.MIME_TYPE_DIR,
            size = if (isNull(3)) null else getLong(3),
            modifiedAt = if (isNull(4) || getLong(4) <= 0) null else Instant.fromEpochMilliseconds(getLong(4)),
        )
    }

    private fun treeOf(folder: LocalDocument): Uri =
        folder.grant?.toUri()?.takeIf { DocumentsContract.isTreeUri(it) }
            ?: throw FileNotFoundException("${folder.name} was not chosen as a folder.")

    /** The URI that opens [reference] through [grant]: a document of the granted tree, or the granted document itself. */
    private fun openUri(reference: String, grant: String?): Uri {
        val granted = grant?.toUri() ?: throw FileNotFoundException("No grant opens $reference.")
        return if (DocumentsContract.isTreeUri(granted)) {
            provider { DocumentsContract.buildDocumentUriUsingTree(granted, documentId(reference)) }
        } else {
            granted
        }
    }

    private fun documentId(reference: String): String = provider { DocumentsContract.getDocumentId(reference.toUri()) }

    private companion object {
        val COLUMNS = arrayOf(
            Document.COLUMN_DOCUMENT_ID,
            Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE,
            Document.COLUMN_SIZE,
            Document.COLUMN_LAST_MODIFIED,
        )

        /** Runs a provider call, reporting a revoked grant, a missing or stopped provider or a bad URI as a missing file. */
        inline fun <T> provider(call: () -> T): T =
            try {
                call()
            } catch (failure: SecurityException) {
                throw FileNotFoundException(failure.message).apply { initCause(failure) }
            } catch (failure: IllegalArgumentException) {
                throw FileNotFoundException(failure.message).apply { initCause(failure) }
            } catch (failure: IllegalStateException) {
                throw FileNotFoundException(failure.message).apply { initCause(failure) }
            } catch (failure: UnsupportedOperationException) {
                throw FileNotFoundException(failure.message).apply { initCause(failure) }
            }
    }
}

/** Persisted chapter reads and scheduled folder access. */
class AndroidGrants(private val resolver: ContentResolver) : TreePermissions {

    override fun held(): Set<String> =
        resolver.persistedUriPermissions.filter { it.isReadPermission }.mapTo(HashSet()) { it.uri.toString() }

    override fun heldWrites(): Set<String> =
        resolver.persistedUriPermissions.filter { it.isWritePermission && DocumentsContract.isTreeUri(it.uri) }
            .mapTo(HashSet()) { it.uri.toString() }

    override fun takeTree(tree: String) {
        val uri = tree.toUri()
        require(uri.scheme == ContentResolver.SCHEME_CONTENT && DocumentsContract.isTreeUri(uri))
        resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
    }

    override fun releaseWrite(tree: String) {
        resolver.releasePersistableUriPermission(tree.toUri(), Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
    }

    override fun release(grant: String) {
        resolver.releasePersistableUriPermission(grant.toUri(), Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
}
