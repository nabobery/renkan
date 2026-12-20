package app.renkan.backup

import app.renkan.library.storage.SnapshotLimits
import app.renkan.library.storage.libraryTest
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

class RenkanFolderTest {
    private val limits = CopyLimits(4096, 500, SnapshotLimits(10, 1024))
    private val day = 86_400_000L

    @Test
    fun catchUpOnceThenKeepOnlyTheLastTwoVerifiedScheduledRuns() = libraryTest { path ->
        val state = Path.of(path)
        val destination = Files.createDirectory(state.resolveSibling("copies"))
        fun open() = DesktopBackups(state, destination, limits)
        assertFailsWith<IllegalArgumentException> { open().enable(0L, 1) }
        val id = open().enable(0L, 2)
        fun tick(now: Long) = open().due(now, CopyProtection.Plain) { listOf(seriesRow) }
        assertEquals(CopyResult.Saved, tick(0))
        assertFailsWith<IllegalArgumentException> { open().retain(1) }
        assertEquals(CopyResult.Saved, tick(5 * day))
        assertEquals(CopyResult.NotDue, tick(5 * day))
        assertEquals(CopyResult.NotDue, tick(5 * day + 1))
        assertEquals(CopyResult.Saved, open().manual(6 * day, CopyProtection.Plain) { listOf(seriesRow) })
        val other = DesktopBackups(state.resolveSibling("other"), destination, limits)
        val second = other.enable(0, 2)
        assertEquals(CopyResult.Saved, other.due(0, CopyProtection.Plain) { listOf(seriesRow) })
        val old = Files.writeString(destination.resolve("renkan-lookalike.rkn"), "keep")
        for (d in 6..8) assertEquals(CopyResult.Saved, tick(d * day))
        val scan = open().discover()
        assertEquals(listOf(5L, 4L), scan.scheduled.getValue(id).map { it.header.run!!.number })
        assertEquals(1L, scan.scheduled.getValue(second).single().header.run!!.number)
        assertEquals(1, scan.manual.size)
        assertEquals("keep", Files.readString(old))
        assertEquals(5L, Files.list(destination).use { it.count() })
    }

    @Test
    fun damagedNewestNeverCostsTheFallbackAndFreshInstallInheritsNoOwnership() = libraryTest { path ->
        val state = Path.of(path)
        val destination = Files.createDirectory(state.resolveSibling("copies"))
        val writer = DesktopBackups(state, destination, limits)
        val id = writer.enable(0, 3)
        for (d in 0..2) writer.due(d * day, CopyProtection.Plain) { listOf(seriesRow) }
        val fresh = DesktopBackups(state.resolveSibling("new"), destination, limits)
        val newest = fresh.discover().scheduled.getValue(id).first()
        val damaged = Files.write(newest.path, Files.readAllBytes(newest.path).copyOf(50))
        val before = Files.readAllBytes(damaged)
        val scan = fresh.discover()
        assertEquals(listOf(2L, 1L), scan.scheduled.getValue(id).map { it.header.run!!.number })
        assertEquals(CopyProblem.Damaged, scan.problems.getValue(damaged))
        assertEquals(CopyResult.NotDue, fresh.due(7 * day, CopyProtection.Plain) { error("No schedule") })
        assertEquals(CopyResult.CleanupIncomplete, writer.due(3 * day, CopyProtection.Plain) { listOf(seriesRow) })
        assertContentEquals(before, Files.readAllBytes(damaged))
        assertEquals(listOf(4L, 2L, 1L), fresh.discover().scheduled.getValue(id).map { it.header.run!!.number })
    }

