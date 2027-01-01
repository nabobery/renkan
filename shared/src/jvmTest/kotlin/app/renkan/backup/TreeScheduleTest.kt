package app.renkan.backup

import app.renkan.library.access.TreeAccess
import app.renkan.library.access.TreeJournal
import app.renkan.library.storage.BackupSelection
import app.renkan.library.storage.ImportFixture
import app.renkan.library.storage.RecoveryResult
import app.renkan.library.storage.SnapshotLimits
import app.renkan.library.storage.libraryTest
import app.renkan.library.storage.rawExecute
import app.renkan.library.storage.singleChapterEdition
import app.renkan.library.storage.withLibrary
import app.renkan.reader.ResourceBudget
import java.io.ByteArrayOutputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Properties
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout

class TreeScheduleTest {
    private val day = 86_400_000L
    private val limits = CopyLimits(100_000, 10_000, SnapshotLimits(500, 50_000))
    private val capacity = CopyCapacity(limits, heapBytes = 1024, recoveryBytes = 200_000, maxFiles = 12)
    private val memory = ResourceBudget(1024)
    private val grants = TestTrees()
    private val provider = Documents()
    private var now = 0L
    private var key: RecoverySecret? = null
    private var free: Long? = capacity.recoveryBytes

    private class Documents : TreeDocuments {
        val bytes = linkedMapOf<String, ByteArray>()
        val unrelated = mutableMapOf<String, String>()
        var space: Long? = Long.MAX_VALUE
        var existing: String? = null
        var onList: () -> Unit = {}
        var onClose: (String) -> Unit = {}
        var onRead: () -> Unit = {}
        var onDelete: () -> Unit = {}
        var onAvailable: () -> Unit = {}
        var conditionalDelete = true
        var count = 0
        var supported = true
        var gone = false
        override val supportsCopies get() = supported
        override fun available(): Long? {
            onAvailable()
            return space
        }
        override fun children(limit: Int): Map<String, String> {
            if (gone) throw FolderGone()
            onList()
            if (bytes.size + unrelated.size > limit) throw CopyRefused(CopyResult.TooLarge)
            return bytes.keys.associateWith { "copy-$it.rkn" } + unrelated
        }
        override fun create(name: String) = existing ?: (++count).toString().also { bytes[it] = byteArrayOf() }
        override fun output(id: String) = object : ByteArrayOutputStream() {
            override fun close() {
                bytes[id] = toByteArray()
                onClose(id)
            }
        }
        override fun input(id: String): InputStream {
            onRead()
            return bytes[id]?.inputStream() ?: throw FileNotFoundException()
        }
        override fun deleteIfUnchanged(id: String, digest: String): Boolean {
            onDelete()
            if (!conditionalDelete) return false
            val current = bytes[id] ?: return false
            if (MessageDigest.getInstance("SHA-256").digest(current).toHexString() != digest) return false
            return bytes.remove(id) != null
        }
    }

    private fun access(path: String) = TreeAccess(grants, TreeJournal(Path.of("$path-tree")), Mutex()) { emptySet() }

    private fun open(access: TreeAccess, capacity: CopyCapacity = this.capacity) = TreeSchedule(
        access, { tree, _ ->
            check(tree == "folder")
            provider
        }, memory, capacity, { free }, { now }, { key },
    )

    @Test
    fun competingWindowsMakeOneCatchUpAndAccessLossPreservesLastSuccess() = libraryTest { path ->
        val access = access(path)
        val schedule = open(access)
        assertFailsWith<IllegalArgumentException> { schedule.confirm("folder", DailyOptions(2), 0, false) }
        assertNull(schedule.status())
        assertTrue(grants.reads.isEmpty())
        val id = schedule.confirm("folder", DailyOptions(2), 0, true)
        now = 10 * day
        withLibrary(path) { db ->
            coroutineScope {
                val other = async { open(access).onForeground(db) }
                assertEquals(setOf(CopyResult.Saved, CopyResult.NotDue), setOf(schedule.onForeground(db), other.await()))
            }
            assertEquals(11 * day, schedule.status()!!.nextDue)
            assertEquals(1, provider.count)
            grants.writes.clear()
            now += day
            assertEquals(CopyResult.LostAccess, schedule.onForeground(db))
            val restart = open(access(path))
            assertEquals(CopyResult.LostAccess, restart.status()!!.result)
            assertEquals(10 * day, restart.status()!!.lastSuccess)
            val unavailable = restart.retention()!!
            assertEquals(TreeRoom.Unknown, unavailable.room)
            assertEquals(TreeCleanup.Unknown, unavailable.cleanup)
            assertEquals(id, restart.confirm("folder", DailyOptions(2), now, true))
            assertEquals(CopyResult.Saved, restart.onForeground(db))
            assertEquals(2, provider.count)
        }
    }

