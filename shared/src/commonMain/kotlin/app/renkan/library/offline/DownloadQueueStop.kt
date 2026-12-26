package app.renkan.library.offline

/** Why the whole queue stopped. Kept in memory only. */
enum class DownloadQueueStop {
    /** The device has no room for the next page and the margin. */
    StorageFull,

    /** The device refused a page's file or gave back other bytes. */
    StorageUnavailable,

    /** The library could not store how an attempt ended, or anything else the queue had to write. */
    StatusNotSaved,
}
