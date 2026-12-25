package app.renkan.library

import app.renkan.library.index.ChapterPages
import app.renkan.library.storage.ChapterId
import app.renkan.library.storage.LibraryReader
import app.renkan.library.storage.ManifestRevisionId

/** Reaches the chapters that come from a source, which have no files. */
interface RemoteChapters {
    /**
     * The pages of [chapterId], whose images are requested as they are read. Asks the source how
     * many there are, and records that, only when the library does not know yet or when the person
     * chose to replace revision [replacing], so a chapter that was opened before opens offline.
     *
     * Each of [requires] is checked when the pages are opened, and again once the source is held, before each request.
     * [ChapterRequirement.InLibrary] is checked once more in the write that stores the pages the source lists.
     *
     * @throws java.io.IOException when the source does not answer.
     * @throws app.renkan.source.ChapterNotListedException when [ChapterRequirement.Listed] no longer holds.
     * @throws app.renkan.source.TitleNotInLibraryException when [ChapterRequirement.InLibrary] no longer holds.
     */
    suspend fun open(chapterId: ChapterId, replacing: ManifestRevisionId? = null, requires: Set<ChapterRequirement> = emptySet()): ChapterPages
}

/** What an opening of a chapter from its source requires before it asks the source anything. */
enum class ChapterRequirement {
    /** The source's last listing of the chapter's title has the chapter. */
    Listed,

    /** The chapter's title is in the library. */
    InLibrary,
}

/** Whether [chapterId]'s edition is in the library, which is all the download queue takes. */
internal fun LibraryReader.titleInLibrary(chapterId: ChapterId): Boolean =
    chapterEdition(chapterId)?.let(::edition)?.let { it.removedAt == null && it.added } == true
