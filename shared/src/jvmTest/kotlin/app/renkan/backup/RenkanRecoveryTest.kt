package app.renkan.backup

import app.renkan.activation.Sha256
import app.renkan.catalog.PackageFormat
import app.renkan.library.storage.BackupRow
import app.renkan.library.storage.BackupSelection
import app.renkan.library.storage.BackupTable
import app.renkan.library.storage.ImportFixture
import app.renkan.library.storage.LibraryDatabase
import app.renkan.library.storage.READY_TO_BE_KILLED
import app.renkan.library.storage.RecoveryAttempt
import app.renkan.library.storage.RecoveryResult
import app.renkan.library.storage.SnapshotLimits
import app.renkan.library.storage.awaitKill
import app.renkan.library.storage.integrityProblems
import app.renkan.library.storage.killChildWhenReady
import app.renkan.library.storage.libraryTest
import app.renkan.library.storage.rawExecute
import app.renkan.library.storage.singleChapterEdition
import app.renkan.library.storage.useThenClose
import app.renkan.library.storage.withLibrary
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

private val recoveryLimits = CopyLimits(100_000, 10_000, SnapshotLimits(500, 50_000))
private val recoveryAttempt = RecoveryAttempt("lost", Sha256("b".repeat(64)))

class RenkanRecoveryTest {
    @Test
    fun freshInstallRecoversTheLatestIntactRunAfterPruningWithOnlyTheSecret() = libraryTest { path ->
        val folder = Files.createDirectory(Path.of(path).resolveSibling("copies"))
        val writer = DesktopBackups(folder.resolveSibling("state"), folder, recoveryLimits)
        val secret = RecoverySecret.generate()
        val schedule = writer.enable(0, 3, secret)
        val snapshots = withLibrary(path) { db ->
            db.write { it.imports.restoreFresh(ImportFixture.attempt(), ImportFixture.restore(), ImportFixture.at) }
            (1..5).map { number ->
                db.write { it.importEdition(singleChapterEdition("Book $number", "private-$number")) }
                val rows = db.backupSnapshot(recoveryLimits.snapshot, BackupSelection(true, true))
                assertEquals(CopyResult.Saved, writer.due((number - 1) * 86_400_000L, secret) { rows })
                rows
            }
        }
        val fresh = DesktopBackups(folder.resolveSibling("fresh"), folder, recoveryLimits)
        val key = RecoverySecret.parse(secret.export())
        val copies = fresh.discover(key).scheduled.getValue(schedule)
        assertEquals(listOf(5L, 4L, 3L), copies.map { it.header.run!!.number })
        Files.write(copies.first().path, byteArrayOf(1, 2))
        val scan = fresh.discover(key)
        assertEquals(CopyProblem.Damaged, scan.problems[copies.first().path])
        val intact = scan.scheduled.getValue(schedule)
        assertEquals(listOf(4L, 3L), intact.map { it.header.run!!.number })
        val choice = intact.first()
        val target = "$path-new"
        withLibrary(target) { db ->
            suspend fun apply(secret: RecoverySecret?) = fresh.recover(db, choice, "attempt", secret, ImportFixture.at)
            assertFailsWith<SecretRequired> { apply(null) }
            assertFailsWith<CopyAuthenticationFailed> { apply(RecoverySecret.generate()) }
            val fallback = intact.last()
            Files.newOutputStream(fallback.path).use {
                RenkanFiles(recoveryLimits).write(RenkanCopy(fallback.header, snapshots[3]), key, it)
            }
            assertFailsWith<InvalidCopy> { fresh.recover(db, fallback, "other", key, ImportFixture.at) }
            assertTrue(db.read { it.imports.isFresh() })
            assertEquals(RecoveryResult.Applied, apply(key))
        }
        Files.delete(choice.path)
        withLibrary(target) { db ->
            assertEquals(RecoveryResult.Applied, fresh.recover(db, choice, "attempt", null, ImportFixture.at))
            assertEquals(snapshots[3], db.backupSnapshot(recoveryLimits.snapshot, BackupSelection(true, true)))
        }
        assertEquals(emptyList(), integrityProblems(target))
    }

    @Test
    fun aBadFinalChunkNeitherOffersAPartialCopyNorCommitsEarlierRows() = libraryTest { path ->
        val folder = Files.createDirectory(Path.of(path).resolveSibling("copies"))
        val limits = recoveryLimits.copy(snapshot = SnapshotLimits(500, 100_000))
        val writer = DesktopBackups(folder.resolveSibling("state"), folder, limits)
        val key = RecoverySecret.generate()
        val rows = List(10) { BackupRow(BackupTable.Series, listOf("s$it", "t".repeat(8000), null)) }
        assertEquals(CopyResult.Saved, writer.manual(0, key) { rows })
        val copy = writer.discover(key).manual.single()
        val bytes = Files.readAllBytes(copy.path)
        val damaged = bytes.copyOf().apply { this[lastIndex]++ }
        Files.write(copy.path, damaged)
        val scan = writer.discover(key)
        assertTrue(scan.manual.isEmpty())
        assertEquals(CopyProblem.Locked, scan.problems[copy.path])
        withLibrary(path) { db ->
            fun damagePrivateCopy(staged: Boolean) {
                if (staged) {
                    val file = Files.list(writer.staging).use { it.toList().single() }
                    Files.write(file, damaged)
                }
            }
            for (privateCopy in listOf(false, true)) {
                if (privateCopy) Files.write(copy.path, bytes)
                assertFailsWith<CopyAuthenticationFailed> {
                    writer.recover(db, copy, "attempt", key, ImportFixture.at, ::damagePrivateCopy)
                }
                assertTrue(db.backupSnapshot(limits.snapshot).isEmpty())
                assertEquals(null, db.recoveryResult(RecoveryAttempt("attempt", Sha256(copy.digest))))
                assertEquals(0L, Files.list(writer.staging).use { it.count() })
            }
            assertEquals(RecoveryResult.Applied, writer.recover(db, copy, "attempt", key, ImportFixture.at))
            assertEquals(rows, db.backupSnapshot(limits.snapshot))
        }
    }

