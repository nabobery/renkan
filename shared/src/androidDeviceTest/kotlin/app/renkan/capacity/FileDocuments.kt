package app.renkan.capacity

import app.renkan.library.access.FolderChildren
import app.renkan.library.access.FolderTooLargeException
import app.renkan.library.access.LocalDocument
import app.renkan.library.access.LocalDocuments
import app.renkan.library.access.SkippedEntry
import app.renkan.library.index.ChapterIndex
import app.renkan.library.index.ChapterPages
import app.renkan.library.index.LocalChapterIndexer
import java.io.File
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption.READ
import kotlin.time.Instant

/**
 * Files and folders this device holds, reached by their own paths, so that a device run reads the chapters
 * it wrote. The app reads a person's documents a different way, and this is the least the library needs.
 */
class FileDocuments : LocalDocuments {

    override suspend fun children(folder: LocalDocument, limit: Int): FolderChildren {
        val directory = File(folder.reference)
        val names = directory.list()?.sorted() ?: throw IOException("${directory.absolutePath} cannot be listed.")
        val documents = ArrayList<LocalDocument>()
        val skipped = ArrayList<SkippedEntry>()
        for ((visited, name) in names.withIndex()) {
            if (visited == limit) throw FolderTooLargeException(folder.name)
            val file = File(directory, name)
            if (file.isFile || file.isDirectory) {
                documents += describe(file).copy(grant = folder.grant)
            } else {
                skipped += SkippedEntry(file.canonicalPath, name)
            }
        }
        return FolderChildren(documents, skipped)
    }

    override suspend fun index(document: LocalDocument, indexer: LocalChapterIndexer): ChapterIndex {
        val file = existing(document.reference, document.isFolder)
        return if (document.isFolder) {
            indexer.indexFolder(file.toPath())
        } else {
            indexer.indexArchive(modifiedAt(file)) { FileChannel.open(file.toPath(), READ) }
        }
    }

    override suspend fun locate(reference: String, grant: String?, isFolder: Boolean): LocalDocument? =
        File(reference).takeIf { it.isFile || it.isDirectory }?.takeIf { it.isDirectory == isFolder }
            ?.let { describe(it).copy(grant = grant) }

    override fun nameInFolder(folder: LocalDocument, reference: String): String? {
        val file = File(reference)
        return file.name.takeIf { file.parentFile?.canonicalPath == File(folder.reference).canonicalPath }
    }

    override suspend fun openPages(
        reference: String,
        grant: String?,
        isFolder: Boolean,
        indexer: LocalChapterIndexer,
    ): ChapterPages {
        val file = existing(reference, isFolder)
        return if (isFolder) {
            indexer.folderPages(file.toPath())
        } else {
            indexer.archivePages { FileChannel.open(file.toPath(), READ) }
        }
    }

    /** The document at [reference], which has to be there and to be what was expected. */
    private fun existing(reference: String, isFolder: Boolean): File = File(reference).canonicalFile.also { file ->
        if (!(file.isFile || file.isDirectory) || file.isDirectory != isFolder) {
            throw IOException("${file.absolutePath} is not what was chosen.")
        }
    }

    companion object {
        /** The document that [file] stands for, with the links in its path resolved, as a chosen file is. */
        fun describe(file: File): LocalDocument {
            val real = file.canonicalFile
            return LocalDocument(
                reference = real.path,
                grant = null,
                name = real.name,
                isFolder = real.isDirectory,
                modifiedAt = modifiedAt(real),
            )
        }

        private fun modifiedAt(file: File) = Instant.fromEpochMilliseconds(file.lastModified())
    }
}
