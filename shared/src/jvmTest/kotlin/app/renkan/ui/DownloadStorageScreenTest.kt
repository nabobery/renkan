package app.renkan.ui

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.v2.runComposeUiTest
import app.renkan.library.downloads.DownloadStorage
import app.renkan.library.downloads.DownloadUsage
import app.renkan.library.downloads.Retention
import app.renkan.library.downloads.RetentionPreview
import app.renkan.library.downloads.StoredDownload
import app.renkan.library.storage.ChapterId
import app.renkan.library.storage.EditionId
import app.renkan.library.storage.OfflineCopyId
import app.renkan.library.storage.OfflineCopyState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days

@OptIn(ExperimentalTestApi::class)
class DownloadStorageScreenTest {
    @Test
    fun previewIsCancellableAndKeepAndDeleteActOnTheShownCopy() = runComposeUiTest {
        var copy = StoredDownload(
            OfflineCopyId.random(), EditionId("edition"), ChapterId("chapter"), "A title", "One", 1, true,
            OfflineCopyState.Complete, false, 123L,
        )
        var rule: Retention = Retention.Off
        var deleted = false
        val storage = object : DownloadStorage {
            override suspend fun usage() = DownloadUsage(rule, if (deleted) emptyList() else listOf(copy))
            override suspend fun preview(rule: Retention) = RetentionPreview(rule, listOf(copy))
            override suspend fun apply(preview: RetentionPreview): Boolean {
                rule = preview.rule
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
        setContent { RenkanTheme(darkTheme = false) { DownloadStorageScreen(storage) {} } }
        onNodeWithText("Keep").performScrollTo().performClick()
        onNodeWithText("Stop keeping").performScrollTo().performClick()
        onNodeWithText("After a delay").performScrollTo().performClick()
        onNodeWithText("Preview").performScrollTo().performClick()
        onNodeWithText("Release 1 copy now (123 B)").assertExists()
        onNodeWithText("Cancel").performClick()
        assertEquals(Retention.Off, rule)
        onNodeWithText("Preview").performClick()
        onNodeWithText("Apply rule").performClick()
        waitForIdle()
        assertEquals(Retention.AfterDelay(7.days), rule)
        onNodeWithText("Delete").performScrollTo().performClick()
        onNodeWithText("Delete download").performClick()
        waitForIdle()
        assertTrue(deleted)
        onNodeWithText("No downloads").assertExists()
    }
}
