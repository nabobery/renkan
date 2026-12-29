package app.renkan.ui

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.v2.runComposeUiTest
import app.renkan.library.LibraryState
import app.renkan.library.LocalLibrary
import app.renkan.library.downloads.DownloadStorage
import app.renkan.library.downloads.DownloadUsage
import app.renkan.library.downloads.Retention
import app.renkan.library.downloads.RetentionPreview
import app.renkan.library.downloads.StoredDownload
import app.renkan.library.storage.ChapterId
import app.renkan.library.storage.EditionId
import app.renkan.library.storage.OfflineCopyId
import app.renkan.library.storage.OfflineCopyStaleException
import app.renkan.library.storage.OfflineCopyState
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlinx.coroutines.CompletableDeferred

@OptIn(ExperimentalTestApi::class)
class DownloadStorageScreenTest {
    private open class Storage : DownloadStorage {
        var copy = StoredDownload(
            OfflineCopyId.random(), EditionId("edition"), ChapterId("chapter"), "A title", "One", 1, true,
            OfflineCopyState.Complete, false, 123L,
        )
        var rule: Retention = Retention.Off
        var deleted = false

        override suspend fun usage() = DownloadUsage(rule, if (deleted) emptyList() else listOf(copy))
        override suspend fun preview(rule: Retention) = RetentionPreview(rule, if (deleted) emptyList() else listOf(copy))
        override suspend fun apply(preview: RetentionPreview): Boolean {
            rule = preview.rule
            if (copy in preview.copies) deleted = true
            return true
        }
        override suspend fun keep(id: OfflineCopyId, kept: Boolean) {
            assertEquals(copy.id, id)
            copy = copy.copy(kept = kept)
        }
        override suspend fun delete(download: StoredDownload) {
            assertEquals(copy, download)
            deleted = true
        }
    }

    @Test
    fun keepAndCancelPreserveTheCopyUntilTheRuleIsApplied() = runComposeUiTest {
        val storage = Storage()
        setContent { RenkanTheme(darkTheme = false) { DownloadStorageScreen(storage) {} } }
        onNodeWithText("Keep").performScrollTo().performClick()
        onNodeWithText("Stop keeping").performScrollTo()
        onNodeWithText("Delete").assertDoesNotExist()
        onNodeWithText("Stop keeping").performClick()
        onNodeWithText("After a delay").performScrollTo().performClick()
        onNodeWithText("Preview").performScrollTo().performClick()
        onNodeWithText("Release 1 copy now (123 B)").assertExists()
        onNodeWithText("Cancel").performClick()
        assertEquals(Retention.Off, storage.rule)
        onNodeWithText("Preview").performClick()
        onNodeWithText("Apply rule").performClick()
        waitForIdle()
        assertEquals(Retention.AfterDelay(7.days), storage.rule)
        onNodeWithText("No downloads").assertExists()
    }

    @Test
    fun deletingADesktopCopyWarnsThatItCannotBeDownloadedAgain() = runComposeUiTest {
        val storage = Storage()
        val fixture = LibraryScreenTest()
        val library = object : LocalLibrary by fixture.libraryForHome(LibraryState(loaded = true)) {
            override val downloadStorage = storage
        }
        setContent { RenkanApp(library = library) }
        onNodeWithText("More").performClick()
        onNodeWithText("Download storage").performClick()
        onNodeWithText("Delete").performScrollTo().performClick()
        onNodeWithText("You can't download this chapter again on this device.", substring = true).assertExists()
        onNodeWithText("Cancel").performClick()
        assertTrue(!storage.deleted)
    }

    @Test
    fun manualDeletionRemovesTheShownCopy() = runComposeUiTest {
        val storage = Storage()
        setContent { RenkanTheme(darkTheme = false) { DownloadStorageScreen(storage) {} } }
        onNodeWithText("Delete").performScrollTo().performClick()
        onNodeWithText("Delete download").performClick()
        waitForIdle()
        assertTrue(storage.deleted)
        onNodeWithText("No downloads").assertExists()
    }

