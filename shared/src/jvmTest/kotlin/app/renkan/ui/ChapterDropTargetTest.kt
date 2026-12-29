package app.renkan.ui

import androidx.compose.material3.Text
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import app.renkan.catalog.PackageFormat
import app.renkan.library.LibraryController
import app.renkan.library.access.ChapterDrops
import app.renkan.library.access.ChapterPicker
import app.renkan.library.access.DropPicker
import app.renkan.library.access.LocalDocument
import app.renkan.library.access.NoGrants
import app.renkan.library.access.PathDocuments
import java.nio.file.Files
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlin.test.Test

@OptIn(ExperimentalTestApi::class)
class ChapterDropTargetTest {

    private object NoDialogs : ChapterPicker {
        override suspend fun pickArchive(): LocalDocument? = null

        override suspend fun pickFolder(): LocalDocument? = null
    }

    @Test
    fun aRefusedDropSaysWhyUntilItIsDismissed() {
        val root = Files.createTempDirectory("renkan-drop-target")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val picker = DropPicker(NoDialogs)
        val library = LibraryController(root.resolve("library.db").toString(), PackageFormat.Jar, PathDocuments(), picker, NoGrants, scope)
        val drops = ChapterDrops(library, picker, scope)
        try {
            runComposeUiTest {
                setContent { ChapterDropTarget(drops) { Text("Library") } }
                drops.drop(listOf(root.resolve("one.cbz"), root.resolve("two.cbz")))
                onNodeWithText("Drop one file or folder at a time.").assertIsDisplayed()
                onNodeWithText("Library").assertIsDisplayed()
                onNodeWithText("Dismiss").performClick()
                onNodeWithText("Drop one file or folder at a time.").assertDoesNotExist()
                onNodeWithText("Library").assertIsDisplayed()
            }
        } finally {
            runBlocking { library.close() }
            scope.cancel()
            root.toFile().deleteRecursively()
        }
    }
}
