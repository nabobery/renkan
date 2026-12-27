package app.renkan.ui

import androidx.compose.runtime.saveable.SaverScope
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class HomeRouteTest {
    private val scope = SaverScope { it is String }

    @Test
    fun everyRouteKeepsItsRootChildAndReturnOrigin() {
        for (route in HomeRoute.entries) {
            val saved = with(HomeRoute.Saver) { scope.save(route) }
            assertIs<String>(saved)
            assertEquals(route, HomeRoute.Saver.restore(saved))
        }
    }

    @Test
    fun unknownOrMismatchedIdsAndOldFlagsReturnToLibrary() {
        val invalid = listOf(
            "", "unknown//library", "sources/export/library", "sources/search/backups",
            "backups/export", "library/storage/library/extra", true, 1,
        )
        for (value in invalid) {
            assertEquals(HomeRoute.Library, HomeRoute.Saver.restore(value), value.toString())
        }
    }

    @Test
    fun backReturnsThroughTheParentAndLibraryHandsBackToTheHost() {
        assertEquals(HomeRoute.Sources, HomeRoute.Search.origin)
        assertEquals(HomeRoute.Backups, HomeRoute.Export.origin)
        for (route in listOf(HomeRoute.Sources, HomeRoute.Repositories)) {
            assertEquals(HomeRoute.Browse, route.origin)
        }
        for (route in listOf(HomeRoute.Downloads, HomeRoute.Storage, HomeRoute.Settings, HomeRoute.Backup, HomeRoute.Backups)) {
            assertEquals(HomeRoute.More, route.origin)
        }
        assertEquals(HomeRoute.LibrarySources, HomeRoute.LibrarySearch.origin)
        assertEquals(HomeRoute.LibraryBackups, HomeRoute.LibraryExport.origin)
        for (route in listOf(
            HomeRoute.History, HomeRoute.Browse, HomeRoute.More, HomeRoute.LibraryDownloads,
            HomeRoute.LibraryBackup, HomeRoute.LibraryBackups, HomeRoute.LibrarySources,
        )) {
            assertEquals(HomeRoute.Library, route.origin)
        }
        assertEquals(null, HomeRoute.Library.origin)
    }
}