    @Test
    fun interruptedVerificationReportsRevocationAndCanResumeAfterRenewal() = libraryTest { path ->
        val schedule = open(access(path))
        val id = schedule.confirm("folder", DailyOptions(2), 0, true)
        withLibrary(path) { db ->
            assertEquals(CopyResult.Saved, schedule.onForeground(db))
            val first = provider.bytes.getValue("1").copyOf()
            now = day
            provider.onRead = { throw CancellationException() }
            assertFailsWith<CancellationException> { schedule.onForeground(db) }
            assertEquals(0, memory.inUse)
            provider.onRead = {}
            grants.reads.clear()
            val reopened = open(access(path))
            assertEquals(CopyResult.LostAccess, reopened.onForeground(db))
            assertTrue(reopened.status()!!.unfinished)
            assertEquals(0L, reopened.status()!!.lastSuccess)
            assertEquals(id, reopened.confirm("folder", DailyOptions(2), now, true))
            assertEquals(CopyResult.Interrupted, reopened.onForeground(db))
            assertEquals(day, reopened.status()!!.lastSuccess)
            assertEquals(CopyResult.NotDue, reopened.onForeground(db))
            assertContentEquals(first, provider.bytes["1"])
        }
    }

    @Test
    fun incompleteAndReusedDocumentsNeverOverwriteTheLastCopy() = libraryTest { path ->
        val schedule = open(access(path))
        schedule.confirm("folder", DailyOptions(2), 0, true)
        withLibrary(path) { db ->
            assertEquals(CopyResult.Saved, schedule.onForeground(db))
            val first = provider.bytes.getValue("1").copyOf()
            now += day
            provider.existing = "1"
            assertEquals(CopyResult.Invalid, schedule.onForeground(db))
            provider.existing = null
            now += day
            provider.onClose = { provider.bytes[it] = byteArrayOf(1) }
            assertEquals(CopyResult.Invalid, schedule.onForeground(db))
            now += day
            provider.onClose = { throw CopyRefused(CopyResult.Full) }
            assertEquals(CopyResult.Full, schedule.onForeground(db))
            now += day
            provider.onClose = { throw SecurityException() }
            assertEquals(CopyResult.LostAccess, schedule.onForeground(db))
            assertEquals(0L, schedule.status()!!.lastSuccess)
            assertContentEquals(first, provider.bytes["1"])
        }
    }

    @Test
    fun encryptedCopiesRecoverOnAFreshInstallAfterOverflowAndDamage() = libraryTest { path ->
        key = RecoverySecret.generate()
        val original = key
        val options = DailyOptions(2, encrypted = true, selection = BackupSelection(notes = false, searches = true))
        val schedule = open(access(path))
        val id = schedule.confirm("folder", options, 0, true)
        val snapshots = withLibrary(path) { db ->
            db.write { it.imports.restoreFresh(ImportFixture.attempt(), ImportFixture.restore(), ImportFixture.at) }
            rawExecute(
                path,
                "INSERT INTO imported_source (collection_id, source_key, label) VALUES ('library-1','42','Search only label')",
                "INSERT INTO imported_saved_search VALUES ('search','library-1','42',1,'Secret search','Query','Filters')",
            )
            key = RecoverySecret.generate()
            assertEquals(CopyResult.KeyUnavailable, schedule.onForeground(db))
            assertEquals(0, provider.count)
            key = original
            (1..4).map { n ->
                db.write { it.importEdition(singleChapterEdition("Title $n", "private-$n")) }
                now += day
                assertEquals(CopyResult.Saved, schedule.onForeground(db))
                db.backupSnapshot(limits.snapshot, options.selection)
            }
        }
        assertEquals(setOf("3", "4"), provider.bytes.keys)
        val fresh = open(access("$path-new"))
        grants.reads.clear()
        grants.writes.clear()
        key = null
        assertEquals(listOf(CopyProblem.Locked, CopyProblem.Locked), fresh.discover("folder").problems.values.toList())
        key = RecoverySecret.parse(original!!.export())
        val copies = fresh.discover("folder").scheduled.getValue(id)
        assertEquals(listOf(4L, 3L), copies.map { it.header.run!!.number })
        val newest = provider.bytes.getValue("4")
        provider.bytes["4"] = byteArrayOf(1)
        val scan = fresh.discover("folder")
        assertEquals(CopyProblem.Damaged, scan.problems["4"])
        val choice = scan.scheduled.getValue(id).single()
        assertEquals("3", choice.id)
        withLibrary("$path-new") { db ->
            val fallback = provider.bytes.getValue("3")
            provider.bytes["3"] = newest
            assertFailsWith<InvalidCopy> { fresh.recover(db, choice, "try") }
            assertTrue(db.read { it.imports.isFresh() })
            provider.bytes["3"] = fallback
            free = null
            assertEquals(CopyResult.CapacityUnavailable, assertFailsWith<CopyRefused> { fresh.recover(db, choice, "try") }.reason)
            free = capacity.recoveryBytes
            assertEquals(RecoveryResult.Applied, fresh.recover(db, choice, "try"))
            provider.bytes.clear()
            key = null
            assertEquals(RecoveryResult.Applied, fresh.recover(db, choice, "try"))
            assertEquals(snapshots[2], db.backupSnapshot(limits.snapshot, BackupSelection(true, true)))
        }
        assertTrue(grants.reads.isEmpty())
    }