    @Test
    fun invalidRetentionReplacementAndProtectionNeverAuthorizeDeletion() = libraryTest { path ->
        val state = Path.of(path)
        val folder = Files.createDirectory(state.resolveSibling("copies"))
        val writer = DesktopBackups(state, folder, limits)
        val id = writer.enable(0, 3)
        fun tick(d: Int) = writer.due(d * day, CopyProtection.Plain) { listOf(seriesRow) }
        for (d in 0..2) assertEquals(CopyResult.Saved, tick(d))
        val original = writer.discover().scheduled.getValue(id)
        val first = original.last()
        val replacement = Files.createTempFile(folder, "replacement", ".tmp")
        Files.write(replacement, Files.readAllBytes(first.path))
        Files.move(replacement, first.path, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        val saved = Files.readAllBytes(first.path)
        val journal = state.resolve("runs.properties")
        val settings = java.util.Properties()
        Files.newInputStream(journal).use(settings::load)
        settings.setProperty("keep", "1")
        Files.newOutputStream(journal).use { settings.store(it, null) }
        writer.protect(2)
        assertEquals(CopyResult.CleanupIncomplete, tick(3))
        assertEquals(4, writer.discover().scheduled.getValue(id).size)
        writer.retain(2)
        assertEquals(CopyResult.CleanupIncomplete, tick(4))
        assertEquals(listOf(5L, 4L, 2L, 1L), writer.discover().scheduled.getValue(id).map { it.header.run!!.number })
        assertContentEquals(saved, Files.readAllBytes(first.path))
    }

    @Test
    fun racingWindowsWriteOneCatchUpAndLeaveManualCopiesAlone() = libraryTest { path ->
        val state = Path.of(path)
        val folder = Files.createDirectory(state.resolveSibling("copies"))
        val id = DesktopBackups(state, folder, limits).enable(0, 2)
        val barrier = java.util.concurrent.CyclicBarrier(3)
        val pool = java.util.concurrent.Executors.newFixedThreadPool(3)
        try {
            val jobs = List(3) { i ->
                pool.submit<CopyResult> {
                    val writer = DesktopBackups(state, folder, limits)
                    barrier.await(10, java.util.concurrent.TimeUnit.SECONDS)
                    if (i == 0) writer.manual(day, CopyProtection.Plain) { listOf(seriesRow) }
                    else writer.due(day, CopyProtection.Plain) { listOf(seriesRow) }
                }
            }
            val results = jobs.map { it.get(30, java.util.concurrent.TimeUnit.SECONDS) }
            assertEquals(2, results.count { it == CopyResult.Saved })
            assertEquals(1, results.count { it == CopyResult.NotDue })
        } finally {
            pool.shutdownNow()
        }
        val scan = DesktopBackups(state, folder, limits).discover()
        assertEquals(1, scan.manual.size)
        assertEquals(1L, scan.scheduled.getValue(id).single().header.run!!.number)
    }

    @Test
    fun encryptedScheduleRefusesAPlainRunAndDoesNotExposeTheHeaderWithoutASecret() = libraryTest { path ->
        val state = Path.of(path)
        val folder = Files.createDirectory(state.resolveSibling("copies"))
        val writer = DesktopBackups(state, folder, limits)
        val secret = RecoverySecret.generate()
        val id = writer.enable(0, 2, encrypted = true)
        assertEquals(CopyResult.KeyUnavailable, writer.due(0, CopyProtection.Plain) { error("No snapshot without a key") })
        assertEquals(0L, Files.list(folder).use { it.count() })
        assertEquals(CopyResult.Saved, writer.due(0, secret) { listOf(seriesRow) })
        val scan = writer.discover()
        assertTrue(scan.scheduled.isEmpty())
        assertEquals(CopyProblem.Locked, scan.problems.values.single())
        assertEquals(1L, writer.discover(secret).scheduled.getValue(id).single().header.run!!.number)
    }

    @Test
    fun directorySyncMustSucceedBeforeRecordingEitherPublication() {
        for (fallback in listOf(false, true)) libraryTest { path ->
            val state = Path.of(path)
            val folder = Files.createDirectory(state.resolveSibling("copies"))
            val target = object : DesktopDestination(folder) {
                override fun link(temp: Path, final: Path) {
                    if (fallback) throw UnsupportedOperationException()
                    super.link(temp, final)
                }

                override fun syncDirectory(directory: Path) {
                    if (directory != folder) return super.syncDirectory(directory)
                    assertEquals(1, Files.newDirectoryStream(folder, "*.rkn").use { it.count() })
                    throw java.io.IOException("private")
                }
            }
            val writer = DesktopBackups(state, target, limits)
            writer.enable(0, 2)
            assertEquals(CopyResult.Failed, writer.due(0, CopyProtection.Plain) { listOf(seriesRow) })
            assertEquals(null, writer.lastSuccess())
        }
    }

    @Test
    fun firstJournalWaitsForTheStateParentToSync() = libraryTest { path ->
        val state = Path.of(path)
        val folder = Files.createDirectory(state.resolveSibling("copies"))
        val target = object : DesktopDestination(folder) {
            override fun syncDirectory(directory: Path) {
                if (directory == state.parent) {
                    assertTrue(Files.isDirectory(state))
                    throw java.io.IOException("private")
                }
                super.syncDirectory(directory)
            }
        }
        val writer = DesktopBackups(state, target, limits)
        repeat(2) {
            assertFailsWith<java.io.IOException> { writer.enable(0, 2) }
            assertTrue(Files.notExists(state.resolve("runs.properties")))
        }
        DesktopBackups(state, folder, limits).enable(0, 2)
    }

    @Test
    fun failedSyncAfterJournalReplacementStopsPruning() = libraryTest { path ->
        val state = Path.of(path)
        val folder = Files.createDirectory(state.resolveSibling("copies"))
        val writer = DesktopBackups(state, folder, limits)
        val id = writer.enable(0, 2)
        for (d in 0..1) assertEquals(CopyResult.Saved, writer.due(d * day, CopyProtection.Plain) { listOf(seriesRow) })
        val target = object : DesktopDestination(folder) {
            override fun syncDirectory(directory: Path) {
                if (directory == state) {
                    val journal = java.util.Properties()
                    Files.newInputStream(state.resolve("runs.properties")).use(journal::load)
                    if (journal.getProperty("success") == (2 * day).toString()) throw java.io.IOException("private")
                }
                super.syncDirectory(directory)
            }
        }
        val failing = DesktopBackups(state, target, limits)
        assertEquals(CopyResult.Failed, failing.due(2 * day, CopyProtection.Plain) { listOf(seriesRow) })
        assertEquals(listOf(3L, 2L, 1L), writer.discover().scheduled.getValue(id).map { it.header.run!!.number })
        assertEquals(CopyResult.CleanupIncomplete, writer.reconcile())
        assertEquals(CopyResult.Saved, writer.due(3 * day, CopyProtection.Plain) { listOf(seriesRow) })
        assertEquals(listOf(4L, 3L), writer.discover().scheduled.getValue(id).map { it.header.run!!.number })
    }

    @Test
    fun cancellationRemovesOwnedStagingBeforeRestart() = libraryTest { path ->
        val state = Path.of(path)
        val folder = Files.createDirectory(state.resolveSibling("copies"))
        val destination = object : DesktopDestination(folder) {
            override fun link(temp: Path, final: Path) = throw kotlinx.coroutines.CancellationException()
        }
        val writer = DesktopBackups(state, destination, limits)
        writer.enable(0, 2)
        assertFailsWith<kotlinx.coroutines.CancellationException> {
            writer.due(0, CopyProtection.Plain) { listOf(seriesRow) }
        }
        assertEquals(0L, Files.list(folder).use { it.count() })
        assertEquals(CopyResult.Interrupted, DesktopBackups(state, folder, limits).reconcile())
    }

    @Test
    fun directoriesAreUnreadableAndNeverPrunedAsFiles() = libraryTest { path ->
        val state = Path.of(path)
        val folder = Files.createDirectory(state.resolveSibling("copies"))
        val writer = DesktopBackups(state, folder, limits)
        val id = writer.enable(0, 2)
        assertEquals(CopyResult.Saved, writer.due(0, CopyProtection.Plain) { listOf(seriesRow) })
        val directory = writer.discover().scheduled.getValue(id).single().path
        Files.delete(directory)
        Files.createDirectory(directory)
        assertEquals(CopyProblem.Unreadable, writer.discover().problems[directory])
        assertEquals(CopyResult.Saved, writer.due(day, CopyProtection.Plain) { listOf(seriesRow) })
        for (run in 2..3) {
            assertEquals(CopyResult.CleanupIncomplete, writer.due(day * run, CopyProtection.Plain) { listOf(seriesRow) })
        }
        assertTrue(Files.isDirectory(directory))
        val scan = writer.discover()
        assertEquals(CopyProblem.Unreadable, scan.problems[directory])
        assertEquals(listOf(4L, 3L), scan.scheduled.getValue(id).map { it.header.run!!.number })
    }

    @Test
    fun identitySurvivesAHardLinkButChangesForACopyWithTheSameAttributes() = libraryTest { path ->
        val folder = Path.of(path).parent
        val original = Files.writeString(folder.resolve("original"), "same bytes")
        val alias = Files.createLink(folder.resolve("alias"), original)
        val copy = Files.copy(original, folder.resolve("copy"), java.nio.file.StandardCopyOption.COPY_ATTRIBUTES)
        val identity = requireNotNull(DesktopDestination(folder).identity(original))
        Files.delete(original)
        val reopened = DesktopDestination(folder)
        assertEquals(identity, reopened.identity(alias))
        assertTrue(identity != requireNotNull(reopened.identity(copy)))
    }

    @Test
    fun sameByteReplacementDuringPublicationCannotBecomeOwned() = libraryTest { path ->
        val state = Path.of(path)
        val folder = Files.createDirectory(state.resolveSibling("copies"))
        val target = object : DesktopDestination(folder) {
            override fun publish(temp: Path, final: Path, cleanup: Uuid, onCreate: (String?) -> Unit) {
                super.publish(temp, final, cleanup, onCreate)
                val other = Files.copy(final, folder.resolve("other"))
                Files.move(other, final, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            }
        }
        val writer = DesktopBackups(state, target, limits)
        writer.enable(0, 2)
        assertEquals(CopyResult.Invalid, writer.due(0, CopyProtection.Plain) { listOf(seriesRow) })
        assertEquals(null, writer.lastSuccess())
    }

    @Test
    fun publishFailuresDoNotRetryDeniedWritesOrLeaveEmptyFinalFiles() = libraryTest { path ->
        val root = Path.of(path).parent
        for (reason in listOf("denied", "missing", "failed")) {
            val state = root.resolve("state-$reason")
            val directory = Files.createDirectory(root.resolve(reason))
            val target = object : DesktopDestination(directory) {
                override fun link(temp: Path, final: Path) {
                    when (reason) {
                        "denied" -> throw java.nio.file.AccessDeniedException("private")
                        "missing" -> throw java.nio.file.NoSuchFileException("private")
                        else -> throw UnsupportedOperationException()
                    }
                }

                override fun output(path: Path): java.io.OutputStream {
                    val stream = super.output(path)
                    if (!path.fileName.toString().endsWith(".rkn")) return stream
                    return object : java.io.FilterOutputStream(stream) {
                        override fun write(b: ByteArray, off: Int, len: Int) = throw java.io.IOException("private")
                    }
                }
            }
            val writer = DesktopBackups(state, target, limits)
            writer.enable(0, 2)
            val expected = if (reason == "failed") CopyResult.Failed else CopyResult.LostAccess
            assertEquals(expected, writer.due(0, CopyProtection.Plain) { listOf(seriesRow) })
            assertEquals(0L, Files.list(directory).use { it.count() })
        }
    }
}
