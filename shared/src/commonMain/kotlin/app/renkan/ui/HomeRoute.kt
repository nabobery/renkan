package app.renkan.ui

import androidx.compose.runtime.saveable.Saver

internal enum class HomeRoute(
    private val root: String,
    private val child: String = "",
    val origin: HomeRoute? = null,
) {
    Library("library"),
    Downloads("library", "downloads", Library),
    Storage("library", "storage", Library),
    Settings("library", "settings", Library),
    Backup("library", "backup", Library),
    Repositories("repositories", origin = Library),
    Sources("sources", origin = Library),
    Search("sources", "search", Sources),
    Backups("backups", origin = Library),
    Export("backups", "export", Backups);

    val inSources get() = root == Sources.root

    private val id = "$root/$child/${origin?.root.orEmpty()}"

    companion object {
        val Saver = Saver<HomeRoute, Any>(
            save = { it.id },
            restore = { saved -> entries.firstOrNull { it.id == saved } ?: Library },
        )
    }
}