    @Test
    fun refusesUnknownSpaceOrBusyHeapBeforeCreatingAnything() = libraryTest { path ->
        val schedule = open(access(path))
        schedule.confirm("folder", DailyOptions(2), 0, true)
        withLibrary(path) { db ->
            provider.space = null
            assertEquals(CopyResult.CapacityUnavailable, schedule.onForeground(db))
            assertEquals(now + FIRST_RETRY_MILLIS, schedule.status()!!.nextDue)
            now += FIRST_RETRY_MILLIS
            provider.space = 0
            assertEquals(CopyResult.Full, schedule.onForeground(db))
            assertEquals(0L, schedule.status()!!.nextDue)
            provider.space = capacity.writeBytes
            val busy = memory.reserve(1)
            try {
                assertEquals(CopyResult.CapacityUnavailable, schedule.onForeground(db))
            } finally {
                busy.release()
            }
            assertEquals(0, provider.count)
            assertEquals(CopyResult.Saved, schedule.onForeground(db))
        }
    }

    @Test
    fun disablingWaitsForReadBackBeforeReleasingEitherMode() = libraryTest { path ->
        val schedule = open(access(path))
        schedule.confirm("folder", DailyOptions(2), 0, true)
        val verifying = CompletableDeferred<Unit>()
        val resume = CountDownLatch(1)
        provider.onRead = {
            verifying.complete(Unit)
            check(resume.await(10, TimeUnit.SECONDS))
        }
        withLibrary(path) { db ->
            coroutineScope {
                val run = async { schedule.onForeground(db) }
                withTimeout(10_000) { verifying.await() }
                val disable = async(start = CoroutineStart.UNDISPATCHED) { schedule.disable() }
                try {
                    assertFalse(disable.isCompleted)
                    assertEquals(setOf("folder"), grants.reads)
                    assertEquals(setOf("folder"), grants.writes)
                } finally {
                    resume.countDown()
                }
                assertEquals(CopyResult.Saved, run.await())
                disable.await()
                assertTrue(grants.reads.isEmpty())
                assertTrue(grants.writes.isEmpty())
                assertNull(schedule.status())
                assertEquals(1, provider.bytes.size)
            }
        }
    }

    @Test
    fun cleanupRechecksNewerCopiesAndNeverDeletesAReplacement() = libraryTest { path ->
        val schedule = open(access(path))
        schedule.confirm("folder", DailyOptions(2), 0, true)
        withLibrary(path) { db ->
            repeat(2) {
                assertEquals(CopyResult.Saved, schedule.onForeground(db))
                now += day
            }
            provider.onDelete = { throw CancellationException() }
            assertFailsWith<CancellationException> { schedule.onForeground(db) }
            val third = provider.bytes.getValue("3")
            provider.bytes["3"] = byteArrayOf(1)
            provider.onDelete = { error("Insufficient intact copies") }
            val reopened = open(access(path))
            assertEquals(CopyResult.CleanupIncomplete, reopened.onForeground(db))
            assertEquals(setOf("1", "2", "3"), provider.bytes.keys)
            provider.bytes["3"] = third
            provider.bytes["1"] = third
            now += day
            provider.onDelete = {}
            assertEquals(CopyResult.CleanupIncomplete, reopened.onForeground(db))
            assertEquals(setOf("1", "3", "4"), provider.bytes.keys)
            assertContentEquals(third, provider.bytes["1"])
        }
    }

    @Test
    fun timerCanStopAfterCatchUpAndUnsafeDeletionLeavesExtrasVisible() = libraryTest { path ->
        val schedule = open(access(path))
        val id = schedule.confirm("folder", DailyOptions(2), 0, true)
        now = 9 * day
        withLibrary(path) { db ->
            withTimeout(10_000) {
                val report = CompletableDeferred<CopyResult>()
                val timer = launch { schedule.runWhileOpen(db) { report.complete(it) } }
                assertEquals(CopyResult.Saved, report.await())
                timer.cancelAndJoin()
            }
            assertEquals(10 * day, schedule.status()!!.nextDue)
            now += day
            assertEquals(CopyResult.Saved, schedule.onForeground(db))
            now += day
            provider.conditionalDelete = false
            assertEquals(CopyResult.CleanupIncomplete, schedule.onForeground(db))
            assertEquals(now, schedule.status()!!.lastSuccess)
            assertEquals(CopyResult.CleanupIncomplete, schedule.status()!!.result)
            assertEquals(listOf(3L, 2L, 1L), schedule.discover("folder").scheduled.getValue(id).map { it.header.run!!.number })
        }
    }

