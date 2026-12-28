package app.renkan.library

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import app.renkan.catalog.PackageFormat
import app.renkan.library.access.ArchiveStaging
import app.renkan.library.access.ChapterPicker
import app.renkan.library.access.LocalDocument
import app.renkan.library.access.NoGrants
import app.renkan.library.access.PathDocuments
import app.renkan.library.storage.ChapterId
import app.renkan.reader.DesktopPageImaging
import app.renkan.reader.PageReading
import app.renkan.reader.ReaderLimits
import app.renkan.reader.ReaderResources
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/** A list kept from an earlier read must never pass for the library's categories. */
class LibraryCategorySignalTest {

    private object NoPicker : ChapterPicker {
        override suspend fun pickArchive(): LocalDocument? = null
        override suspend fun pickFolder(): LocalDocument? = null
    }

    private fun library(test: suspend (String, LibraryController) -> Unit) {
        val root = Files.createTempDirectory("renkan-categories")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val path = root.resolve("library.db").toString()
            runBlocking {
                withTimeout(30_000) {
                    LibraryController(path, PackageFormat.Apk, PathDocuments(), NoPicker, NoGrants, scope).use { controller ->
                        assertTrue(controller.state.first { it.loaded }.categoriesCurrent)
                        test(path, controller)
                    }
                }
            }
        } finally {
            scope.cancel()
            root.toFile().deleteRecursively()
        }
    }

    /** Cancelling a controller's scope would leave its database open. */
    private suspend fun LibraryController.use(test: suspend (LibraryController) -> Unit) {
        try {
            test(this)
        } finally {
            withContext(NonCancellable) { close() }
        }
    }

    private fun change(path: String, sql: String) {
        val connection = BundledSQLiteDriver().open(path)
        try {
            connection.execSQL(sql)
        } finally {
            connection.close()
        }
    }

    @Test
    fun aListingThatFailsAfterACommitIsNotCurrentUntilOneSucceeds() = library { path, controller ->
        assertFalse(LibraryState(loaded = true).categoriesCurrent, "nothing is current by default")
        controller.createCategory("First")
        controller.state.first { state -> state.categoriesCurrent && state.categories.map { it.name } == listOf("First") }

        // The listing reads the history, and creating a category does not.
        change(path, "ALTER TABLE reading_history RENAME TO reading_history_away")
        controller.createCategory("Second")
        val failed = controller.state.first { !it.categoriesCurrent }
        assertTrue(failed.loaded && failed.writable, "neither tells that the list is old")
        assertEquals(listOf("First"), failed.categories.map { it.name })
        assertNull(failed.currentCategories)

        change(path, "ALTER TABLE reading_history_away RENAME TO reading_history")
        controller.createCategory("Third")
        val current = controller.state.first { it.categoriesCurrent }
        assertEquals(listOf("First", "Second", "Third"), current.currentCategories?.map { it.name })
    }

    @Test
    fun aFirstListingThatFailsIsNotCurrentUntilOneSucceeds() = library { path, earlier ->
        earlier.createCategory("First")
        earlier.state.first { it.categoriesCurrent && it.categories.isNotEmpty() }
        change(path, "ALTER TABLE reading_history RENAME TO reading_history_away")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            LibraryController(path, PackageFormat.Apk, PathDocuments(), NoPicker, NoGrants, scope).use { controller ->
                val failed = controller.state.first { it.loaded && it.writable }
                assertEquals(emptyList(), failed.categories)
                assertNull(failed.currentCategories, "an unread list is not an empty one")

                change(path, "ALTER TABLE reading_history_away RENAME TO reading_history")
                controller.createCategory("Second")
                assertEquals(listOf("First", "Second"), controller.state.first { it.categoriesCurrent }.currentCategories?.map { it.name })
            }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun aListingThatFailsWhileAChapterIsLookedUpIsNotCurrent() = library { path, earlier ->
        earlier.createCategory("First")
        earlier.state.first { it.categoriesCurrent && it.categories.isNotEmpty() }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val reading = PageReading(ReaderResources(ReaderLimits.Desktop, ArchiveStaging(Path.of("$path.pages"), maxBytes = 1)), DesktopPageImaging())
            LibraryController(path, PackageFormat.Apk, PathDocuments(), NoPicker, NoGrants, scope, reading = reading).use { controller ->
                assertEquals(1, controller.state.first { it.loaded }.currentCategories?.size)
                change(path, "ALTER TABLE remote_chapter RENAME TO remote_chapter_away")
                controller.openWhileWanted(ChapterId("unlisted"))
                assertNull(controller.state.value.currentCategories)
            }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun aLibraryThatCannotOpenIsNotCurrent() = library { path, _ ->
        // Opened apart, so the first controller never holds this file.
        val broken = "$path.other"
        Files.write(Path.of(broken), "not a database, only text".repeat(100).encodeToByteArray())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            LibraryController(broken, PackageFormat.Apk, PathDocuments(), NoPicker, NoGrants, scope).use { controller ->
                assertNull(controller.state.first { it.loaded }.currentCategories)
            }
        } finally {
            scope.cancel()
        }
    }
}
