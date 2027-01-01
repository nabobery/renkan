package app.renkan.backup

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.Bundle
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import androidx.test.platform.app.InstrumentationRegistry
import app.renkan.capacity.AndroidProbe
import app.renkan.library.access.TreeAccess
import app.renkan.library.access.TreeJournal
import app.renkan.library.index.BlockingCalls
import app.renkan.library.index.withBlockingCalls
import app.renkan.library.storage.SnapshotLimits
import app.renkan.reader.ResourceBudget
import java.io.DataInputStream
import java.io.FileInputStream
import java.nio.file.Files
import kotlin.test.Test
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject

private const val MIB = 1_048_576L
private const val STORAGE = "com.android.externalstorage.documents"

class ScheduledCopyCapacityDeviceTest {
    @Test
    fun measureWhenRequested() {
        val request = scheduledCopyRequest(InstrumentationRegistry.getArguments().getString("renkan.scheduledCopy")) ?: return
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        check(Build.VERSION.SDK_INT >= 30 && context.packageName == "app.renkan.shared.capacity")
        check(context.applicationInfo.flags and ApplicationInfo.FLAG_LARGE_HEAP == 0)
        val probe = AndroidProbe()
        val heap = Runtime.getRuntime().maxMemory()
        check(heap == checkNotNull(probe.memoryClasses.memoryClassMiB) * MIB && heap >= 128 * MIB)
        val capacity = CopyCapacity(CopyLimits(8 * MIB, 16_384, SnapshotLimits(15_000, 4 * MIB)), 64 * MIB, 32 * MIB, 3)
        val memory = ResourceBudget(capacity.heapBytes)
        val resolver = context.contentResolver
        val folder = "primary:Documents/${request.folder}"
        val tree = DocumentsContract.buildTreeDocumentUri(STORAGE, folder)
        val reference = tree.toString()
        val volume = checkNotNull(context.getSystemService(StorageManager::class.java).primaryStorageVolume.directory)
        check(volume.usableSpace >= 128 * MIB && context.noBackupFilesDir.usableSpace >= 128 * MIB)
        check(resolver.persistedUriPermissions.none { it.uri == tree })
        val grants = TestTreePermissions(resolver) { it == tree }
        val trialFolder = ScheduledCopyFolder()
        var cleanupDeclined = false
        fun documents(uri: String, calls: BlockingCalls): TreeDocuments {
            check(uri == reference)
            val provider = AndroidTreeDocuments(resolver, uri, calls) { volume.usableSpace }
            return object : TreeDocuments by provider {
                override fun children(limit: Int) = provider.children(limit).also {
                    trialFolder.checkContents(it.keys)
                }

                override fun create(name: String) = provider.create(name).also(trialFolder::created)
                override fun input(id: String) = provider.input(trialFolder.requireCreated(id))
                override fun output(id: String) = provider.output(trialFolder.requireCreated(id))

                // The trial keeps every copy it writes, so cleanup never claims one.
                override fun claimable(id: String): Boolean {
                    check(id == trialFolder.documents.first() && trialFolder.documents.size == 3)
                    cleanupDeclined = true
                    return false
                }

                override fun createFolder(name: String): String = error("The trial creates no claim folder")
                override fun move(id: String, folder: String): String = error("The trial moves no copy")
                override fun delete(id: String) = error("The trial deletes no document")
            }
        }

        fun report(record: JSONObject) {
            instrumentation.sendStatus(2, Bundle().apply { putString("scheduledCopy", record.toString()) })
        }

        val work = Files.createTempDirectory(context.noBackupFilesDir.toPath(), "scheduled-trial")
        withTrialCleanup(
            releaseWrite = { if (reference in grants.heldWrites()) grants.releaseWrite(reference) },
            releaseRead = { if (reference in grants.held()) grants.release(reference) },
            removeWork = { check(work.toFile().deleteRecursively()) },
        ) {
            val journals = Files.createDirectory(work.resolve("journals"))
            val key = if (request.encrypted) RecoverySecret.generate() else null
            var now = 0L
            fun schedule(name: String) = TreeSchedule(
                TreeAccess(grants, TreeJournal(journals.resolve(name)), Mutex()) { emptySet() },
                ::documents, memory, capacity, { work.toFile().usableSpace }, { now }, { key },
            )
            val writer = schedule("writer")
            val intent = Intent(context, CopyFolderActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val activity = instrumentation.startActivitySync(intent) as CopyFolderActivity
            runBlocking {
                val id = try {
                    instrumentation.runOnMainSync { activity.pick(folder) }
                    withTimeout(120_000) {
                        check(activity.picked.await() == tree)
                        withBlockingCalls { documents(reference, it).children(capacity.maxFiles) }
                        writer.confirm(reference, DailyOptions(2, request.encrypted), 0, acknowledged = true)
                    }
                } finally {
                    instrumentation.runOnMainSync { activity.finishPicking() }
                }
                report(JSONObject().put("api", Build.VERSION.SDK_INT).put("model", Build.MODEL).put("build", Build.DISPLAY)
                    .put("provider", STORAGE)
                    .put("heapBytes", heap).put("reservationBytes", memory.capacity).put("chapters", request.chapters)
                    .put("pagesPerChapter", 20).put("encrypted", request.encrypted))
                withTimeout(600_000) {
                    val trial = ScheduledCopyTrial(work, probe, capacity, memory, ::report)
                    trial.run(request.chapters, writer, schedule("fresh"), reference, id) { now = it }
                    check(cleanupDeclined)
                    withBlockingCalls { calls ->
                        val files = documents(reference, calls)
                        check(files.children(capacity.maxFiles).size == 3)
                        val sizes = trialFolder.documents.map { document ->
                            val file = files.input(document)
                            DataInputStream(file).use { input ->
                                calls.run(input::close) {
                                    val bytes = (file as FileInputStream).channel.size()
                                    checkEnvelope(input, bytes, capacity.limits.totalBytes, request.encrypted)
                                    bytes
                                }
                            }
                        }
                        report(JSONObject().put("copyBytesInRunOrder", JSONArray(sizes)).put("folderBytes", sizes.sum()))
                    }
                }
            }
        }
        check(memory.inUse == 0L && memory.peak == capacity.heapBytes)
        report(JSONObject().put("peakReservedBytes", memory.peak).put("verified", true))
    }

    private fun checkEnvelope(input: DataInputStream, bytes: Long, limit: Long, encrypted: Boolean) {
        if (encrypted) {
            check(input.readLong() == 0x524e4b454e430d0aL && input.readUnsignedByte() == 2)
            input.readFully(ByteArray(32))
            val plain = input.readLong()
            check(plain in 1..limit && bytes == encryptedFileBytes(plain))
        } else {
            check(input.readLong() == 0x52454e4b414e0d0aL && bytes in 1..limit)
        }
    }
}