    @Test
    fun invalidRetentionSkipsDeletionAndProtectedCopiesSurviveCorrection() = libraryTest { path ->
        val access = access(path)
        val schedule = open(access)
        schedule.confirm("folder", DailyOptions(2), 0, true)
        withLibrary(path) { db ->
            repeat(2) {
                assertEquals(CopyResult.Saved, schedule.onForeground(db))
                now += day
            }
            access.journal.save(access.journal.read()!!.apply { setProperty("keep", "1") })
            assertEquals(CopyResult.CleanupIncomplete, schedule.onForeground(db))
            assertEquals(setOf("1", "2", "3"), provider.bytes.keys)
            schedule.protect(1)
            schedule.confirm("folder", DailyOptions(2), 0, true)
            now += day
            assertEquals(CopyResult.Saved, schedule.onForeground(db))
            assertEquals(setOf("1", "3", "4"), provider.bytes.keys)
        }
    }

    @Test
    fun anUnacknowledgedDeletionDoesNotLeaveAnUnboundedOwnershipRecord() = libraryTest { path ->
        val access = access(path)
        val schedule = open(access)
        schedule.confirm("folder", DailyOptions(2), 0, true)
        withLibrary(path) { db ->
            repeat(2) {
                assertEquals(CopyResult.Saved, schedule.onForeground(db))
                now += day
            }
            provider.onDelete = {
                provider.bytes.remove("1")
                throw CancellationException()
            }
            assertFailsWith<CancellationException> { schedule.onForeground(db) }
            val reopened = open(access(path))
            assertEquals(CopyResult.CleanupIncomplete, reopened.onForeground(db))
            assertFalse(access.journal.read()!!.containsKey("owned.1"))
            assertEquals(setOf("2", "3"), provider.bytes.keys)
        }
    }

    @Test
    fun conditionalDeletionRejectsAReplacementAfterVerificationAndLeavesUnknownFilesAlone() = libraryTest { path ->
        val schedule = open(access(path))
        val id = schedule.confirm("folder", DailyOptions(2), 0, true)
        val manualCopy = ByteArrayOutputStream().also {
            RenkanFiles(limits).write(RenkanCopy(manual, emptyList()), CopyProtection.Plain, it)
        }.toByteArray()
        provider.bytes["manual"] = manualCopy
        provider.bytes["unknown"] = byteArrayOf(1)
        withLibrary(path) { db ->
            repeat(2) {
                assertEquals(CopyResult.Saved, schedule.onForeground(db))
                now += day
            }
            provider.onDelete = { provider.bytes["1"] = manualCopy }
            assertEquals(CopyResult.CleanupIncomplete, schedule.onForeground(db))
            val scan = schedule.discover("folder")
            assertEquals(setOf("manual", "1"), scan.manual.map { it.id }.toSet())
            assertEquals(CopyProblem.Damaged, scan.problems["unknown"])
            assertEquals(listOf(3L, 2L), scan.scheduled.getValue(id).map { it.header.run!!.number })
            assertEquals(now, schedule.retention()!!.schedule.lastSuccess)
        }
    }

    @Test
    fun oneRemainingEntryWarnsAndConditionalCleanupRestoresRoom() = libraryTest { path ->
        val schedule = open(access(path))
        repeat(capacity.maxFiles - 3) { provider.unrelated["other-$it"] = "notes.txt" }
        assertNull(schedule.retention())
        assertEquals(TreeRoom.Available, schedule.folderRoom("folder"))
        schedule.confirm("folder", DailyOptions(2), 0, true)
        withLibrary(path) { db ->
            repeat(2) {
                assertEquals(CopyResult.Saved, schedule.onForeground(db))
                now += day
            }
            assertEquals(TreeRoom.OneLeft, schedule.retention()!!.room)
            assertEquals(CopyResult.Saved, schedule.onForeground(db))
            assertEquals(setOf("2", "3"), provider.bytes.keys)
            assertEquals(TreeRoom.OneLeft, schedule.retention()!!.room)
            assertEquals(TreeCleanup.Clear, schedule.retention()!!.cleanup)
            provider.unrelated.clear()
            assertEquals(TreeRoom.Available, schedule.retention()!!.room)
        }
    }

    @Test
    fun incompleteListingsCannotEstablishRoomOrAuthorizeCleanup() = libraryTest { path ->
        val access = access(path)
        val schedule = open(access)
        schedule.confirm("folder", DailyOptions(2), 0, true)
        withLibrary(path) { db ->
            repeat(2) {
                assertEquals(CopyResult.Saved, schedule.onForeground(db))
                now += day
            }
            provider.onRead = { provider.onList = { throw IOException() } }
            assertEquals(CopyResult.CleanupIncomplete, schedule.onForeground(db))
            val status = schedule.retention()!!
            assertEquals(now, status.schedule.lastSuccess)
            assertEquals(TreeRoom.Unknown, status.room)
            assertEquals(TreeCleanup.Unknown, status.cleanup)
            assertEquals(TreeRoom.Unknown, schedule.folderRoom("folder"))
            now += day
            assertEquals(CopyResult.Failed, schedule.onForeground(db))
            assertEquals(now + FIRST_RETRY_MILLIS, schedule.status()!!.nextDue)
            assertEquals(setOf("1", "2", "3"), provider.bytes.keys)
            assertTrue(access.journal.read()!!.containsKey("owned.1"))
            provider.onList = {}
            assertEquals(TreeCleanup.Pending, schedule.retention()!!.cleanup)
            provider.onList = { throw CancellationException() }
            assertFailsWith<CancellationException> { schedule.retention() }
            assertEquals(0L, memory.inUse)
        }
    }

