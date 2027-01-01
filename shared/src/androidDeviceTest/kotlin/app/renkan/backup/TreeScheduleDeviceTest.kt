package app.renkan.backup

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import app.renkan.catalog.PackageFormat
import app.renkan.library.access.TreeAccess
import app.renkan.library.access.TreeJournal
import app.renkan.library.index.withBlockingCalls
import app.renkan.library.storage.LibraryDatabase
import app.renkan.library.storage.LocalChapterImport
import app.renkan.library.storage.LocalEditionImport
import app.renkan.library.storage.LocalPageImport
import app.renkan.library.storage.RecoveryResult
import app.renkan.library.storage.SnapshotLimits
import app.renkan.reader.ResourceBudget
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue

private const val STORAGE = "com.android.externalstorage.documents"
private const val PICK_TREE = 1

class CopyFolderActivity : Activity() {
    val picked = CompletableDeferred<Uri?>()

    fun pick(id: String) {
        val initial = DocumentsContract.buildDocumentUri(STORAGE, id)
        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).putExtra(DocumentsContract.EXTRA_INITIAL_URI, initial), PICK_TREE)
    }

    fun finishPicking() {
        if (!picked.isCompleted) finishActivity(PICK_TREE)
        if (!isFinishing) finish()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == PICK_TREE) picked.complete(if (resultCode == RESULT_OK) data?.data else null)
    }
}

class TreeScheduleDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val resolver = context.contentResolver
    private val limits = CopyLimits(100_000, 10_000, SnapshotLimits(500, 50_000))
    private val capacity = CopyCapacity(limits, heapBytes = 8_388_608, recoveryBytes = 4_194_304, maxFiles = 8)
    private val memory = ResourceBudget(capacity.heapBytes)
    private val day = 86_400_000L

    @Test
    fun encryptedRunsAndFreshRecovery() = runBlocking<Unit> {
        val folder = InstrumentationRegistry.getArguments().getString("renkan.copyFolder")
        assumeTrue(folder != null && Build.VERSION.SDK_INT >= 30)
        require(Regex("RenkanCopyTest-[a-zA-Z0-9]+").matches(requireNotNull(folder)))
        val folderId = "primary:Documents/$folder"
        val tree = DocumentsContract.buildTreeDocumentUri(STORAGE, folderId)
        check(resolver.persistedUriPermissions.none { it.uri == tree })
        val intent = Intent(context, CopyFolderActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val grants = TestTreePermissions(resolver) { it == tree }
        var work: File? = null
        val activity = instrumentation.startActivitySync(intent) as CopyFolderActivity
        try {
            work = Files.createTempDirectory(context.noBackupFilesDir.toPath(), "copy-test").toFile()
            instrumentation.runOnMainSync { activity.pick(folderId) }
            check(withTimeout(120_000) { activity.picked.await() } == tree)
            val volume = checkNotNull(context.getSystemService(StorageManager::class.java).primaryStorageVolume.directory)
            val reference = tree.toString()
            withBlockingCalls { calls ->
                val documents = AndroidTreeDocuments(resolver, reference, calls) { volume.usableSpace }
                check(documents.children(capacity.maxFiles).isEmpty()) { "Choose an empty test folder." }
            }
            val key = RecoverySecret.generate()
            var now = 0L
            fun open(journal: String, secret: RecoverySecret?) = TreeSchedule(
                TreeAccess(grants, TreeJournal(work.resolve(journal).toPath()), Mutex()) { emptySet() },
                { uri, calls -> AndroidTreeDocuments(resolver, uri, calls) { volume.usableSpace } },
                memory, capacity, { work.usableSpace }, { now }, { secret },
            )
            val id = open("schedule", key).confirm(reference, DailyOptions(2, encrypted = true), 0, acknowledged = true)
            instrumentation.runOnMainSync { activity.finishPicking() }
            val expected = database(work.resolve("source.db")) { source ->
                val chapter = source.write {
                    val pages = listOf(LocalPageImport("1.png", 0), LocalPageImport("2.png", 1))
                    val entry = LocalChapterImport("chapter.cbz", "1", null, pages)
                    it.importEdition(LocalEditionImport("Test series", null, null, listOf(entry))).chapters.single()
                }
                val schedule = open("schedule", key)
                assertEquals(CopyResult.Saved, schedule.onForeground(source))
                now += 5 * day
                source.write { it.setBookmark(chapter.chapterId, true) }
                assertEquals(CopyResult.Saved, schedule.onForeground(source))
                val second = schedule.discover(reference).scheduled.getValue(id).first()
                assertEquals(CopyResult.NotDue, schedule.onForeground(source))
                now += day
                source.write { it.markRead(chapter.chapterId, chapter.manifestRevisionId, 0) }
                // The provider moves run 1 into the claim folder, where it reads back as recorded and is deleted. The folder stays.
                assertEquals(CopyResult.Saved, schedule.onForeground(source))
                withBlockingCalls { calls ->
                    val documents = AndroidTreeDocuments(resolver, reference, calls) { volume.usableSpace }
                    val entries = documents.children(capacity.maxFiles)
                    assertEquals(3, entries.size)
                    val folder = entries.entries.single { it.value.endsWith("/") }
                    assertEquals("$CLAIM_FOLDER/", folder.value)
                    assertTrue(documents.children(folder.key, capacity.maxFiles).isEmpty())
                }
                val lastSuccess = now
                grants.releaseWrite(reference)
                now += day
                assertEquals(CopyResult.LostAccess, schedule.onForeground(source))
                assertEquals(lastSuccess, assertNotNull(schedule.status()).lastSuccess)
                assertEquals(second, schedule.discover(reference).scheduled.getValue(id).last())
                Log.i("TreeScheduleTest", "One catch-up, run 1 claimed and deleted, lost write access, run 2 intact")
                source.backupSnapshot(limits.snapshot)
            }

            val locked = open("fresh", null).discover(reference)
            assertTrue(locked.scheduled.isEmpty())
            assertEquals(List(2) { CopyProblem.Locked }, locked.problems.values.toList())
            val fresh = open("fresh", RecoverySecret.parse(key.export()))
            val copies = fresh.discover(reference).scheduled.getValue(id)
            assertEquals(listOf(3L, 2L), copies.map { it.header.run!!.number })
            database(work.resolve("target.db")) { target ->
                val latest = copies.first()
                assertEquals(RecoveryResult.Applied, fresh.recover(target, latest, "restore"))
                assertEquals(expected, target.backupSnapshot(limits.snapshot))
                grants.release(reference)
                assertEquals(RecoveryResult.Applied, open("fresh", null).recover(target, latest, "restore"))
            }
            assertEquals(0L, memory.inUse)
            Log.i("TreeScheduleTest", "Two encrypted copies kept, restored run 3, ${expected.size} matching rows, receipt retry passed")
        } finally {
            instrumentation.runOnMainSync { activity.finishPicking() }
            if (tree.toString() in grants.heldWrites()) grants.releaseWrite(tree.toString())
            if (tree.toString() in grants.held()) grants.release(tree.toString())
            work?.deleteRecursively()
        }
    }

    private suspend fun <T> database(file: File, block: suspend (LibraryDatabase) -> T): T {
        val db = LibraryDatabase.open(file.path, PackageFormat.Apk)
        try {
            return block(db)
        } finally {
            db.close()
        }
    }
}
