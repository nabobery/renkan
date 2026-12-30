package app.renkan.backup

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.SQLiteException
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import app.renkan.activation.Sha256
import app.renkan.capacity.AndroidProbe
import app.renkan.capacity.Sampler
import app.renkan.catalog.PackageFormat
import app.renkan.library.storage.BackupSelection
import app.renkan.library.storage.BackupTable
import app.renkan.library.storage.LibraryDatabase
import app.renkan.library.storage.LocalChapterImport
import app.renkan.library.storage.LocalEditionImport
import app.renkan.library.storage.LocalPageImport
import app.renkan.library.storage.PageAnchor
import app.renkan.library.storage.ReadingDirection
import app.renkan.library.storage.ReadingMode
import app.renkan.library.storage.ReadingPosition
import app.renkan.library.storage.ReadingPositionUpdate
import app.renkan.library.storage.RecoveryAttempt
import app.renkan.library.storage.RecoveryResult
import app.renkan.reader.ResourceBudget
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertFailsWith
import kotlin.time.Instant
import kotlin.uuid.Uuid
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal class ScheduledCopyTrial(
    private val work: Path,
    private val probe: AndroidProbe,
    private val capacity: CopyCapacity,
    private val memory: ResourceBudget,
    private val report: (JSONObject) -> Unit,
) {
    private val source = work.resolve("source.db")
    private val target = work.resolve("target.db")
    private val limits = capacity.limits.snapshot

    suspend fun run(
        chapters: Int,
        writer: TreeSchedule,
        fresh: TreeSchedule,
        tree: String,
        id: Uuid,
        setTime: (Long) -> Unit,
    ) {
        val driver = SnapshotDriver()
        val db = LibraryDatabase.open(source.toString(), driver, PackageFormat.Apk)
        try {
            val update = populate(db, chapters)
            repeat(2) { run ->
                setTime(run * DAY)
                check(writer.onForeground(db) == CopyResult.Saved)
            }
            setTime(2 * DAY)
            phase("budgetConflict") {
                val other = memory.reserve(1)
                try {
                    check(writer.onForeground(db) == CopyResult.CapacityUnavailable)
                    check(memory.inUse == 1L)
                } finally {
                    other.release()
                }
            }
            val refused = checkNotNull(writer.status())
            check(refused.lastSuccess == DAY && refused.result == CopyResult.CapacityUnavailable && !refused.unfinished)
            val count = phase("snapshot", source) {
                capacity.reserved(memory) { db.backupSnapshot(limits).size }
            }
            val (wait, total) = phase("snapshotWithSave", source) { snapshotWithSave(db, driver, update, count) }
            report(JSONObject().put("snapshotRows", count).put("saveWaitNanos", wait).put("competingSaveNanos", total))
            check(db.read { it.readingProgress(update.chapterId).position } == update.position)
            phase("writeAndReadBack", source) {
                check(writer.onForeground(db) == CopyResult.CleanupIncomplete)
            }
            val status = checkNotNull(writer.status())
            check(!status.unfinished && status.id == id && status.lastSuccess == 2 * DAY && status.result == CopyResult.CleanupIncomplete)
            val scan = phase("folderScan") { fresh.discover(tree) }
            check(scan.problems.isEmpty() && scan.manual.isEmpty() && scan.scheduled.keys == setOf(id))
            val copies = scan.scheduled.getValue(id)
            check(copies.map { it.header.run?.number } == listOf(3L, 2L, 1L))
            val expected = digest(db)
            report(JSONObject().put("rows", expected.first).put("lastVerifiedRun", copies.first().header.run!!.number)
                .put("cleanup", status.result.name).put("intactCopies", copies.size))
            recover(fresh, copies.first(), expected, update, chapters)
        } finally {
            withContext(NonCancellable) { db.close() }
        }
    }

    private suspend fun populate(db: LibraryDatabase, chapters: Int): ReadingPositionUpdate {
        val chapter = db.write { writer ->
            val entries = List(chapters) { index ->
                val pages = List(20) { LocalPageImport("Volume 01/Chapter $index/Page $it.png", it) }
                LocalChapterImport("trial-$index.cbz", index.toString(), null, pages)
            }
            writer.importEdition(LocalEditionImport("Trial", null, null, entries)).chapters.first()
        }
        val page = db.read { it.manifestRevisions(chapter.chapterId).single().pages[1] }
        val position = ReadingPosition(PageAnchor(page.id, 0.25), ReadingMode.SinglePage, ReadingDirection.RightToLeft)
        return ReadingPositionUpdate(chapter.chapterId, 0, chapter.manifestRevisionId, position, readAt = Instant.fromEpochMilliseconds(DAY))
    }

    private suspend fun snapshotWithSave(
        db: LibraryDatabase,
        driver: SnapshotDriver,
        update: ReadingPositionUpdate,
        expectedRows: Int,
    ) = coroutineScope {
        lateinit var save: Deferred<Pair<Long, Long>>
        driver.onSnapshot = {
            val start = System.nanoTime()
            save = async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                val wait = db.write {
                    val entered = System.nanoTime()
                    it.saveReadingPosition(update)
                    entered - start
                }
                wait to (System.nanoTime() - start)
            }
        }
        capacity.reserved(memory) {
            val rows = db.backupSnapshot(limits)
            check(rows.size == expectedRows && rows.none { it.kind == BackupTable.Progress && it["page_id"] != null })
        }
        save.await()
    }

    private suspend fun digest(db: LibraryDatabase) = capacity.reserved(memory) {
        val digest = RowDigest(JavaDecisionHash())
        var count = 0
        db.backupSnapshot(limits, BackupSelection()) {
            digest.add(it)
            count++
        }
        count to digest.finish()
    }

    private suspend fun recover(
        fresh: TreeSchedule,
        copy: TreeCopy,
        expected: Pair<Int, Sha256>,
        update: ReadingPositionUpdate,
        chapters: Int,
    ) {
        val db = LibraryDatabase.open(target.toString(), PackageFormat.Apk)
        try {
            val attempt = RecoveryAttempt("trial", Sha256(copy.digest))
            fun execute(sql: String) = BundledSQLiteDriver().open(target.toString()).use { it.execSQL(sql) }
            execute("CREATE TRIGGER trial_abort BEFORE INSERT ON recovery_receipt BEGIN SELECT RAISE(ABORT, 'trial rollback'); END")
            phase("rollback", target) {
                val failure = assertFailsWith<SQLiteException> { fresh.recover(db, copy, attempt.id) }
                check(failure.message?.contains("trial rollback") == true)
            }
            check(db.checkRecovery(attempt) == null && digest(db).first == 0)
            execute("DROP TRIGGER trial_abort")
            phase("recovery", target) {
                check(fresh.recover(db, copy, attempt.id) == RecoveryResult.Applied)
            }
            check(db.checkRecovery(attempt) == RecoveryResult.Applied)
            phase("listingQueries", target) {
                db.read { reader ->
                    val edition = reader.display.members().single().edition
                    check(reader.chapters(edition.id).size == chapters)
                    check(reader.readingProgress(update.chapterId).position == update.position)
                }
            }
            check(digest(db) == expected)
        } finally {
            withContext(NonCancellable) { db.close() }
        }
    }

    private suspend fun <T> phase(name: String, database: Path? = null, block: suspend () -> T): T {
        check(memory.inUse == 0L)
        val journals = work.resolve("journals")
        fun scheduleBytes() = Files.newDirectoryStream(journals).use { files -> files.sumOf { Files.size(it) } }
        val sampler = Sampler(probe, database ?: source, journals)
        val initialSchedule = scheduleBytes()
        val initialPss = probe.pages()
        val before = probe.sample()
        val result: T
        val elapsed: Long
        try {
            sampler.start()
            val start = System.nanoTime()
            result = block()
            elapsed = System.nanoTime() - start
        } finally {
            sampler.stop()
        }
        check(memory.inUse == 0L)
        val after = probe.sample()
        val peak = sampler.peaks().getValue(Sampler.ALL).higher(before).higher(after)
            .higherPages(initialPss).higherPages(probe.pages())
        val disk = sampler.disk()
        val record = JSONObject().put("phase", name).put("nanos", elapsed)
            .put("heapBefore", before.javaUsed).put("heapAfter", after.javaUsed).put("heapPeak", peak.javaBytes)
            .put("nativePeak", peak.nativeBytes ?: JSONObject.NULL).put("pssPeak", peak.pssOrRssBytes ?: JSONObject.NULL)
            .put("scheduleFilesPeak", maxOf(initialSchedule, disk.staging, scheduleBytes()))
        if (database != null) {
            val end = Files.size(database)
            record.put("database", database.fileName.toString()).put("dbBefore", disk.initialDb).put("dbAfter", end)
                .put("dbPeak", maxOf(disk.initialDb, disk.db, end)).put("journalPeak", disk.journal).put("walPeak", disk.wal)
        }
        report(record)
        return result
    }

    private class SnapshotDriver : SQLiteDriver {
        @Volatile var onSnapshot: (() -> Unit)? = null

        override fun open(fileName: String): SQLiteConnection {
            val db = BundledSQLiteDriver().open(fileName)
            return object : SQLiteConnection by db {
                override fun prepare(sql: String): SQLiteStatement {
                    if ("FROM series r " in sql) onSnapshot?.let {
                        onSnapshot = null
                        it()
                    }
                    return db.prepare(sql)
                }
            }
        }
    }

    private companion object {
        const val DAY = 86_400_000L
    }
}