    @Test
    fun folderOverflowAndOversizedSnapshotsRemainDistinctAfterTheFolderChanges() = libraryTest { path ->
        val access = access(path)
        val small = CopyCapacity(limits.copy(snapshot = SnapshotLimits(0, 0)), 1024, 200_000, capacity.maxFiles)
        val schedule = open(access, small)
        repeat(capacity.maxFiles + 1) { provider.unrelated["other-$it"] = "" }
        assertEquals(TreeRoom.Blocked, schedule.folderRoom("folder"))
        schedule.confirm("folder", DailyOptions(2), 0, true)
        withLibrary(path) { db ->
            db.write { it.importEdition(singleChapterEdition("Title", "file")) }
            assertEquals(CopyResult.TooLarge, schedule.onForeground(db))
            assertEquals(TreeCleanup.Unknown, schedule.retention()!!.cleanup)
            provider.unrelated.clear()
            assertEquals(TreeSizeLimit.Folder, open(access(path)).retention()!!.sizeLimit)
            assertEquals(CopyResult.TooLarge, schedule.onForeground(db))
            assertEquals(TreeSizeLimit.Copy, schedule.retention()!!.sizeLimit)
            now += FIRST_RETRY_MILLIS
            provider.space = 0
            assertEquals(CopyResult.Full, schedule.onForeground(db))
            assertNull(schedule.retention()!!.sizeLimit)
            assertEquals(0, provider.count)
        }
    }

    @Test
    fun oversizedEncodingUsesTheAttemptButKeepsTheLastVerifiedCopy() = libraryTest { path ->
        val access = access(path)
        val schedule = open(access)
        schedule.confirm("folder", DailyOptions(2), 0, true)
        withLibrary(path) { db ->
            assertEquals(CopyResult.Saved, schedule.onForeground(db))
            now += day
            val small = CopyCapacity(limits.copy(totalBytes = 1), 1024, 200_000, capacity.maxFiles)
            assertEquals(CopyResult.TooLarge, open(access, small).onForeground(db))
            assertEquals(2, provider.count)
            val status = schedule.retention()!!
            assertEquals(TreeSizeLimit.Copy, status.sizeLimit)
            assertEquals(0L, status.schedule.lastSuccess)
            assertEquals(now + FIRST_RETRY_MILLIS, status.schedule.nextDue)
            assertFalse(status.schedule.unfinished)
        }
    }

    @Test
    fun folderOverflowBeforeReadBackLeavesTheNewFileUnverified() = libraryTest { path ->
        val access = access(path)
        val schedule = open(access)
        schedule.confirm("folder", DailyOptions(2), 0, true)
        withLibrary(path) { db ->
            assertEquals(CopyResult.Saved, schedule.onForeground(db))
            now += day
            repeat(capacity.maxFiles - 2) { provider.unrelated["other-$it"] = "" }
            provider.onClose = { provider.unrelated["late"] = "other.txt" }
            assertEquals(CopyResult.TooLarge, schedule.onForeground(db))
            val status = schedule.retention()!!
            assertEquals(TreeSizeLimit.Folder, status.sizeLimit)
            assertEquals(TreeRoom.Blocked, status.room)
            assertEquals(0L, status.schedule.lastSuccess)
            // Run 2's document stays in the folder, so this waits as any failure that leaves a file does.
            assertEquals(now + retryWait(1), status.schedule.nextDue)
            assertEquals(setOf("1", "2"), provider.bytes.keys)
            assertFalse(access.journal.read()!!.containsKey("owned.2"))
        }
    }

    @Test
    fun aCopyThatFailsStaysDueAndWaitsLongerAfterEachFailureInARow() = libraryTest { path ->
        val schedule = open(access(path))
        schedule.confirm("folder", DailyOptions(2), 0, true)
        withLibrary(path) { db ->
            assertEquals(CopyResult.Saved, schedule.onForeground(db))
            now = day
            provider.onClose = { throw IOException() }
            val hour = FIRST_RETRY_MILLIS
            for (wait in listOf(hour, 2 * hour, 4 * hour, 8 * hour, 16 * hour, day, day)) {
                assertEquals(CopyResult.Failed, schedule.onForeground(db))
                assertEquals(now + wait, schedule.status()!!.nextDue)
                assertEquals(0L, schedule.status()!!.lastSuccess)
                now += wait - 1
                assertEquals(CopyResult.NotDue, open(access(path)).onForeground(db))
                now += 1
            }
            provider.onClose = {}
            assertEquals(CopyResult.Saved, schedule.onForeground(db))
            assertEquals(now, schedule.status()!!.lastSuccess)
            assertEquals(now + day, schedule.status()!!.nextDue)
            now = schedule.status()!!.nextDue
            provider.onClose = { throw IOException() }
            assertEquals(CopyResult.Failed, schedule.onForeground(db))
            assertEquals(now + hour, schedule.status()!!.nextDue)
        }
    }

