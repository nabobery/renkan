package app.renkan.backup

import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import app.renkan.library.LibraryState
import app.renkan.library.access.ArchiveStaging
import app.renkan.reader.ResourceBudget
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class PickedBackupPreviewTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val original = File(context.cacheDir, PickedFileProvider.BACKUP)
    private val copies = File(context.noBackupFilesDir, "preview-test")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val limits = BackupLimits(maxCompressedBytes = 1_000)
    private val backups = BackupController(
        { null }, ArchiveStaging(copies.toPath(), limits.maxCompressedBytes),
        MutableStateFlow(LibraryState(loaded = true, categoriesCurrent = true)),
        ResourceBudget(1), 1, scope, previewDecode(limits), limits,
    )

    // One series (source 1, key a, title One) with sync field 106, so the decoder asks which app wrote it.
    private val needsApp = "0a0d08011201611a034f6e65d00605".hexToByteArray()

    @AfterTest
    fun tearDown() = runBlocking<Unit> {
        backups.end()
        scope.cancel()
        original.delete()
        copies.deleteRecursively()
    }

    private suspend fun choose(name: String): BackupState {
        val uri = Uri.parse("content://${context.packageName}.picked/$name")
        backups.choose { PickedUri(context.contentResolver, uri) }
        return withTimeout(10_000) { backups.state.first { it !is BackupState.Working } }
    }

    @Test
    fun replacingTheDocumentWhileNamingTheAppOnlyAffectsTheNextPick() = runBlocking<Unit> {
        val before = context.contentResolver.persistedUriPermissions.map { it.uri }
        original.writeBytes(needsApp)
        assertIs<BackupState.AppNeeded>(choose(PickedFileProvider.BACKUP))
        original.writeBytes("0a0a08011201611a0354776f".hexToByteArray())
        backups.readAs(AndroidBackupApp.Mihon)
        val first = withTimeout(10_000) { backups.state.first { it is BackupState.Shown || it is BackupState.Idle } }
        assertEquals("One", assertIs<BackupState.Shown>(first).preview.titles.rows.single().title)
        assertTrue(copies.listFiles().isNullOrEmpty())
        val next = assertIs<BackupState.Shown>(choose(PickedFileProvider.BACKUP))
        assertEquals("Two", next.preview.titles.rows.single().title)
        assertTrue(copies.listFiles().isNullOrEmpty())
        assertEquals(before, context.contentResolver.persistedUriPermissions.map { it.uri })
    }

    @Test
    fun revokedShortAndOversizedDocumentsHaveDistinctRefusals() = runBlocking<Unit> {
        assertEquals(BackupState.Idle(PreviewProblem.Unavailable), choose(PickedFileProvider.REVOKED))
        assertEquals(BackupState.Idle(PreviewProblem.Unavailable), choose(PickedFileProvider.FAILING_PIPE))
        assertEquals(BackupState.Idle(PreviewProblem.Incomplete), choose(PickedFileProvider.SHORT_PIPE))
        original.writeBytes(needsApp.copyOf(needsApp.size - 1))
        assertEquals(BackupState.Idle(PreviewProblem.Unreadable), choose(PickedFileProvider.BACKUP))
        original.writeBytes(ByteArray(limits.maxCompressedBytes.toInt() + 1))
        assertEquals(BackupState.Idle(PreviewProblem.TooLarge), choose(PickedFileProvider.BACKUP))
        assertTrue(copies.listFiles().isNullOrEmpty())
    }
}
