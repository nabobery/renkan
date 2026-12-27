package app.renkan.ui

import androidx.compose.runtime.saveable.Saver

internal enum class HomeRoute(segment: String, val origin: HomeRoute? = null) {
    Library("library"),
    History("history", Library),
    Browse("browse", Library),
    More("more", Library),

    Repositories("repositories", Browse),
    Sources("sources", Browse),
    Search("search", Sources),

    Settings("settings", More),
    Downloads("downloads", More),
    Storage("storage", More),
    Backup("backup", More),
    Backups("backups", More),
    Export("export", Backups),

    LibraryDownloads("downloads", Library),
    LibraryBackup("backup", Library),
    LibraryBackups("backups", Library),
    LibraryExport("export", LibraryBackups),
    LibrarySources("sources", Library),
    LibrarySearch("search", LibrarySources);

    val inSources get() = this == Sources || this == Search || this == LibrarySources || this == LibrarySearch
    val isQueue get() = this == Downloads || this == LibraryDownloads
    val isBackup get() = this == Backup || this == LibraryBackup

    private val id: String = if (origin == null) segment else "${origin.id}/$segment"

    companion object {
        val Saver = Saver<HomeRoute, Any>(
            save = { it.id },
            restore = { saved -> entries.firstOrNull { it.id == saved } ?: Library },
        )
    }
}
