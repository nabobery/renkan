package app.renkan.backup

import android.app.ActivityManager
import android.content.Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
import android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION as READ
import android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION as WRITE
import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import app.renkan.capacity.CapacitySpec
import app.renkan.capacity.Shape
import app.renkan.capacity.TimingDriver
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
import app.renkan.library.storage.ImportCollectionId
import app.renkan.library.storage.LibraryDatabase
import app.renkan.reader.ReaderLimits
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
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

    /** Also runs first, so a run stopped before its own clean-up leaves the next one nothing. */
    @BeforeTest
    @AfterTest
    fun tearDown() {
        runCatching { context.contentResolver.releasePersistableUriPermission(uri, READ) }
        context.revokeUriPermission(uri, READ or WRITE)
        picked.delete()
        root.deleteRecursively()
    }

    private inner class App {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

        /** Counts the library's write transactions, the way the app's own driver opens the file. */
        val driver = TimingDriver()
        val library = LibraryController(
            database.path, PackageFormat.Apk, NoDocuments, NoDocuments, NoDocuments, scope, LocalChapterIndexer(), {},
            open = { LibraryDatabase.open(it, driver, PackageFormat.Apk) },
        )
        val restores = AndroidRestores(context, library, copies.toPath(), available, scope)

        /** Opens the library first, so a database that cannot open fails here rather than at the timeout. */
        suspend fun ready() {
            library.openDatabase()
            library.state.first { it.loaded && it.categoriesCurrent }
            window().status.first { it !is RestoreStatus.Loading }
        }

        fun window() = restores.openWindow { entry -> if (entry.claim()) PickedUri(context.contentResolver, uri) else null } as RestoreWindow

        suspend fun receipts(): Int = library.openDatabase().read { it.imports.receipts().size }

        /** The collections the library holds, and the ones its imports went into. */
        suspend fun collections(): Pair<Set<ImportCollectionId>, Set<ImportCollectionId>> = library.openDatabase().read { database ->
            database.imports.collections(2).map { it.id }.toSet() to database.imports.receipts().map { it.attempt.collection }.toSet()
        }

        suspend fun isFresh(): Boolean = library.openDatabase().read { it.imports.isFresh() }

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
        check(root.isDirectory || root.mkdirs()) { "Could not make $root" }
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

    /** The persisted grants this app holds, with the access each one gives. */
    private fun persisted() = context.contentResolver.persistedUriPermissions.map { Triple(it.uri, it.isReadPermission, it.isWritePermission) }.toSet()

    /** Lets this app keep read access to the picked document, as a provider offering lasting access would. */
    private fun offerLastingAccess() = context.grantUriPermission(context.packageName, uri, READ or FLAG_GRANT_PERSISTABLE_URI_PERMISSION)

    /** Whether nothing more will change about this import: a refusal, a receipt, or a write that ended without one. */
    private fun RestoreStatus.isFinal() = this !is RestoreStatus.Loading && this !is RestoreStatus.Empty && this !is RestoreStatus.Finishing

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
        offerLastingAccess()
        val grants = persisted()
        pick(CapacitySpec(Shape.Uniform, chapters = 100, seed = 1))
        val restore = window()
        assertIs<BackupState.Shown>(restore.chosen().state)
        val reviewable = restore.frame.first { it.canReview || it.step == RestoreStep.Refused }
        assertEquals(true, reviewable.canReview, "${reviewable.state}")
        restore.actions(reviewable).review()
        val reviewed = restore.frame.first { it.step == RestoreStep.Confirm || it.step == RestoreStep.Refused }
        assertEquals(RestoreStep.Confirm, reviewed.step, "${reviewed.state}")
        restore.actions(reviewed).confirm()
        val (written, ended) = combine(restore.frame, restore.status, ::Pair).first { (frame, status) -> frame.step == RestoreStep.Refused || status.isFinal() }
        assertEquals(null, (written.state as? BackupState.Idle)?.problem)
        val restored = assertIs<RestoreStatus.Imported>(ended)
        assertFalse(restored.isMerge)
        restore.current().end()
        assertEquals(1, receipts())
        assertEquals(grants, persisted(), "after the restore")

        pick(CapacitySpec(Shape.Uniform, chapters = 200, seed = 2))
        val merge = window()
        val asked = merge.chosen()
        assertEquals(MergeStage.Asking, asked.merge?.stage, "${asked.state}")
        assertEquals(null, asked.merge?.problem)
        merge.actions(asked).merge.answer(MergeAnswers(MergeTarget.Collection(1)))
        merge.actions(merge.frame.value).merge.answer(checkNotNull(merge.frame.value.merge).answers.copy(isSameLibrary = true))
        merge.actions(merge.frame.value).merge.answer(checkNotNull(merge.frame.value.merge).answers.copy(isSameDevice = true))
        merge.actions(merge.frame.value).merge.compare()
        val compared = merge.frame.first { frame ->
            frame.step == RestoreStep.Refused ||
                frame.merge?.let { it.problem != null || (it.stage == MergeStage.Compared && it.preview?.revision == it.choices.revision) } == true
        }
        assertEquals(MergeStage.Compared, compared.merge?.stage, "${compared.state}")
        assertEquals(null, compared.merge?.problem)
        merge.actions(compared).merge.review()
        val confirm = merge.frame.first { frame -> frame.step == RestoreStep.Refused || frame.merge?.let { it.problem != null || it.step == MergeStep.Confirm } == true }
        assertEquals(MergeStep.Confirm, confirm.merge?.step, "${confirm.state}")
        assertEquals(null, confirm.merge?.problem)
        merge.actions(confirm).merge.confirm()
        val (finished, status) = combine(merge.frame, merge.status, ::Pair).first { (frame, status) -> frame.endsMerge(status, restored) }
        assertEquals(null, finished.merge?.problem)
        assertTrue(assertIs<RestoreStatus.Imported>(status).isMerge)
        merge.current().end()
        assertEquals(2, receipts())
        val (held, importedInto) = collections()
        assertEquals(1, held.size, "the merge went into the restored collection, Collection(1), and made no other")
        assertEquals(held, importedInto)
        assertEquals(grants, persisted(), "after the merge")

        // The grant on offer could have been kept, so the comparisons above would have seen one that was.
        context.contentResolver.takePersistableUriPermission(uri, READ)
        assertTrue(Triple(uri, true, false) in persisted())
        context.contentResolver.releasePersistableUriPermission(uri, READ)
        assertEquals(grants, persisted(), "after releasing the check's own grant")
    }

    @Test
    fun aBackupOneChapterPastTheCapIsRefusedWithNothingWritten() {
        // Made first, so that listing it can only come back empty when it is.
        assertTrue(copies.isDirectory || copies.mkdirs())
        pick(CapacitySpec(Shape.Uniform, chapters = ANDROID_RESTORE_CHAPTER_CAP, seed = 3, overBy = 1))
        app {
            assertTrue(isFresh())
            // Opening the library may write its schema. Only what the file does from here on counts.
            driver.reset()
            val window = window()
            val refused = window.chosen()
            assertEquals(RestoreStep.Refused, refused.step)
            assertEquals(BackupState.Idle(PreviewProblem.TooLarge), refused.state)
            window.current().end()
            assertEquals(0, driver.writeCount)
            assertTrue(isFresh())
            assertEquals(0, receipts())
            assertEquals(emptyList<String>(), assertNotNull(copies.list(), "the copies can't be listed").toList())
        }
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
