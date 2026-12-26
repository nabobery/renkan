package app.renkan.library.downloads

import app.renkan.library.storage.ChapterId
import app.renkan.library.storage.DownloadOrigin
import app.renkan.library.storage.DownloadRequest
import app.renkan.library.storage.EditionId
import app.renkan.library.storage.LibraryWriter
import app.renkan.library.storage.NewChapterRule
import app.renkan.library.storage.OfflineCopyState
import kotlin.time.Instant

/** What a title's rules ask to download when a refresh adds chapters. See ADR 0035. */
object DownloadRules {
    /**
     * Asks, in [writer]'s write, to download the chapters of [newChapterIds] that are unread as [NextUnread] sees
     * them and neither downloaded nor requested, in that order, when the edition's rule is [NewChapterRule.Queue].
     * Call it in the write that stores the listing, so the requests commit with it. Asks for nothing when the edition
     * is not in the library, or is hidden and not every hidden category of it is included. Leaving the title out of
     * scheduled runs changes nothing here. Returns the new requests.
     */
    fun queueNewChapters(writer: LibraryWriter, editionId: EditionId, newChapterIds: List<ChapterId>, at: Instant): List<DownloadRequest> {
        if (newChapterIds.isEmpty() || writer.settings.newChapters(editionId) != NewChapterRule.Queue) return emptyList()
        val candidate = writer.refresh.candidate(editionId) ?: return emptyList()
        val inLibrary = candidate.added && !candidate.removed
        if (!inLibrary || !writer.refresh.includedHiddenCategories().containsAll(candidate.hiddenCategories)) return emptyList()
        val claimed = writer.imports.chapters(editionId).filter { it.hasActiveClaim }.mapTo(HashSet()) { it.chapterId }
        val chapters = newChapterIds.distinct().map { chapter ->
            NextUnreadChapter(
                id = chapter,
                listed = writer.remote.isListed(chapter) == true,
                completed = writer.readingProgress(chapter).completed,
                claimed = chapter in claimed,
                downloaded = writer.manifestRevisions(chapter).any { writer.offline.copyOf(chapter, it.id)?.state == OfflineCopyState.Complete },
                requested = writer.downloads.requestFor(chapter) != null,
            )
        }
        val picked = NextUnread.pick(chapters, chapters.size)
        return if (picked.isEmpty()) emptyList() else writer.downloads.enqueue(picked, DownloadOrigin.Rule, at)
    }
}