    @Test
    fun anInterruptedCopyIsTriedAgainAfterTheFirstWaitNotTheNextDay() = libraryTest { path ->
        val schedule = open(access(path))
        schedule.confirm("folder", DailyOptions(2), 0, true)
        withLibrary(path) { db ->
            assertEquals(CopyResult.Saved, schedule.onForeground(db))
            now = day
            // The app stops while the copy is written, so its document holds only part of it.
            provider.onClose = {
                provider.bytes[it] = byteArrayOf(1)
                throw CancellationException()
            }
            assertFailsWith<CancellationException> { schedule.onForeground(db) }
            provider.onClose = {}
            val reopened = open(access(path))
            assertTrue(reopened.status()!!.unfinished)
            assertEquals(CopyResult.Interrupted, reopened.onForeground(db))
            val status = reopened.status()!!
            assertFalse(status.unfinished)
            assertEquals(0L, status.lastSuccess)
            assertEquals(now + FIRST_RETRY_MILLIS, status.nextDue)
            now += FIRST_RETRY_MILLIS
            assertEquals(CopyResult.Saved, reopened.onForeground(db))
            assertEquals(now, reopened.status()!!.lastSuccess)
            assertEquals(now + day, reopened.status()!!.nextDue)
        }
    }

    @Test
    fun theNextCopyIsDueADayAfterTheLastVerifiedOneHoweverLateThatWas() = libraryTest { path ->
        val schedule = open(access(path))
        schedule.confirm("folder", DailyOptions(2), 0, true)
        withLibrary(path) { db ->
            now = day - 60_000
            assertEquals(CopyResult.Saved, schedule.onForeground(db))
            val saved = schedule.status()!!
            assertEquals(now, saved.lastSuccess)
            assertEquals(day, saved.nextDue - now)
            now += day - 1
            assertEquals(CopyResult.NotDue, schedule.onForeground(db))
            now += 1
            assertEquals(CopyResult.Saved, schedule.onForeground(db))
            assertEquals(day, schedule.status()!!.nextDue - now)
        }
    }

    @Test
    fun aFullFolderFoundAfterTheAttemptIsRecordedIsTriedAgainSoonOnlyWhenNothingWasWritten() = libraryTest { path ->
        val access = access(path)
        val schedule = open(access)
        schedule.confirm("folder", DailyOptions(2), 0, true)
        withLibrary(path) { db ->
            assertEquals(CopyResult.Saved, schedule.onForeground(db))
            now = day
            var checks = 0
            // The second space check is the one after the attempt is recorded, before any document is created.
            provider.onAvailable = { if (++checks == 2) provider.space = 0 }
            assertEquals(CopyResult.Full, schedule.onForeground(db))
            assertEquals("2", access.journal.read()!!.getProperty("number"))
            assertEquals(1, provider.count)
            assertEquals(day, schedule.status()!!.nextDue)
            assertFalse(schedule.status()!!.unfinished)
            provider.onAvailable = {}
            provider.space = Long.MAX_VALUE
            provider.onClose = { throw CopyRefused(CopyResult.Full) }
            assertEquals(CopyResult.Full, schedule.onForeground(db))
            assertEquals(2, provider.count)
            assertEquals(now + FIRST_RETRY_MILLIS, schedule.status()!!.nextDue)
            now += FIRST_RETRY_MILLIS
            assertEquals(CopyResult.Full, schedule.onForeground(db))
            assertEquals(3, provider.count)
            assertEquals(now + 2 * FIRST_RETRY_MILLIS, schedule.status()!!.nextDue)
        }
    }

    @Test
    fun aFolderThatCantTakeCopiesReadsAsUnsupportedWhileOtherWorkHoldsTheHeap() = libraryTest { path ->
        val schedule = open(access(path))
        provider.supported = false
        val busy = memory.reserve(1)
        try {
            assertEquals(TreeRoom.Unsupported, schedule.folderRoom("folder"))
            provider.supported = true
            assertEquals(TreeRoom.Unknown, schedule.folderRoom("folder"))
        } finally {
            busy.release()
        }
        assertEquals(TreeRoom.Available, schedule.folderRoom("folder"))
    }

