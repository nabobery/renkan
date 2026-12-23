package app.renkan.backup

import app.renkan.library.storage.READY_TO_BE_KILLED
import app.renkan.library.storage.SnapshotLimits
import app.renkan.library.storage.awaitKill
import app.renkan.library.storage.killChildWhenReady
import app.renkan.library.storage.libraryTest
import java.io.FilterOutputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.file.AccessDeniedException
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

private val smallLimits = CopyLimits(4096, 500, SnapshotLimits(10, 1024))
private const val NEXT = 86_400_000L

class RenkanProcessTest {
    private fun staging(folder: Path) = Files.newDirectoryStream(folder, "*.partial").use { it.toList() }

    @Test
    fun interruptedPublicationRejectsNonFilesAndKeepsThePreviousCopy() {
        val replacements = if (java.io.File.separatorChar == '\\') listOf("directory") else listOf("directory", "symlink")
        for (replacement in replacements) libraryTest { path ->
            val state = Path.of(path)
            val folder = Files.createDirectory(state.resolveSibling("copies"))
            val writer = DesktopBackups(state, folder, smallLimits)
            val id = writer.enable(0, 2)
            writer.due(0, CopyProtection.Plain) { listOf(seriesRow) }
            val previous = writer.discover().scheduled.getValue(id).single().path
            val bytes = Files.readAllBytes(previous)
            killChildWhenReady(RenkanWriterChild::class.java, "published", path)
            val file = writer.discover().scheduled.getValue(id).first().path
            Files.delete(file)
            if (replacement == "directory") Files.createDirectory(file) else Files.createSymbolicLink(file, previous)
            assertEquals(CopyResult.Interrupted, writer.reconcile(), replacement)
            assertEquals(0L, writer.lastSuccess())
            assertEquals(CopyResult.Saved, writer.due(2 * NEXT, CopyProtection.Plain) { listOf(seriesRow) })
            assertTrue(if (replacement == "directory") Files.isDirectory(file) else Files.isSymbolicLink(file))
            assertContentEquals(bytes, Files.readAllBytes(previous))
        }
    }

    @Test
    fun oversizedRecordEndsTheInterruptedAttempt() = libraryTest { path ->
        val state = Path.of(path)
        val folder = Files.createDirectory(state.resolveSibling("copies"))
        val writer = DesktopBackups(state, folder, smallLimits)
        val id = writer.enable(0, 2)
        writer.due(0, CopyProtection.Plain) { listOf(seriesRow) }
        killChildWhenReady(RenkanWriterChild::class.java, "published", path)
        val file = writer.discover().scheduled.getValue(id).first().path
        val bytes = Files.readAllBytes(file)
        java.nio.ByteBuffer.wrap(bytes).putInt(37 + 24 + 1, smallLimits.recordBytes + 1)
        Files.write(file, bytes)
        assertFailsWith<CopyTooLarge> { Files.newInputStream(file).use { RenkanFiles(smallLimits).read(it) } }
        assertEquals(CopyResult.Interrupted, writer.reconcile())
        assertEquals(0L, writer.lastSuccess())
        assertEquals(CopyResult.Saved, writer.due(2 * NEXT, CopyProtection.Plain) { listOf(seriesRow) })
        assertEquals(listOf(3L, 1L), writer.discover().scheduled.getValue(id).map { it.header.run!!.number })
        assertContentEquals(bytes, Files.readAllBytes(file))
    }

    @Test
    fun revokedReadDuringRecoveryCanBeRetried() = libraryTest { path ->
        val state = Path.of(path)
        val folder = Files.createDirectory(state.resolveSibling("copies"))
        val writer = DesktopBackups(state, folder, smallLimits)
        writer.enable(0, 2)
        writer.due(0, CopyProtection.Plain) { listOf(seriesRow) }
        killChildWhenReady(RenkanWriterChild::class.java, "published", path)
        val target = object : DesktopDestination(folder) {
            override fun input(path: Path) = throw AccessDeniedException("private")
        }
        assertEquals(CopyResult.LostAccess, DesktopBackups(state, target, smallLimits).reconcile())
        val status = writer.status()!!
        assertEquals(CopyResult.LostAccess, status.result)
        assertTrue(status.unfinished)
        assertEquals(0L, status.lastSuccess)
        assertEquals(CopyResult.Interrupted, writer.reconcile())
        assertEquals(NEXT, writer.lastSuccess())
    }

