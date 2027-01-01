package app.renkan.backup

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.provider.DocumentsContract
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import app.renkan.catalog.PackageFormat
import app.renkan.library.access.TreeAccess
import app.renkan.library.access.TreeJournal
import app.renkan.library.index.BlockingCalls
import app.renkan.library.index.withBlockingCalls
import app.renkan.library.storage.LibraryDatabase
import app.renkan.library.storage.LocalChapterImport
import app.renkan.library.storage.LocalEditionImport
import app.renkan.library.storage.LocalPageImport
import app.renkan.library.storage.RecoveryResult
import app.renkan.library.storage.SnapshotLimits
import app.renkan.reader.ResourceBudget
import java.io.File
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout

private const val EXTERNAL_STORAGE = "com.android.externalstorage.documents"
private const val DAY = 86_400_000L
private const val STAGE_MILLIS = 600_000L

/** Opt-in two-process trial. See docs/capacity/android-scheduled-copies.md for the stop and resume stages. */
class ScheduledCopyInterruptionDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val resolver = context.contentResolver
    private val limits = CopyLimits(100_000, 10_000, SnapshotLimits(500, 50_000))

    // Test values. They set no production limit.
    private val capacity = CopyCapacity(limits, heapBytes = 8_388_608, recoveryBytes = 4_194_304, maxFiles = 5)
    private val memory = ResourceBudget(capacity.heapBytes)

    private fun report(message: String) {
        Log.i("ScheduledInterruption", message)
        instrumentation.sendStatus(2, Bundle().apply { putString("scheduledInterruption", message) })
    }

    @Test
    fun interruptsCopiesWhenRequested() = runBlocking<Unit> {
        val argument = InstrumentationRegistry.getArguments().getString("renkan.scheduledInterruption") ?: return@runBlocking
        val (stage, folder) = requireNotNull(Regex("(stop|resume):(RenkanInterrupt-[A-Za-z0-9]{1,32})").matchEntire(argument)).destructured
        check(Build.VERSION.SDK_INT >= 30)
        val trial = Trial(folder)
        withTimeout(STAGE_MILLIS) {
            when (stage) {
                "stop" -> stopped(trial)
                "resume" -> resumed(trial)
            }
        }
    }

    private inner class Trial(folder: String) {
        val tree = DocumentsContract.buildTreeDocumentUri(EXTERNAL_STORAGE, "primary:Documents/$folder")
        val reference = tree.toString()
        val grants = TestTreePermissions(resolver) { it == tree }
        private val parent = context.noBackupFilesDir.resolve("scheduled-interruption")
        val root = parent.resolve(folder)
        private val partialId = root.resolve("partial-id")
        val source = root.resolve("source.db")

        fun schedule(now: Long, journal: String = "schedule", pauseWrites: Boolean = false, noSpace: Boolean = false) = TreeSchedule(
            TreeAccess(grants, TreeJournal(root.resolve(journal).toPath()), Mutex()) { emptySet() },
            { uri, calls -> documents(uri, calls, pauseWrites, noSpace) },
            memory, capacity, { root.usableSpace }, { now },
        )

        fun documents(uri: String, calls: BlockingCalls, pauseWrites: Boolean, noSpace: Boolean): TreeDocuments {
            check(uri == reference)
            val provider = AndroidTreeDocuments(context, uri, calls)
            return object : TreeDocuments by provider {
                override fun available() = if (noSpace) 0L else provider.available()
                override fun output(id: String): OutputStream {
                    val output = provider.output(id)
                    if (!pauseWrites) return output
                    return object : OutputStream() {
                        override fun write(byte: Int) = write(byteArrayOf(byte.toByte()), 0, 1)

                        override fun write(bytes: ByteArray, offset: Int, length: Int) {
                            if (length == 0) return
                            output.write(bytes, offset, 1)
                            output.flush()
                            partialId.writeText(id)
                            report("Paused writing after one byte. Stop the app now.")
                            // Only `am force-stop` from outside ends this wait; nothing in this process can signal it.
                            val stoppedInTime = CountDownLatch(1).await(2, TimeUnit.MINUTES)
                            check(stoppedInTime) { "The test process was not stopped in time." }
                        }

                        override fun flush() = output.flush()
                        override fun close() = output.close()
                    }
                }
            }
        }

        suspend fun pick() {
            check(resolver.persistedUriPermissions.none { it.uri == tree })
            val intent = Intent(context, CopyFolderActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val activity = instrumentation.startActivitySync(intent) as CopyFolderActivity
            try {
                instrumentation.runOnMainSync { activity.pick(DocumentsContract.getTreeDocumentId(tree)) }
                withTimeout(120_000) { check(activity.picked.await() == tree) }
                withBlockingCalls { check(AndroidTreeDocuments(context, reference, it).children(capacity.maxFiles).isEmpty()) { "Use an empty test folder." } }
                schedule(0).confirm(reference, DailyOptions(2), 0, acknowledged = true)
            } finally {
                instrumentation.runOnMainSync { activity.finishPicking() }
            }
        }

        fun cleanUp() = withTrialCleanup(
            releaseWrite = { if (reference in grants.heldWrites()) grants.releaseWrite(reference) },
            releaseRead = { if (reference in grants.held()) grants.release(reference) },
            removeWork = {
                check(!root.exists() || root.deleteRecursively())
                if (parent.list()?.isEmpty() == true) check(parent.delete())
            },
        ) {}

        /** Checks that [newest] is the newest intact copy of the schedule and that it recovers every portable row. */
        suspend fun recoversNewest(db: LibraryDatabase, now: Long, newest: Long): String {
            val fresh = schedule(now, journal = "fresh")
            val scan = fresh.discover(reference)
            val copies = scan.scheduled.values.single()
            assertEquals(if (newest == 1L) listOf(1L) else listOf(3L, 1L), copies.map { it.header.run?.number })
            assertEquals(mapOf(partialId.readText() to CopyProblem.Damaged), scan.problems)
            val expected = db.backupSnapshot(limits.snapshot)
            database(root.resolve("target-$newest.db")) { target ->
                assertEquals(RecoveryResult.Applied, fresh.recover(target, copies.first(), "interruption"))
                assertEquals(expected, target.backupSnapshot(limits.snapshot))
            }
            return "intact runs ${copies.map { it.header.run?.number }}, unusable ${scan.problems.values.toList()}, recovered ${expected.size} rows"
        }
    }

    private suspend fun stopped(trial: Trial) {
        check(!trial.root.exists()) { "Use a new folder." }
        cleaningUp(trial::cleanUp, always = false) {
            check(trial.root.mkdirs())
            trial.pick()
            database(trial.source) { db ->
                populate(db)
                assertEquals(CopyResult.Saved, trial.schedule(0).onForeground(db))
                val first = trial.schedule(0).discover(trial.reference).scheduled.values.single().single()
                val full = trial.schedule(DAY, noSpace = true)
                assertEquals(CopyResult.Full, full.onForeground(db))
                val status = checkNotNull(full.status())
                assertEquals(CopyResult.Full, status.result)
                assertEquals(0L, status.lastSuccess)
                assertEquals(first, full.discover(trial.reference).scheduled.values.single().single())
                report("Simulated zero free bytes reported Full and kept run 1.")
                val late = trial.schedule(DAY, pauseWrites = true).onForeground(db)
                error("The app was not stopped during the write. The run returned $late.")
            }
        }
    }

    private suspend fun resumed(trial: Trial) {
        check(trial.source.isFile) { "Run the stop stage first." }
        cleaningUp(trial::cleanUp, always = true) {
            database(trial.source) { db ->
                val schedule = trial.schedule(2 * DAY)
                val first = schedule.onForeground(db)
                val interrupted = checkNotNull(schedule.status())
                assertEquals(CopyResult.Interrupted, first)
                assertEquals(CopyResult.Interrupted, interrupted.result)
                assertEquals(0L, interrupted.lastSuccess)
                report("After the stop: $first; ${trial.recoversNewest(db, 2 * DAY, 1)}.")
                // An interrupted copy waits before it is tried again, so the next run comes at the saved retry.
                val retry = interrupted.nextDue
                val later = trial.schedule(retry)
                val next = later.onForeground(db)
                assertEquals(CopyResult.Saved, next)
                assertEquals(retry, checkNotNull(later.status()).lastSuccess)
                report("Next copy: $next; ${trial.recoversNewest(db, retry, 3)}.")
            }
        }
    }

    private suspend fun <T> cleaningUp(cleanUp: () -> Unit, always: Boolean, block: suspend () -> T): T {
        val result = try {
            block()
        } catch (failure: Throwable) {
            try {
                cleanUp()
            } catch (cleanup: Throwable) {
                failure.addSuppressed(cleanup)
            }
            throw failure
        }
        if (always) cleanUp()
        return result
    }

    private suspend fun populate(db: LibraryDatabase) {
        val chapter = db.write { writer ->
            val entries = List(3) { index ->
                LocalChapterImport("chapter-$index.cbz", index.toString(), null, List(2) { LocalPageImport("$index/$it.png", it) })
            }
            writer.importEdition(LocalEditionImport("Synthetic series", null, null, entries)).chapters.first()
        }
        db.write { it.setBookmark(chapter.chapterId, true) }
        db.write { it.markRead(chapter.chapterId, chapter.manifestRevisionId, 0) }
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
