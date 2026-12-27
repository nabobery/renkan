package app.renkan.library.offline

import app.renkan.library.storage.ChapterId

/**
 * The library's session monitor. Attachments and the last check before committing a release
 * take turns here. An attached or closing reader wins until its pages have closed.
 *
 * Retention takes the store's selection lock, starts the write, then briefly takes this monitor
 * to check readers and reserve the chapters. Only selection stays locked through commit or rollback.
 * A reader drops this monitor before waiting for selection and checks again before attaching.
 */
internal class ReaderAdmission(private val chapters: () -> Set<ChapterId> = { emptySet() }) {
    private val reserved = mutableMapOf<ChapterId, OfflineStore>()

    @Synchronized
    fun open(): Set<ChapterId> = chapters()

    @Synchronized
    fun reserve(store: OfflineStore, candidates: Set<ChapterId>): Boolean {
        if (chapters().any { it in candidates }) return false
        for (chapter in candidates) reserved[chapter] = store
        return true
    }

    @Synchronized
    fun finishMarking() = reserved.clear()

    @Synchronized
    fun isReserved(chapter: ChapterId): Boolean = chapter in reserved

    suspend fun <T> admit(chapter: ChapterId, attach: () -> T): T {
        while (true) {
            val store = synchronized(this) { reserved[chapter] ?: return attach() }
            store.awaitSelection()
        }
    }
}