    @Test
    fun renewingAccessTriesAgainAtOnce() = libraryTest { path ->
        val schedule = open(access(path))
        schedule.confirm("folder", DailyOptions(2), 0, true)
        withLibrary(path) { db ->
            grants.writes.clear()
            assertEquals(CopyResult.LostAccess, schedule.onForeground(db))
            assertEquals(now + FIRST_RETRY_MILLIS, schedule.status()!!.nextDue)
            schedule.confirm("folder", DailyOptions(2), now, true)
            assertEquals(CopyResult.Saved, schedule.onForeground(db))
        }
    }

    @Test
    fun aProviderThatCantReportSpaceIsRefusedWithItsOwnResult() = libraryTest { path ->
        val schedule = open(access(path))
        provider.supported = false
        assertEquals(TreeRoom.Unsupported, schedule.folderRoom("folder"))
        provider.supported = true
        val id = schedule.confirm("folder", DailyOptions(2), 0, true)
        withLibrary(path) { db ->
            assertEquals(CopyResult.Saved, schedule.onForeground(db))
            now = day
            provider.supported = false
            assertEquals(CopyResult.FolderUnsupported, schedule.onForeground(db))
            val status = schedule.retention()!!
            assertEquals(TreeRoom.Unsupported, status.room)
            assertEquals(CopyResult.FolderUnsupported, status.schedule.result)
            assertEquals(0L, status.schedule.lastSuccess)
            assertFalse(status.schedule.unfinished)
            assertEquals(1, provider.count)
            assertEquals(1L, schedule.discover("folder").scheduled.getValue(id).single().header.run!!.number)
        }
    }

    @Test
    fun aFolderThatIsGoneForGoodKeepsTheLastSuccessAndStaysDistinctFromLostAccess() = libraryTest { path ->
        val schedule = open(access(path))
        schedule.confirm("folder", DailyOptions(2), 0, true)
        withLibrary(path) { db ->
            assertEquals(CopyResult.Saved, schedule.onForeground(db))
            now = day
            provider.gone = true
            assertEquals(CopyResult.FolderGone, schedule.onForeground(db))
            assertEquals(0L, schedule.status()!!.lastSuccess)
            assertEquals(1, provider.count)
            now = schedule.status()!!.nextDue
            provider.gone = false
            provider.onRead = { throw CancellationException() }
            assertFailsWith<CancellationException> { schedule.onForeground(db) }
            provider.onRead = {}
            provider.gone = true
            val unfinished = open(access(path))
            assertTrue(unfinished.status()!!.unfinished)
            assertEquals(CopyResult.FolderGone, unfinished.onForeground(db))
            assertEquals(CopyResult.FolderGone, unfinished.status()!!.result)
            assertEquals(0L, unfinished.status()!!.lastSuccess)
            grants.writes.clear()
            assertEquals(CopyResult.LostAccess, unfinished.onForeground(db))
        }
    }

    @Test
    fun aKeyThatIsGoneForGoodIsToldApartFromOneThatCantBeReadYet() = libraryTest { path ->
        var lost = false
        key = RecoverySecret.generate()
        val stored = key
        val schedule = TreeSchedule(access(path), { _, _ -> provider }, memory, capacity, { free }, { now }) {
            if (lost) throw SecretLost()
            key
        }
        schedule.confirm("folder", DailyOptions(2, encrypted = true), 0, true)
        withLibrary(path) { db ->
            assertEquals(CopyResult.Saved, schedule.onForeground(db))
            now = day
            key = null
            assertEquals(CopyResult.KeyUnavailable, schedule.onForeground(db))
            now = schedule.status()!!.nextDue
            lost = true
            assertEquals(CopyResult.KeyLost, schedule.onForeground(db))
            assertEquals(0L, schedule.status()!!.lastSuccess)
            assertEquals(1, provider.count)
            lost = false
            key = stored
            now = schedule.status()!!.nextDue
            assertEquals(CopyResult.Saved, schedule.onForeground(db))
        }
    }

    @Test
    fun failingToRecordAnAttemptLeavesTheRunDue() = libraryTest { path ->
        val journal = object : TreeJournal(Path.of("$path-tree")) {
            override fun save(settings: Properties) {
                if (settings.containsKey("attempt")) throw IOException()
                super.save(settings)
            }
        }
        val schedule = open(TreeAccess(grants, journal, Mutex()) { emptySet() })
        val id = schedule.confirm("folder", DailyOptions(2), 0, true)
        withLibrary(path) { db ->
            assertEquals(CopyResult.Failed, schedule.onForeground(db))
            assertEquals(0, provider.count)
            assertEquals(now + FIRST_RETRY_MILLIS, schedule.status()!!.nextDue)
            now += FIRST_RETRY_MILLIS
            val reopened = open(access(path))
            assertEquals(CopyResult.Saved, reopened.onForeground(db))
            assertEquals(1L, reopened.discover("folder").scheduled.getValue(id).single().header.run!!.number)
        }
    }

