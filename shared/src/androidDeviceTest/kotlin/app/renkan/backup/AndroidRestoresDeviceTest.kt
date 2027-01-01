package app.renkan.backup

import android.app.ActivityManager
import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import app.renkan.capacity.CapacitySpec
import app.renkan.capacity.Shape
import app.renkan.capacity.endsMerge
import app.renkan.capacity.writeCapacityBackup
import app.renkan.catalog.PackageFormat
import app.renkan.library.LibraryController
import app.renkan.library.access.ChapterPicker
import app.renkan.library.access.FolderChildren
import app.renkan.library.access.GrantStore
import app.renkan.library.access.LocalDocument
import app.renkan.library.access.LocalDocuments
import app.renkan.library.index.ChapterIndex
import app.renkan.library.index.LocalChapterIndexer
import app.renkan.reader.ReaderLimits
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/**
 * Restores and merges files chosen through a document provider with [AndroidRestores] as the app would make it, with
 * this device's own free space and native memory.
 */
class AndroidRestoresDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val root = File(context.noBackupFilesDir, "android-restores-test")
    private val database = File(root, "library.db")
    private val copies = File(root, "backups")
    private val picked = File(context.cacheDir, PickedFileProvider.BACKUP)
    private val uri = Uri.parse("content://${context.packageName}.picked/${PickedFileProvider.BACKUP}")

    /** What the app leaves for backups beside an open chapter and everything else it holds. */
    private val available = Runtime.getRuntime().maxMemory() - ReaderLimits.Android.inputBytes - 32L * 1024 * 1024

    @AfterTest
    fun tearDown() {
        picked.delete()
        root.deleteRecursively()
    }

    private inner class App {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val library = LibraryController(database.path, PackageFormat.Apk, NoDocuments, NoDocuments, NoDocuments, scope)
        val restores = AndroidRestores(context, library, copies.toPath(), available, scope)

        suspend fun ready() {
            library.state.first { it.loaded && it.categoriesCurrent }
            window().status.first { it !is RestoreStatus.Loading }
        }

        fun window() = restores.openWindow { entry -> if (entry.claim()) PickedUri(context.contentResolver, uri) else null } as RestoreWindow

        suspend fun receipts(): Int = library.openDatabase().read { it.imports.receipts().size }

        suspend fun close() = withContext(NonCancellable) {
            try {
                withTimeout(15_000) { restores.end() }
            } finally {
                try {
                    withTimeout(15_000) { library.close() }
                } finally {
                    scope.cancel()
                }
            }
        }
    }

    private fun app(block: suspend App.() -> Unit) = runBlocking {
        val app = App()
        try {
            withTimeout(120_000) {
                app.ready()
                app.block()
            }
        } finally {
            app.close()
        }
    }

    private fun pick(spec: CapacitySpec) = picked.outputStream().use { writeCapacityBackup(spec, it) }

    private suspend fun RestoreWindow.chosen(): RestoreFrame {
        choose()
        return frame.first { it.state is BackupState.Shown || it.step == RestoreStep.Refused || it.merge?.let { merge -> merge.problem != null || merge.collections != null } == true }
    }

    @Test
    fun theNativeRoomIsWithinWhatTheDeviceHas() {
        val room = assertNotNull(androidNativeRoom(context)())
        val total = ActivityManager.MemoryInfo().also { context.getSystemService(ActivityManager::class.java).getMemoryInfo(it) }.totalMem
        assertTrue(room in 0..total, "$room of $total bytes")
    }

    @Test
    fun aPickedFileIsRestoredAndAnotherMergedWithoutLastingAccess() = app {
        val grants = context.contentResolver.persistedUriPermissions.map { it.uri }
        pick(CapacitySpec(Shape.Uniform, chapters = 100, seed = 1))
        val restore = window()
        assertIs<BackupState.Shown>(restore.chosen().state)
        restore.actions(restore.frame.first { it.canReview }).review()
        val reviewed = restore.frame.first { it.step == RestoreStep.Confirm || it.step == RestoreStep.Refused }
        assertEquals(RestoreStep.Confirm, reviewed.step, "${reviewed.state}")
        restore.actions(reviewed).confirm()
        val restored = assertIs<RestoreStatus.Imported>(restore.status.first { it is RestoreStatus.Imported })
        assertFalse(restored.isMerge)
        restore.current().end()
        assertEquals(1, receipts())

        pick(CapacitySpec(Shape.Uniform, chapters = 200, seed = 2))
        val merge = window()
        val asked = merge.chosen()
        assertEquals(MergeStage.Asking, asked.merge?.stage, "${asked.state}")
        assertEquals(null, asked.merge?.problem)
        merge.actions(asked).merge.answer(MergeAnswers(MergeTarget.Collection(1)))
        merge.actions(merge.frame.value).merge.answer(checkNotNull(merge.frame.value.merge).answers.copy(isSameLibrary = true))
        merge.actions(merge.frame.value).merge.answer(checkNotNull(merge.frame.value.merge).answers.copy(isSameDevice = true))
        merge.actions(merge.frame.value).merge.compare()
        val compared = merge.frame.first { frame -> frame.merge?.let { it.problem != null || (it.stage == MergeStage.Compared && it.preview?.revision == it.choices.revision) } == true }
        assertEquals(null, compared.merge?.problem)
        merge.actions(compared).merge.review()
        val confirm = merge.frame.first { frame -> frame.merge?.let { it.problem != null || it.step == MergeStep.Confirm } == true }
        assertEquals(null, confirm.merge?.problem)
        merge.actions(confirm).merge.confirm()
        val (finished, status) = combine(merge.frame, merge.status, ::Pair).first { (frame, status) -> frame.endsMerge(status, restored) }
        assertEquals(null, finished.merge?.problem)
        assertTrue(assertIs<RestoreStatus.Imported>(status).isMerge)
        merge.current().end()
        assertEquals(2, receipts())
        assertEquals(grants, context.contentResolver.persistedUriPermissions.map { it.uri })
    }

    @Test
    fun aBackupOneChapterPastTheCapIsRefusedWithNothingWritten() = app {
        pick(CapacitySpec(Shape.Uniform, chapters = ANDROID_CHAPTER_CAP, seed = 3, overBy = 1))
        val before = library.state.value
        val window = window()
        val refused = window.chosen()
        assertEquals(RestoreStep.Refused, refused.step)
        assertEquals(BackupState.Idle(PreviewProblem.TooLarge), refused.state)
        window.current().end()
        assertEquals(0, receipts())
        assertEquals(before.editions, library.state.value.editions)
        assertEquals(before.categories, library.state.value.categories)
        assertTrue(copies.listFiles().isNullOrEmpty())
    }

    @Test
    fun aSecondPreviewIsShownAfterARestart() {
        pick(CapacitySpec(Shape.Uniform, chapters = 100, seed = 4))
        app { assertIs<BackupState.Shown>(window().chosen().state) }
        // A copy left behind by a process that ended while it read a file.
        val left = File(copies.apply { mkdirs() }, "left.part").apply { writeBytes(ByteArray(16)) }
        app {
            restores.current().end()
            assertFalse(left.exists())
            assertIs<BackupState.Shown>(window().chosen().state)
        }
    }

    private object NoDocuments : LocalDocuments, ChapterPicker, GrantStore {
        override suspend fun children(folder: LocalDocument, limit: Int): FolderChildren = error("unused")
        override suspend fun index(document: LocalDocument, indexer: LocalChapterIndexer): ChapterIndex = error("unused")
        override suspend fun locate(reference: String, grant: String?, isFolder: Boolean): LocalDocument? = null
        override suspend fun pickArchive(): LocalDocument? = null
        override suspend fun pickFolder(): LocalDocument? = null
        override fun held(): Set<String> = emptySet()
        override fun release(grant: String) = Unit
    }
}
