package app.renkan.library.access

import app.renkan.library.index.ChapterIndex
import app.renkan.library.index.ChapterPages
import app.renkan.library.index.LocalChapterIndexer
import app.renkan.library.index.VerifiedDirectory
import app.renkan.library.index.attributesWithoutLinks
import app.renkan.library.index.withBlockingCalls
import java.io.IOException
import java.nio.channels.SeekableByteChannel
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardOpenOption.READ
import java.nio.file.attribute.BasicFileAttributes
import kotlin.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Files and folders reached by path, as on the desktop, where the app reads them directly. A
 * reference is the real absolute path, so links and differently spelled paths to one chosen file
 * agree. Only the chosen file or folder is reached through links. What a folder lists, and every
 * later lookup or read of a reference, follows no link, and only regular files and folders count,
 * so nothing outside the chosen location is read. Folders are listed, and the pages in them opened,
 * through a [VerifiedDirectory]. A chapter file is opened by its path, which needs no permission to
 * list its folder, and is checked again once it is open.
 */
class PathDocuments : LocalDocuments {

    override suspend fun children(folder: LocalDocument, limit: Int): FolderChildren = withBlockingCalls { calls ->
        val directory = Path.of(folder.reference)
        val found = ArrayList<LocalDocument>()
        val skipped = ArrayList<SkippedEntry>()
        VerifiedDirectory.open(directory).use { entries ->
            for ((visited, name) in entries.names().withIndex()) {
                calls.checkpoint()
                if (visited == limit) throw FolderTooLargeException(folder.name)
                val attributes = try {
                    entries.attributes(name)
                } catch (_: NoSuchFileException) {
                    continue // Removed while listing.
                }
                val path = directory.resolve(name)
                if (attributes.isRegularFile || attributes.isDirectory) {
                    found += document(path, attributes).copy(grant = folder.grant)
                } else {
                    skipped += SkippedEntry(path.toString(), name)
                }
            }
        }
        FolderChildren(found, skipped)
    }

    override suspend fun index(document: LocalDocument, indexer: LocalChapterIndexer): ChapterIndex {
        val path = Path.of(document.reference)
        val attributes = withContext(Dispatchers.IO) { current(path) }?.takeIf { it.isDirectory == document.isFolder }
            ?: throw NoSuchFileException(document.reference)
        return if (document.isFolder) {
            indexer.indexFolder(path)
        } else {
            indexer.indexArchive(modifiedAt(attributes)) { openFile(path, attributes) }
        }
    }

    override suspend fun openPages(reference: String, grant: String?, isFolder: Boolean, indexer: LocalChapterIndexer): ChapterPages {
        val path = Path.of(reference)
        val attributes = withContext(Dispatchers.IO) { current(path) }?.takeIf { it.isDirectory == isFolder }
            ?: throw NoSuchFileException(reference)
        return if (isFolder) {
            indexer.folderPages(path)
        } else {
            indexer.archivePages { openFile(path, attributes) }
        }
    }

    override suspend fun locate(reference: String, grant: String?, isFolder: Boolean): LocalDocument? = withContext(Dispatchers.IO) {
        val path = Path.of(reference)
        val attributes = current(path)?.takeIf { it.isDirectory == isFolder && Files.isReadable(path) }
        attributes?.let { document(path, it).copy(grant = grant) }
    }

    override fun nameInFolder(folder: LocalDocument, reference: String): String? = try {
        val path = Path.of(reference)
        path.fileName?.toString()?.takeIf { path.parent == Path.of(folder.reference) }
    } catch (_: InvalidPathException) {
        null
    }

    companion object {
        /**
         * The file or folder [path] leads to, reached through any links in it, as a person chose it.
         *
         * @throws IOException when it is missing or is neither a regular file nor a folder.
         */
        fun describe(path: Path): LocalDocument {
            val real = path.toRealPath()
            val attributes = Files.readAttributes(real, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            if (!attributes.isRegularFile && !attributes.isDirectory) throw IOException("$real is not a file or a folder.")
            return document(real, attributes)
        }

        /** The attributes of a regular file or folder at [path], when no part of [path] is a link. */
        private fun current(path: Path): BasicFileAttributes? = attributesWithoutLinks(path)

        /**
         * Opens the file at [path] that had [expected] attributes, and checks once it is open that
         * [path] still leads to that file through no link, so a link put in its place meanwhile is refused.
         */
        private fun openFile(path: Path, expected: BasicFileAttributes): SeekableByteChannel {
            val channel = Files.newByteChannel(path, READ, NOFOLLOW_LINKS)
            val found = current(path)
            if (found?.isRegularFile != true || found.fileKey() != expected.fileKey()) {
                channel.close()
                throw NoSuchFileException(path.toString(), null, "The file was moved or replaced.")
            }
            return channel
        }

        private fun document(path: Path, attributes: BasicFileAttributes) = LocalDocument(
            reference = path.toString(),
            grant = null,
            name = path.fileName?.toString() ?: path.toString(),
            isFolder = attributes.isDirectory,
            modifiedAt = modifiedAt(attributes),
        )

        private fun modifiedAt(attributes: BasicFileAttributes) = Instant.fromEpochMilliseconds(attributes.lastModifiedTime().toMillis())
    }
}

/** Grants for a platform that reads files directly and keeps no permissions. */
object NoGrants : GrantStore {
    override fun held(): Set<String> = emptySet()

    override fun release(grant: String) = Unit
}