    @Test
    fun anotherWriterFillingTheLastSlotBeforeCreationDoesNotConsumeTheRun() = libraryTest { path ->
        val schedule = open(access(path))
        val id = schedule.confirm("folder", DailyOptions(2), 0, true)
        repeat(capacity.maxFiles - 1) { provider.unrelated["other-$it"] = "" }
        provider.onList = {
            provider.onList = {
                provider.unrelated["late"] = "other.txt"
                provider.onList = {}
            }
        }
        withLibrary(path) { db ->
            assertEquals(CopyResult.TooLarge, schedule.onForeground(db))
            assertEquals(0, provider.count)
            assertEquals(TreeSizeLimit.Folder, schedule.retention()!!.sizeLimit)
            provider.unrelated.remove("late")
            assertEquals(CopyResult.Saved, schedule.onForeground(db))
            assertEquals(1L, schedule.discover("folder").scheduled.getValue(id).single().header.run!!.number)
        }
    }

    @Test
    fun unrelatedEntriesCanBlockPublicationWithoutConsumingARun() = libraryTest { path ->
        val schedule = open(access(path))
        val id = schedule.confirm("folder", DailyOptions(2), 0, true)
        repeat(capacity.maxFiles - 1) { provider.unrelated["other-$it"] = "notes.txt" }
        provider.unrelated["directory"] = ""
        withLibrary(path) { db ->
            assertEquals(CopyResult.TooLarge, schedule.onForeground(db))
            assertEquals(0, provider.count)
            assertEquals(0L, schedule.status()!!.nextDue)
            assertEquals(TreeRoom.Blocked, schedule.retention()!!.room)
            assertEquals(TreeSizeLimit.Folder, schedule.retention()!!.sizeLimit)
            provider.unrelated.remove("directory")
            val reopened = open(access(path))
            assertEquals(CopyResult.Saved, reopened.onForeground(db))
            assertEquals(1L, reopened.discover("folder").scheduled.getValue(id).single().header.run!!.number)
        }
    }

    @Test
    fun manuallyFreeingSpaceAtTheFolderLimitResumesTheSameSchedule() = libraryTest { path ->
        val access = access(path)
        val schedule = open(access)
        val id = schedule.confirm("folder", DailyOptions(2), 0, true)
        provider.conditionalDelete = false
        withLibrary(path) { db ->
            repeat(capacity.maxFiles) { index ->
                val expected = if (index < 2) CopyResult.Saved else CopyResult.CleanupIncomplete
                assertEquals(expected, schedule.onForeground(db))
                if (index == capacity.maxFiles - 2) {
                    val warning = schedule.retention()!!
                    assertEquals(TreeRoom.OneLeft, warning.room)
                    assertEquals(TreeCleanup.Pending, warning.cleanup)
                    assertEquals(now, warning.schedule.lastSuccess)
                }
                now += day
            }
            assertEquals(TreeRoom.Blocked, schedule.retention()!!.room)
            assertEquals(CopyResult.TooLarge, schedule.onForeground(db))
            assertEquals(capacity.maxFiles, provider.count)
            val blocked = schedule.retention()!!
            assertEquals(TreeSizeLimit.Folder, blocked.sizeLimit)
            assertEquals(TreeCleanup.Pending, blocked.cleanup)
            assertEquals(now - day, blocked.schedule.lastSuccess)
            provider.bytes.remove("1")
            val reopened = open(access(path))
            assertEquals(TreeRoom.OneLeft, reopened.retention()!!.room)
            assertEquals(CopyResult.CleanupIncomplete, reopened.onForeground(db))
            assertEquals(now, reopened.status()!!.lastSuccess)
            assertNull(reopened.retention()!!.sizeLimit)
            assertFalse(access.journal.read()!!.containsKey("owned.1"))
            val latest = reopened.discover("folder").scheduled.getValue(id).first()
            assertEquals(capacity.maxFiles + 1L, latest.header.run!!.number)
        }
    }

    @Test
    fun aFailedStatusSaveStillReportsRevocationAndFullStorageWhileOpen() = libraryTest { path ->
        val journal = object : TreeJournal(Path.of("$path-tree")) {
            var unavailable = false
            override fun save(settings: Properties) {
                if (unavailable) throw IOException()
                super.save(settings)
            }
        }
        val schedule = open(TreeAccess(grants, journal, Mutex()) { emptySet() })
        schedule.confirm("folder", DailyOptions(2), 0, true)
        withLibrary(path) { db ->
            journal.unavailable = true
            grants.writes.clear()
            assertEquals(CopyResult.LostAccess, schedule.onForeground(db))
            grants.takeTree("folder")
            provider.space = 0
            assertEquals(CopyResult.Full, schedule.onForeground(db))
            provider.space = capacity.writeBytes
            journal.unavailable = false
            provider.onClose = {
                journal.unavailable = true
                throw CopyRefused(CopyResult.Full)
            }
            assertEquals(CopyResult.Full, schedule.onForeground(db))
            assertTrue(schedule.status()!!.unfinished)
            assertNull(schedule.status()!!.lastSuccess)
        }
    }
}