    @Test
    fun removedEditionsAreIdentifiedInStorage() = runComposeUiTest {
        val storage = Storage().apply { copy = copy.copy(removed = true) }
        setContent { RenkanTheme(darkTheme = false) { DownloadStorageScreen(storage) {} } }
        onNodeWithText("A title · Removed · 123 B").performScrollTo()
    }

    @Test
    fun confirmationWaitsForUsageAndAChangedPlanRequiresAnotherPreview() = runComposeUiTest {
        val refreshing = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val storage = object : Storage() {
            var requested: Retention? = null
            var applied: Retention? = null
            override suspend fun preview(rule: Retention): RetentionPreview {
                requested = rule
                return super.preview(rule)
            }
            override suspend fun usage(): DownloadUsage {
                if (requested != null) {
                    refreshing.complete(Unit)
                    finish.await()
                }
                return super.usage()
            }
            override suspend fun apply(preview: RetentionPreview): Boolean {
                applied = preview.rule
                return false
            }
        }
        setContent { RenkanTheme(darkTheme = false) { DownloadStorageScreen(storage) {} } }
        onNodeWithText("Keep last per title").performScrollTo().performClick()
        onNode(hasSetTextAction()).performScrollTo().performTextReplacement("12")
        onNodeWithText("Preview").performScrollTo().performClick()
        try {
            waitUntil { refreshing.isCompleted }
            onNodeWithText("Apply rule").assertDoesNotExist()
        } finally {
            finish.complete(Unit)
        }
        onNodeWithText("Apply rule").performClick()
        onNodeWithText("Downloads changed. Preview the rule again.").assertExists()
        onNodeWithText("Keep last per title").assertIsSelected()
        onNode(hasSetTextAction()).assertTextContains("12")
        assertEquals(Retention.LastPerTitle(12), storage.applied)
        assertEquals(Retention.Off, storage.rule)
    }

    @Test
    fun staleKeepAndDeleteRefreshTheListAndExplainWhatChanged() = runComposeUiTest {
        val storage = object : Storage() {
            override suspend fun keep(id: OfflineCopyId, kept: Boolean) {
                copy = copy.copy(name = "Two")
                throw OfflineCopyStaleException("Changed")
            }
            override suspend fun delete(download: StoredDownload) {
                copy = copy.copy(state = OfflineCopyState.Releasing)
                throw OfflineCopyStaleException("Changed")
            }
        }
        val changed = "Downloads changed. Check the list and try again."
        setContent { RenkanTheme(darkTheme = false) { DownloadStorageScreen(storage) {} } }
        onNodeWithText("Keep").performScrollTo().performClick()
        onNodeWithText(changed).assertExists()
        onNodeWithText("Two · 123 B").performScrollTo()
        onNodeWithText("Delete").performScrollTo().performClick()
        onNodeWithText("Delete download").performClick()
        onNodeWithText(changed).assertExists()
        onNodeWithText("Deleting").performScrollTo()
        onNodeWithText("Keep").assertDoesNotExist()
        onNodeWithText("Delete").assertDoesNotExist()
    }

    @Test
    fun aFileFailureAfterTheDeletionMarkShowsTheCommittedState() = runComposeUiTest {
        val storage = object : Storage() {
            override suspend fun delete(download: StoredDownload) {
                copy = download.copy(state = OfflineCopyState.Releasing)
                throw IOException("Could not remove the file")
            }
        }
        setContent { RenkanTheme(darkTheme = false) { DownloadStorageScreen(storage) {} } }
        onNodeWithText("Delete").performScrollTo().performClick()
        onNodeWithText("Delete download").performClick()
        onNodeWithText("Couldn’t update downloads. Check storage and try again.").assertExists()
        onNodeWithText("Deleting").performScrollTo()
        onNodeWithText("Delete").assertDoesNotExist()
        onNodeWithText("Keep").assertDoesNotExist()
    }
}