    @Test
    fun aNonRegularReplacementIsRejectedBeforeOpeningIt() = libraryTest { path ->
        val folder = Files.createDirectory(Path.of(path).resolveSibling("copies"))
        val writer = DesktopBackups(folder.resolveSibling("state"), folder, recoveryLimits)
        assertEquals(CopyResult.Saved, writer.manual(0, CopyProtection.Plain) { emptyList() })
        val choice = writer.discover().manual.single()
        Files.delete(choice.path)
        Files.createDirectory(choice.path)
        val destination = object : DesktopDestination(folder) {
            override fun input(path: Path): InputStream = error("Opened a non-regular file")
        }
        val fresh = DesktopBackups(folder.resolveSibling("fresh"), destination, recoveryLimits)
        withLibrary(path) { db ->
            assertFailsWith<NonRegularCopy> { fresh.recover(db, choice, "attempt", null, ImportFixture.at) }
            assertEquals(null, db.recoveryResult(RecoveryAttempt("attempt", Sha256(choice.digest))))
        }
    }

    @Test
    fun aConcurrentAddDuringVerificationPreventsRecovery() = libraryTest { path ->
        val folder = Files.createDirectory(Path.of(path).resolveSibling("copies"))
        val writer = DesktopBackups(folder.resolveSibling("state"), folder, recoveryLimits)
        assertEquals(CopyResult.Saved, writer.manual(0, CopyProtection.Plain) { emptyList() })
        val choice = writer.discover().manual.single()
        val databasePath = path
        val destination = object : DesktopDestination(folder) {
            override fun input(path: Path): InputStream {
                rawExecute(databasePath, "INSERT INTO series (id, title) VALUES ('other', 'Concurrent')")
                return super.input(path)
            }
        }
        val fresh = DesktopBackups(folder.resolveSibling("fresh"), destination, recoveryLimits)
        withLibrary(path) { db ->
            assertEquals(RecoveryResult.Occupied, fresh.recover(db, choice, "attempt", null, ImportFixture.at))
            assertEquals("Concurrent", db.backupSnapshot(recoveryLimits.snapshot).single()["title"])
            assertEquals(null, db.recoveryResult(RecoveryAttempt("attempt", Sha256(choice.digest))))
        }
    }

    @Test
    fun aConcurrentCommitOfTheSameAttemptReturnsItsReceipt() = libraryTest { path ->
        val folder = Files.createDirectory(Path.of(path).resolveSibling("copies"))
        val backups = DesktopBackups(folder.resolveSibling("state"), folder, recoveryLimits)
        val series = BackupRow(BackupTable.Series, listOf("book", "Title", null))
        assertEquals(CopyResult.Saved, backups.manual(0, CopyProtection.Plain) { listOf(series) })
        val choice = backups.discover().manual.single()
        val driver = RestoreDriver()
        LibraryDatabase.open(path, driver, PackageFormat.Apk).useThenClose { db ->
            var transactions = 0
            driver.beforeBegin = {
                if (++transactions == 2) {
                    rawExecute(
                        path, "BEGIN IMMEDIATE",
                        "INSERT INTO series (id, title) VALUES ('book', 'Title')",
                        "INSERT INTO recovery_receipt VALUES ('attempt', '${choice.digest}', 0)",
                        "COMMIT",
                    )
                }
            }
            assertEquals(RecoveryResult.Applied, backups.recover(db, choice, "attempt", null, ImportFixture.at))
            assertEquals(listOf(series), db.backupSnapshot(recoveryLimits.snapshot))
        }
    }

    @Test
    fun processDeathOnEitherSideOfCommitLeavesAllOrNothing() {
        for (phase in listOf("before", "after")) libraryTest { path ->
            withLibrary(path) {}
            killChildWhenReady(RecoverLibraryChild::class.java, phase, path)
            withLibrary(path) { db ->
                assertEquals(phase == "before", db.read { it.imports.isFresh() })
                assertEquals(if (phase == "before") null else RecoveryResult.Applied, db.recoveryResult(recoveryAttempt))
                val expected = withLibrary("$path-source") { it.backupSnapshot(recoveryLimits.snapshot) }
                assertEquals(if (phase == "before") emptyList() else expected, db.backupSnapshot(recoveryLimits.snapshot))
            }
            assertEquals(emptyList(), integrityProblems(path))
        }
    }
}

object RecoverLibraryChild {
    @JvmStatic
    fun main(args: Array<String>): Unit = runBlocking {
        val (phase, path) = args
        val rows = withLibrary("$path-source") { db ->
            db.write { it.imports.restoreFresh(ImportFixture.attempt(), ImportFixture.restore(), ImportFixture.at) }
            db.backupSnapshot(recoveryLimits.snapshot)
        }
        val driver = RestoreDriver()
        fun stop(): Nothing {
            println(READY_TO_BE_KILLED)
            System.out.flush()
            awaitKill()
        }
        if (phase == "before") driver.beforeCommit = { stop() } else driver.afterCommit = { stop() }
        LibraryDatabase.open(path, driver, PackageFormat.Apk).useThenClose { db ->
            db.recover(recoveryAttempt, RenkanCopy(manual, rows), recoveryLimits.snapshot, ImportFixture.at)
        }
    }
}