    @Test
    fun recoveryKeepsAReplacementAtTheStagingPath() = libraryTest { path ->
        val state = Path.of(path)
        val folder = Files.createDirectory(state.resolveSibling("copies"))
        val writer = DesktopBackups(state, folder, smallLimits)
        writer.enable(0, 2)
        writer.due(0, CopyProtection.Plain) { listOf(seriesRow) }
        killChildWhenReady(RenkanWriterChild::class.java, "published", path)
        val partial = staging(folder).single()
        val other = Files.writeString(folder.resolve("other"), "keep")
        Files.move(other, partial, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        assertEquals(CopyResult.Interrupted, writer.reconcile())
        assertEquals(NEXT, writer.lastSuccess())
        assertEquals("keep", Files.readString(partial))
    }

    @Test
    fun recoveryRestoresAFileSwappedAfterTheStagingCheck() = swapDuringCleanup(occupied = false)

    @Test
    fun recoveryKeepsBothReplacementsWhenTheOriginalNameIsTaken() = swapDuringCleanup(occupied = true)

    private fun swapDuringCleanup(occupied: Boolean) = libraryTest { path ->
        val state = Path.of(path)
        val folder = Files.createDirectory(state.resolveSibling("copies"))
        val writer = DesktopBackups(state, folder, smallLimits)
        val id = writer.enable(0, 2)
        writer.due(0, CopyProtection.Plain) { listOf(seriesRow) }
        killChildWhenReady(RenkanWriterChild::class.java, "published", path)
        val partial = staging(folder).single()
        val other = Files.writeString(folder.resolve("other"), "first")
        val destination = object : DesktopDestination(folder) {
            override fun identity(path: Path): String? = super.identity(path).also {
                if (path == partial && Files.exists(other)) {
                    Files.move(other, partial, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                }
            }

            override fun link(temp: Path, final: Path) {
                if (occupied && final == partial) Files.writeString(partial, "second", java.nio.file.StandardOpenOption.CREATE_NEW)
                super.link(temp, final)
            }
        }
        val result = DesktopBackups(state, destination, smallLimits).reconcile()
        assertEquals(if (occupied) CopyResult.CleanupIncomplete else CopyResult.Interrupted, result)
        assertEquals(if (occupied) "second" else "first", Files.readString(partial))
        val retained = Files.walk(folder).use { paths ->
            paths.filter { Files.isRegularFile(it) && it != partial && !it.toString().endsWith(".rkn") }.toList()
        }
        if (occupied) assertEquals("first", Files.readString(retained.single())) else assertTrue(retained.isEmpty())
        assertEquals(result, writer.reconcile())
        assertEquals(NEXT, writer.lastSuccess())
        assertEquals(listOf(2L, 1L), writer.discover().scheduled.getValue(id).map { it.header.run!!.number })
        assertEquals(CopyResult.Saved, writer.due(2 * NEXT, CopyProtection.Plain) { listOf(seriesRow) })
    }

    @Test
    fun interruptedRunReportsItAndKeepsThePreviousCopy() {
        for (point in listOf("before", "writing", "verified", "published", "checked")) libraryTest { path ->
            val state = Path.of(path)
            val folder = Files.createDirectory(state.resolveSibling("copies"))
            val writer = DesktopBackups(state, folder, smallLimits)
            val id = writer.enable(0, 2)
            assertEquals(CopyResult.Saved, writer.due(0, CopyProtection.Plain) { listOf(seriesRow) })
            val first = writer.discover().scheduled.getValue(id).single().path
            val bytes = Files.readAllBytes(first)
            killChildWhenReady(RenkanWriterChild::class.java, point, path)
            val restart = DesktopBackups(state, folder, smallLimits)
            assertEquals(CopyResult.Interrupted, restart.reconcile())
            val published = point == "published" || point == "checked"
            assertEquals(if (published) NEXT else 0L, restart.lastSuccess())
            assertEquals(if (published) 2 * NEXT else NEXT, restart.status()!!.nextDue, point)
            val expected = if (published) listOf(2L, 1L) else listOf(1L)
            assertEquals(expected, restart.discover().scheduled.getValue(id).map { it.header.run!!.number })
            assertContentEquals(bytes, Files.readAllBytes(first))
            assertEquals(emptyList(), staging(folder), point)
            assertEquals(CopyResult.Interrupted, restart.reconcile())
        }
    }

    @Test
    fun interruptionWithNoHardLinksOrAnEncryptedFileDoesNotBlockLaterRuns() {
        for (point in listOf("fallback", "encrypted", "damaged")) libraryTest { path ->
            val state = Path.of(path)
            val folder = Files.createDirectory(state.resolveSibling("copies"))
            val writer = DesktopBackups(state, folder, smallLimits)
            val key = RecoverySecret.parse("A".repeat(43))
            val encrypted = point != "fallback"
            val protection = if (encrypted) key else CopyProtection.Plain
            val id = writer.enable(0, 2, key.takeIf { encrypted })
            writer.due(0, protection) { listOf(seriesRow) }
            killChildWhenReady(RenkanWriterChild::class.java, point, path)
            val second = writer.discover(key).scheduled.getValue(id).first()
            assertEquals(2L, second.header.run!!.number)
            if (point == "damaged") {
                Files.write(second.path, Files.readAllBytes(second.path).apply { this[lastIndex]++ })
            } else if (encrypted) {
                assertEquals(CopyResult.KeyUnavailable, writer.reconcile())
                assertEquals(CopyResult.KeyUnavailable, writer.reconcile(RecoverySecret.generate()))
            }
            assertEquals(CopyResult.Interrupted, writer.reconcile(key))
            assertEquals(if (point == "damaged") 0L else NEXT, writer.lastSuccess())
            assertEquals(if (point == "damaged") NEXT else 2 * NEXT, writer.status()!!.nextDue, point)
            assertEquals(emptyList(), staging(folder), point)
            assertEquals(CopyResult.Saved, writer.due(2 * NEXT, protection) { listOf(seriesRow) })
            assertEquals(3L, writer.discover(key).scheduled.getValue(id).first().header.run!!.number)
        }
    }

    @Test
    fun missingSizeOrAReplacementEndsTheAttemptWithoutAdoptingTheFile() {
        for (replace in listOf(false, true)) libraryTest { path ->
            val state = Path.of(path)
            val folder = Files.createDirectory(state.resolveSibling("copies"))
            val writer = DesktopBackups(state, folder, smallLimits)
            val key = RecoverySecret.parse("A".repeat(43))
            val id = writer.enable(0, 2, key)
            writer.due(0, key) { listOf(seriesRow) }
            killChildWhenReady(RenkanWriterChild::class.java, "encrypted", path)
            val file = writer.discover(key).scheduled.getValue(id).first().path
            if (replace) {
                val replacement = Files.copy(file, folder.resolve("replacement"))
                Files.move(replacement, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            } else {
                val journal = state.resolve("runs.properties")
                val props = java.util.Properties()
                Files.newInputStream(journal).use(props::load)
                props.remove("size")
                Files.newOutputStream(journal).use { props.store(it, null) }
            }
            assertEquals(CopyResult.Interrupted, writer.reconcile())
            assertEquals(0L, writer.lastSuccess())
            assertEquals(CopyResult.Saved, writer.due(2 * NEXT, key) { listOf(seriesRow) })
            assertEquals(3, writer.discover(key).scheduled.getValue(id).size)
        }
    }

    @Test
    fun missingIdentityDoesNotRetireAnOwnedStagingFile() = libraryTest { path ->
        val state = Path.of(path)
        val folder = Files.createDirectory(state.resolveSibling("copies"))
        val unavailable = object : DesktopDestination(folder) {
            var published = false
            override fun syncDirectory(directory: Path) {
                super.syncDirectory(directory)
                if (directory == folder) published = true
            }
            override fun identity(path: Path) =
                if (published && path.toString().endsWith(".partial")) null else super.identity(path)
        }
        val writer = DesktopBackups(state, unavailable, smallLimits)
        writer.enable(0, 2)
        assertEquals(CopyResult.CleanupIncomplete, writer.due(0, CopyProtection.Plain) { listOf(seriesRow) })
        assertEquals(1, staging(folder).size)
        val restart = DesktopBackups(state, folder, smallLimits)
        assertEquals(CopyResult.Saved, restart.reconcile())
        assertTrue(staging(folder).isEmpty())
    }

    @Test
    fun failedFallbackCleanupRetriesBeforeClearingTheWriteFailure() = libraryTest { path ->
        val state = Path.of(path)
        val folder = Files.createDirectory(state.resolveSibling("copies"))
        val target = object : DesktopDestination(folder) {
            var failed = false
            override fun link(temp: Path, final: Path) = throw UnsupportedOperationException()
            override fun output(path: Path): OutputStream {
                val stream = super.output(path)
                if (!path.toString().endsWith(".rkn")) return stream
                return object : FilterOutputStream(stream) {
                    override fun write(b: ByteArray, off: Int, len: Int) {
                        failed = true
                        throw IOException("private")
                    }
                }
            }
            override fun identity(path: Path): String? =
                if (failed && path.toString().endsWith(".rkn")) throw AccessDeniedException("private") else super.identity(path)
        }
        val writer = DesktopBackups(state, target, smallLimits)
        writer.enable(0, 2)
        assertEquals(CopyResult.CleanupIncomplete, writer.due(0, CopyProtection.Plain) { listOf(seriesRow) })
        assertEquals(1, Files.newDirectoryStream(folder, "*.rkn").use { it.count() })
        val restart = DesktopBackups(state, folder, smallLimits)
        assertEquals(CopyResult.Failed, restart.reconcile())
        assertEquals(0L, Files.list(folder).use { it.count() })
        assertEquals(null, restart.lastSuccess())
        assertEquals(0L, restart.status()!!.nextDue)
    }

    @Test
    fun stagingMoveRetriesAfterLosingAccess() = libraryTest { path ->
        val state = Path.of(path)
        val folder = Files.createDirectory(state.resolveSibling("copies"))
        val target = deniedAfterMove(folder, ".partial")
        val writer = DesktopBackups(state, target, smallLimits)
        val id = writer.enable(0, 2)
        assertEquals(CopyResult.CleanupIncomplete, writer.due(0, CopyProtection.Plain) { listOf(seriesRow) })
        val cleanup = Files.newDirectoryStream(folder, ".renkan-cleanup-*").use { it.single() }
        assertEquals(1, staging(cleanup).size)
        assertEquals(CopyResult.CleanupIncomplete, writer.reconcile())
        val restart = DesktopBackups(state, folder, smallLimits)
        restart.reconcile()
        assertTrue(Files.notExists(cleanup))
        assertEquals(0L, restart.lastSuccess())
        assertEquals(listOf(1L), restart.discover().scheduled.getValue(id).map { it.header.run!!.number })
        assertEquals(CopyResult.Saved, restart.due(NEXT, CopyProtection.Plain) { listOf(seriesRow) })
    }

    private fun deniedAfterMove(folder: Path, suffix: String) = object : DesktopDestination(folder) {
        override fun identity(path: Path): String? {
            if (path.parent != folder && path.fileName.toString().endsWith(suffix)) throw AccessDeniedException("private")
            return super.identity(path)
        }
    }

    @Test
    fun retentionMoveFailureKeepsTheFirstClaimUntilRetry() = libraryTest { path ->
        val state = Path.of(path)
        val folder = Files.createDirectory(state.resolveSibling("copies"))
        val writer = DesktopBackups(state, folder, smallLimits)
        val id = writer.enable(0, 4)
        for (day in 0..3) writer.due(day * NEXT, CopyProtection.Plain) { listOf(seriesRow) }
        writer.retain(2)
        val denied = DesktopBackups(state, deniedAfterMove(folder, ".rkn"), smallLimits)
        assertEquals(CopyResult.CleanupIncomplete, denied.due(4 * NEXT, CopyProtection.Plain) { listOf(seriesRow) })
        val cleanup = Files.newDirectoryStream(folder, ".renkan-cleanup-*").use { it.single() }
        assertEquals(CopyResult.CleanupIncomplete, writer.reconcile())
        assertTrue(Files.notExists(cleanup))
        assertEquals(listOf(5L, 4L, 3L, 2L, 1L), writer.discover().scheduled.getValue(id).map { it.header.run!!.number })
        assertEquals(CopyResult.Saved, writer.due(5 * NEXT, CopyProtection.Plain) { listOf(seriesRow) })
        assertEquals(listOf(6L, 5L), writer.discover().scheduled.getValue(id).map { it.header.run!!.number })
    }

    @Test
    fun retentionRetriesWhenRestoringTheLinkFails() = libraryTest { path ->
        val state = Path.of(path)
        val folder = Files.createDirectory(state.resolveSibling("copies"))
        val writer = DesktopBackups(state, folder, smallLimits)
        val id = writer.enable(0, 2)
        for (day in 0..3) writer.due(day * NEXT, CopyProtection.Plain) { listOf(seriesRow) }
        killChildWhenReady(RenkanWriterChild::class.java, "pruneClaimed", path)
        val cleanup = Files.newDirectoryStream(folder, ".renkan-cleanup-*").use { it.single() }
        Files.write(writer.discover().scheduled.getValue(id).first().path, byteArrayOf())
        val unavailable = object : DesktopDestination(folder) {
            override fun link(temp: Path, final: Path) = throw UnsupportedOperationException()
        }
        repeat(2) {
            assertEquals(CopyResult.CleanupIncomplete, DesktopBackups(state, unavailable, smallLimits).reconcile())
            assertTrue(Files.exists(cleanup))
        }
        assertEquals(CopyResult.CleanupIncomplete, writer.reconcile())
        assertTrue(Files.notExists(cleanup))
        assertEquals(listOf(4L, 3L), writer.discover().scheduled.getValue(id).map { it.header.run!!.number })
        writer.due(5 * NEXT, CopyProtection.Plain) { listOf(seriesRow) }
        assertEquals(listOf(6L, 4L), writer.discover().scheduled.getValue(id).map { it.header.run!!.number })
    }

    @Test
    fun restartRemovesOnlyAnOwnedStagingClaim() = interruptedCleanup(replace = false)

    @Test
    fun restartKeepsAReplacementInTheCleanupDirectory() = interruptedCleanup(replace = true)

    private fun interruptedCleanup(replace: Boolean) = libraryTest { path ->
        val state = Path.of(path)
        val folder = Files.createDirectory(state.resolveSibling("copies"))
        val writer = DesktopBackups(state, folder, smallLimits)
        val id = writer.enable(0, 2)
        writer.due(0, CopyProtection.Plain) { listOf(seriesRow) }
        val previous = writer.discover().scheduled.getValue(id).single().path
        val bytes = Files.readAllBytes(previous)
        killChildWhenReady(RenkanWriterChild::class.java, "claimed", path)
        val cleanup = Files.newDirectoryStream(folder, ".renkan-cleanup-*").use { it.single() }
        val claimed = staging(cleanup).single()
        if (replace) {
            val other = Files.writeString(folder.resolve("other"), "keep")
            Files.move(other, claimed, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        } else {
            val denied = object : DesktopDestination(folder) {
                override fun identity(path: Path): String? =
                    if (path == claimed) throw AccessDeniedException("private") else super.identity(path)
            }
            assertEquals(CopyResult.CleanupIncomplete, DesktopBackups(state, denied, smallLimits).reconcile())
            assertTrue(Files.exists(claimed))
        }
        val restart = DesktopBackups(state, folder, smallLimits)
        val expected = if (replace) CopyResult.CleanupIncomplete else CopyResult.Interrupted
        assertEquals(expected, restart.reconcile())
        if (replace) assertEquals("keep", Files.readString(claimed)) else assertTrue(Files.notExists(cleanup))
        assertEquals(expected, restart.reconcile())
        assertEquals(NEXT, restart.lastSuccess())
        assertEquals(listOf(2L, 1L), restart.discover().scheduled.getValue(id).map { it.header.run!!.number })
        assertContentEquals(bytes, Files.readAllBytes(previous))
        assertEquals(CopyResult.Saved, restart.due(2 * NEXT, CopyProtection.Plain) { listOf(seriesRow) })
        if (replace) assertEquals("keep", Files.readString(claimed))
    }

    @Test
    fun restartReturnsAnInterruptedRetentionCandidateForReverification() = libraryTest { path ->
        val state = Path.of(path)
        val folder = Files.createDirectory(state.resolveSibling("copies"))
        val writer = DesktopBackups(state, folder, smallLimits)
        val id = writer.enable(0, 2)
        for (day in 0..3) writer.due(day * NEXT, CopyProtection.Plain) { listOf(seriesRow) }
        killChildWhenReady(RenkanWriterChild::class.java, "pruneClaimed", path)
        val cleanup = Files.newDirectoryStream(folder, ".renkan-cleanup-*").use { it.single() }
        assertEquals(1, Files.newDirectoryStream(cleanup, "*.rkn").use { it.count() })
        val newest = writer.discover().scheduled.getValue(id).first().path
        Files.write(newest, byteArrayOf())
        val restart = DesktopBackups(state, folder, smallLimits)
        assertEquals(CopyResult.CleanupIncomplete, restart.reconcile())
        assertTrue(Files.notExists(cleanup))
        assertEquals(4 * NEXT, restart.lastSuccess())
        assertEquals(listOf(4L, 3L), restart.discover().scheduled.getValue(id).map { it.header.run!!.number })
        restart.due(5 * NEXT, CopyProtection.Plain) { listOf(seriesRow) }
        assertEquals(listOf(6L, 4L), restart.discover().scheduled.getValue(id).map { it.header.run!!.number })
    }

    @Test
    fun killedBetweenDeletionsKeepsSuccessAndRecomputesTheNextCleanup() = libraryTest { path ->
        val state = Path.of(path)
        val folder = Files.createDirectory(state.resolveSibling("copies"))
        val writer = DesktopBackups(state, folder, smallLimits)
        val id = writer.enable(0, 4)
        for (day in 0..3) writer.due(day * NEXT, CopyProtection.Plain) { listOf(seriesRow) }
        writer.retain(2)
        killChildWhenReady(RenkanWriterChild::class.java, "prune", path)
        val restart = DesktopBackups(state, folder, smallLimits)
        assertEquals(CopyResult.CleanupIncomplete, restart.reconcile())
        assertEquals(4 * NEXT, restart.lastSuccess())
        assertEquals(listOf(5L, 4L, 3L, 2L), restart.discover().scheduled.getValue(id).map { it.header.run!!.number })
        restart.protect(2)
        assertEquals(CopyResult.Saved, restart.due(5 * NEXT, CopyProtection.Plain) { listOf(seriesRow) })
        assertEquals(listOf(6L, 5L, 2L), restart.discover().scheduled.getValue(id).map { it.header.run!!.number })
    }

    @Test
    fun fullDiskRevocationShortWriteAndFailedCloseNeverReplaceTheGoodCopy() {
        for ((fault, expected) in mapOf(
            "full" to CopyResult.Full, "revoked" to CopyResult.LostAccess, "read" to CopyResult.LostAccess,
            "short" to CopyResult.Invalid, "close" to CopyResult.Failed,
        )) libraryTest { path ->
            val state = Path.of(path)
            val folder = Files.createDirectory(state.resolveSibling("copies"))
            val writer = DesktopBackups(state, folder, smallLimits)
            val id = writer.enable(0, 2)
            writer.due(0, CopyProtection.Plain) { listOf(seriesRow) }
            val first = writer.discover().scheduled.getValue(id).single().path
            val bytes = Files.readAllBytes(first)
            val target = object : DesktopDestination(folder) {
                override fun output(path: Path) = object : FilterOutputStream(super.output(path)) {
                    override fun write(b: ByteArray, off: Int, len: Int) {
                        when (fault) {
                            "full" -> throw FileSystemException("private", null, "No space left on device")
                            "revoked" -> throw AccessDeniedException("private")
                            "short" -> out.write(b, off, len - 1)
                            else -> out.write(b, off, len)
                        }
                    }
                    override fun close() {
                        super.close()
                        if (fault == "close") throw IOException("private")
                    }
                }
                override fun input(path: Path) = if (fault == "read") throw AccessDeniedException("private") else super.input(path)
            }
            val failing = DesktopBackups(state, target, smallLimits)
            assertEquals(expected, failing.due(NEXT, CopyProtection.Plain) { listOf(seriesRow) }, fault)
            assertEquals(expected, writer.reconcile())
            assertEquals(0L, writer.lastSuccess())
            assertEquals(NEXT, writer.status()!!.nextDue, fault)
            assertContentEquals(bytes, Files.readAllBytes(first))
            assertEquals(first, writer.discover().scheduled.getValue(id).single().path)
        }
    }
}

object RenkanWriterChild {
    @JvmStatic
    fun main(args: Array<String>) {
        val (point, file) = args
        val state = Path.of(file)
        fun reached(stage: String) {
            if (point == stage) {
                println(READY_TO_BE_KILLED)
                awaitKill()
            }
        }
        val target = object : DesktopDestination(state.resolveSibling("copies")) {
            override fun identity(path: Path): String? {
                if (path.parent.fileName.toString().startsWith(".renkan-cleanup-")) {
                    reached(if (path.fileName.toString().endsWith(".partial")) "claimed" else "pruneClaimed")
                }
                return super.identity(path)
            }

            override fun output(path: Path): OutputStream = object : FilterOutputStream(super.output(path)) {
                override fun write(b: ByteArray, off: Int, len: Int) {
                    out.write(b, off, len)
                    reached("writing")
                }
            }
            override fun link(temp: Path, final: Path) {
                if (point == "fallback") throw UnsupportedOperationException()
                super.link(temp, final)
            }
            override fun remove(checked: CheckedCopy, cleanup: Uuid): Boolean = super.remove(checked, cleanup).also { reached("prune") }
            override fun publish(temp: Path, final: Path, cleanup: Uuid, onCreate: (String?) -> Unit) {
                reached("verified")
                super.publish(temp, final, cleanup, onCreate)
                if (point in listOf("fallback", "encrypted", "damaged", "manualEncrypted")) reached(point)
                reached("published")
            }
            override fun input(path: Path) = object : java.io.FilterInputStream(super.input(path)) {
                override fun close() {
                    super.close()
                    if (path.fileName.toString().endsWith(".rkn")) reached("checked")
                }
            }
        }
        val writer = DesktopBackups(state, target, smallLimits)
        val key = RecoverySecret.parse("A".repeat(43))
        if (point == "manualEncrypted") {
            writer.manual(NEXT, key) { listOf(seriesRow) }
            return
        }
        val protection = if (point in listOf("encrypted", "damaged")) key else CopyProtection.Plain
        writer.due(if (point.startsWith("prune")) 4 * NEXT else NEXT, protection) {
            reached("before")
            listOf(seriesRow)
        }
    }
}
