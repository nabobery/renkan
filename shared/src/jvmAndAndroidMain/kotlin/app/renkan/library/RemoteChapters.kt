package app.renkan.library

import app.renkan.library.index.ChapterPages
import app.renkan.library.storage.ChapterId
import app.renkan.library.storage.ManifestRevisionId

/** Reaches the chapters that come from a source, which have no files. */
interface RemoteChapters {
    /**
     * The pages of [chapterId], whose images are requested as they are read. Asks the source how
     * many there are, and records that, only when the library does not know yet or when the person
     * chose to replace revision [replacing], so a chapter that was opened before opens offline.
     *
     * @throws java.io.IOException when the source does not answer.
     */
    suspend fun open(chapterId: ChapterId, replacing: ManifestRevisionId? = null): ChapterPages
}
