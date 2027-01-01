package app.renkan.backup

import android.content.Intent
import android.content.Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
import android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION as READ
import android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION as WRITE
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
import java.io.DataInputStream
import java.io.File
import java.nio.file.Files
import java.security.KeyStore
import java.util.Properties
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.uuid.Uuid
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout

private const val EXTERNAL_STORAGE = "com.android.externalstorage.documents"
private const val DAY = 86_400_000L
private const val SECRET = "synthetic"
private const val STAGE_MILLIS = 600_000L

/**
 * Runs [TreeSchedule] with the production [AndroidTreeDocuments], its [AndroidTreeSpace] and [AndroidSecretStore]. The
 * opt-in stages follow docs/capacity/android-scheduled-copies.md.
 */
class ScheduledCopyIntegrationDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val resolver = context.contentResolver
    private val limits = CopyLimits(100_000, 10_000, SnapshotLimits(500, 50_000))

    // A folder limit small enough to reach in one trial. It sets no production limit.
    private val capacity = CopyCapacity(limits, heapBytes = 8_388_608, recoveryBytes = 4_194_304, maxFiles = 5)
    private val memory = ResourceBudget(capacity.heapBytes)

    private fun keyStore() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    private fun report(message: String) {
        Log.i("ScheduledIntegration", message)
        instrumentation.sendStatus(2, Bundle().apply { putString("scheduledIntegration", message) })
    }

    /**
     * Uses only this test's own provider, so it runs in every device suite and leaves nothing behind. That provider can't
     * report free space, so it stands for unsupported storage, and wrapped to claim support for a supported folder whose
     * space is unknown. Each result saves a retry, and the clock moves to it before the next attempt.
     */
    @Test
    fun unsupportedStorageUnknownSpaceMissingKeyAndLostAccessStayDistinct() = runBlocking<Unit> {
        val tree = DocumentsContract.buildTreeDocumentUri("${context.packageName}.picked", "scheduled-space")
        val reference = tree.toString()
        val grants = TestTreePermissions(resolver) { it == tree }
        val namespace = "app.renkan.test.space.${UUID.randomUUID()}."
        val work = Files.createTempDirectory(context.noBackupFilesDir.toPath(), "scheduled-space").toFile()
        val cleanUp = {
            withTrialCleanup(
                releaseWrite = { if (reference in grants.heldWrites()) grants.releaseWrite(reference) },
                releaseRead = {
                    try {
                        if (reference in grants.held()) grants.release(reference)
                    } finally {
                        context.revokeUriPermission(tree, READ or WRITE)
                    }
                },
                removeWork = {
                    try {
                        keyStore().deleteEntry(namespace + SECRET)
                    } finally {
                        check(work.deleteRecursively())
                    }
                },
            ) {}
        }
        cleaningUp(cleanUp, always = true) {
            context.grantUriPermission(context.packageName, tree, READ or WRITE or FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
            val store = AndroidSecretStore(work.resolve("keys"), AndroidBackupKeys(namespace))
            store.save(SECRET, RecoverySecret.generate())
            val journal = TreeJournal(work.resolve("schedule").toPath())
            var now = 0L
            var claimsSupport = false
            val schedule = TreeSchedule(
                TreeAccess(grants, journal, Mutex()) { emptySet() },
                { uri, calls ->
                    val provider = AndroidTreeDocuments(context, uri, calls)
                    if (claimsSupport) object : TreeDocuments by provider { override val supportsCopies = true } else provider
                },
                memory, capacity, { work.usableSpace }, { now },
                // As TreeScheduledBackups reads the secret: a store that fails is temporary, one that answers without it is not.
                {
                    try {
                        store.load(SECRET) ?: throw SecretLost()
                    } catch (_: SecretStoreFailed) {
                        null
                    }
                },
            )
            schedule.confirm(reference, DailyOptions(2, encrypted = true), 0, acknowledged = true)
            withBlockingCalls {
                val provider = AndroidTreeDocuments(context, reference, it)
                assertFalse(provider.supportsCopies)
                assertNull(provider.available())
            }
            database(work.resolve("library.db")) { db ->
                fun assertRecorded(expected: CopyResult) {
                    val status = checkNotNull(journal.read()?.statusOfSchedule())
                    assertEquals(expected, status.result)
                    assertNull(status.lastSuccess)
                    assertFalse(status.unfinished)
                    assertEquals("0", journal.read()?.getProperty("number"))
                }
                suspend fun untilTheSavedRetry() {
                    val due = checkNotNull(schedule.status()).nextDue
                    check(due > now)
                    assertEquals(CopyResult.NotDue, schedule.onForeground(db))
                    now = due
                }
                assertEquals(CopyResult.FolderUnsupported, schedule.onForeground(db))
                assertRecorded(CopyResult.FolderUnsupported)
                claimsSupport = true
                untilTheSavedRetry()
                assertEquals(CopyResult.CapacityUnavailable, schedule.onForeground(db))
                assertRecorded(CopyResult.CapacityUnavailable)
                untilTheSavedRetry()
                keyStore().deleteEntry(namespace + SECRET)
                // Android 11's Keystore answers a failed lookup as it does a missing key, so only later versions can say it is lost.
                val missingKey = if (Build.VERSION.SDK_INT >= 31) CopyResult.KeyLost else CopyResult.KeyUnavailable
                assertEquals(missingKey, schedule.onForeground(db))
                assertRecorded(missingKey)
                untilTheSavedRetry()
                grants.releaseWrite(reference)
                assertEquals(CopyResult.LostAccess, schedule.onForeground(db))
                assertRecorded(CopyResult.LostAccess)
            }
            assertEquals(0L, memory.inUse)
        }
    }

    /** Does nothing without `renkan.scheduledIntegration`. */
    @Test
    fun scheduledCopiesWhenRequested() = runBlocking<Unit> {
        val argument = InstrumentationRegistry.getArguments().getString("renkan.scheduledIntegration")
        val request = scheduledIntegrationRequest(argument) ?: return@runBlocking
        check(Build.VERSION.SDK_INT >= 30)
        val trial = Trial(request.folder)
        withTimeout(STAGE_MILLIS) {
            when (request.stage) {
                IntegrationStage.Fill -> fill(trial)
                IntegrationStage.Resume -> resume(trial)
                IntegrationStage.Abandon -> {
                    trial.cleanUp()
                    report("Released the grant and removed the key and scratch data. The SAF files stay in place.")
                }
            }
        }
    }

    private inner class Trial(folder: String) {
        val folderId = "primary:Documents/$folder"
        val tree = DocumentsContract.buildTreeDocumentUri(EXTERNAL_STORAGE, folderId)
        val reference = tree.toString()
        val grants = TestTreePermissions(resolver) { it == tree }
        val alias = "app.renkan.test.integration.$folder."
        val root = context.noBackupFilesDir.resolve("scheduled-integration").resolve(folder)
        val state = root.resolve("trial.properties")
        val source = root.resolve("source.db")
        var declined = 0

        /** Each call reopens the secret store and the schedule's journal, as a restarted app would. */
        fun schedule(
            folder: IntegrationFolder,
            journal: String = "schedule",
            locked: Boolean = false,
            unknownSpace: Boolean = false,
            now: () -> Long = { 0L },
        ) = TreeSchedule(
            TreeAccess(grants, TreeJournal(root.resolve(journal).toPath()), Mutex()) { emptySet() },
            { uri, calls -> documents(uri, calls, folder, unknownSpace) },
            memory, capacity, { root.usableSpace }, now, (if (locked) emptyStore() else store()).supplier(SECRET),
        )

        fun store() = AndroidSecretStore(root.resolve("keys"), AndroidBackupKeys(alias))

        /** A store that holds nothing, as on a new device. Loading from it creates no key. */
        fun emptyStore() = AndroidSecretStore(root.resolve("empty-keys"), AndroidBackupKeys("${alias}empty."))

        /** The production adapter, restricted to documents this trial created. It never deletes a document. */
        fun documents(uri: String, calls: BlockingCalls, folder: IntegrationFolder, unknownSpace: Boolean = false): TreeDocuments {
            check(uri == reference)
            val provider = AndroidTreeDocuments(context, uri, calls)
            return object : TreeDocuments by provider {
                override fun available() = if (unknownSpace) null else provider.available()
                override fun children(limit: Int) = provider.children(limit).also { folder.checkContents(it.keys) }
                override fun create(name: String) = provider.create(name).also(folder::created)
                override fun input(id: String) = provider.input(folder.requireCreated(id))
                override fun output(id: String) = provider.output(folder.requireCreated(id))

                override fun claimable(id: String): Boolean {
                    folder.requireCreated(id)
                    declined++
                    return false
                }

                override fun createFolder(name: String): String = error("The trial creates no claim folder")
                override fun move(id: String, folder: String): String = error("The trial moves no copy")
                override fun delete(id: String) = error("The trial deletes no document")
            }
        }

        fun cleanUp() = withTrialCleanup(
            releaseWrite = { if (reference in grants.heldWrites()) grants.releaseWrite(reference) },
            releaseRead = { if (reference in grants.held()) grants.release(reference) },
            removeWork = {
                try {
                    keyStore().deleteEntry(alias + SECRET)
                    keyStore().deleteEntry("${alias}empty.$SECRET")
                } finally {
                    check(!root.exists() || root.deleteRecursively())
                }
            },
        ) {}
    }

    private suspend fun fill(trial: Trial) {
        check(!trial.root.exists() && !keyStore().containsAlias(trial.alias + SECRET)) { "Use a new folder, or abandon the earlier trial." }
        check(resolver.persistedUriPermissions.none { it.uri == trial.tree })
        cleaningUp(trial::cleanUp, always = false) {
            check(trial.root.mkdirs())
            val folder = IntegrationFolder()
            val intent = Intent(context, CopyFolderActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val activity = instrumentation.startActivitySync(intent) as CopyFolderActivity
            val id = try {
                instrumentation.runOnMainSync { activity.pick(trial.folderId) }
                withTimeout(120_000) { check(activity.picked.await() == trial.tree) }
                withBlockingCalls { folder.checkContents(AndroidTreeDocuments(context, trial.reference, it).children(capacity.maxFiles).keys) }
                assertEquals(TreeRoom.Available, trial.schedule(folder).folderRoom(trial.reference))
                trial.store().save(SECRET, RecoverySecret.generate())
                trial.schedule(folder).confirm(trial.reference, DailyOptions(2, encrypted = true), 0, acknowledged = true)
            } finally {
                instrumentation.runOnMainSync { activity.finishPicking() }
            }
            withBlockingCalls {
                checkNotNull(AndroidTreeDocuments(context, trial.reference, it).available()) {
                    "The provider reported no free space for the folder. Use a primary storage folder that media storage indexed."
                }
            }
            database(trial.source) { db ->
                populate(db)
                var now = 0L
                val schedule = trial.schedule(folder) { now }
                repeat(2) {
                    assertEquals(CopyResult.Saved, schedule.onForeground(db))
                    now += DAY
                }
                assertEquals(CopyResult.CapacityUnavailable, trial.schedule(folder, unknownSpace = true) { now }.onForeground(db))
                val unknown = checkNotNull(schedule.status())
                assertEquals(CopyResult.CapacityUnavailable, unknown.result)
                assertEquals(DAY, unknown.lastSuccess)
                assertFalse(unknown.unfinished)
                assertEquals(2, folder.documents.size)
                assertEquals(CopyResult.NotDue, schedule.onForeground(db))
                now = unknown.nextDue
                repeat(3) { run ->
                    assertEquals(CopyResult.CleanupIncomplete, schedule.onForeground(db))
                    if (run == 1) {
                        val near = checkNotNull(schedule.retention())
                        assertEquals(TreeRoom.OneLeft, near.room)
                        assertEquals(TreeCleanup.Pending, near.cleanup)
                        assertEquals(now, near.schedule.lastSuccess)
                        assertNull(near.sizeLimit)
                    }
                    now += DAY
                }
                assertEquals(TreeRoom.Blocked, checkNotNull(schedule.retention()).room)
                assertEquals(CopyResult.TooLarge, schedule.onForeground(db))
                val blocked = checkNotNull(schedule.retention())
                assertEquals(TreeRoom.Blocked, blocked.room)
                assertEquals(TreeCleanup.Pending, blocked.cleanup)
                assertEquals(TreeSizeLimit.Folder, blocked.sizeLimit)
                assertEquals(CopyResult.TooLarge, blocked.schedule.result)
                assertEquals(now - DAY, blocked.schedule.lastSuccess)
                assertEquals(capacity.maxFiles, folder.documents.size)
                assertEquals(3, trial.declined)
                val oldest = withBlockingCalls { calls ->
                    val documents = trial.documents(trial.reference, calls, folder)
                    for (document in folder.documents) requireEncrypted(documents, calls, document)
                    documents.children(capacity.maxFiles).getValue(folder.documents.first())
                }
                Properties().apply {
                    setProperty("schedule", id.toString())
                    setProperty("now", now.toString())
                    setProperty("documents", folder.save())
                    setProperty("oldest", oldest)
                    trial.state.outputStream().use { store(it, null) }
                }
                report("Five encrypted copies, cleanup left to the person, folder blocked. Remove $oldest, then resume.")
            }
        }
    }

    private suspend fun resume(trial: Trial) {
        check(trial.state.isFile) { "Run the fill stage first." }
        val state = Properties().apply { trial.state.inputStream().use { load(it) } }
        val folder = IntegrationFolder.load(state.getProperty("documents"))
        check(resolver.persistedUriPermissions.any { it.uri == trial.tree && it.isReadPermission && it.isWritePermission }) {
            "The persisted grant is gone. Abandon this trial."
        }
        val removed = withBlockingCalls {
            folder.oldestRemoved(AndroidTreeDocuments(context, trial.reference, it).children(capacity.maxFiles).keys)
        }
        check(removed) { "Remove ${state.getProperty("oldest")} first." }
        val id = Uuid.parse(state.getProperty("schedule"))
        var now = state.getProperty("now").toLong()
        cleaningUp(trial::cleanUp, always = true) {
            database(trial.source) { db ->
                val schedule = trial.schedule(folder) { now }
                val freed = checkNotNull(schedule.retention())
                assertEquals(id, freed.schedule.id)
                assertEquals(TreeRoom.OneLeft, freed.room)
                assertEquals(TreeCleanup.Pending, freed.cleanup)
                assertEquals(TreeSizeLimit.Folder, freed.sizeLimit)
                assertEquals(now - DAY, freed.schedule.lastSuccess)
                now += DAY
                assertEquals(CopyResult.CleanupIncomplete, schedule.onForeground(db))
                val journal = checkNotNull(TreeJournal(trial.root.resolve("schedule").toPath()).read())
                assertEquals("6", journal.getProperty("number"))
                assertFalse(journal.containsKey("owned.1"))
                val resumed = checkNotNull(schedule.retention())
                assertEquals(id, resumed.schedule.id)
                assertEquals(now, resumed.schedule.lastSuccess)
                assertEquals(TreeRoom.Blocked, resumed.room)
                assertEquals(TreeCleanup.Pending, resumed.cleanup)
                assertNull(resumed.sizeLimit)
                assertEquals(1, trial.declined)
                withBlockingCalls { calls -> requireEncrypted(trial.documents(trial.reference, calls, folder), calls, folder.documents.last()) }

                val locked = trial.schedule(folder, journal = "locked", locked = true).discover(trial.reference)
                assertTrue(locked.scheduled.isEmpty())
                assertEquals(List(capacity.maxFiles) { CopyProblem.Locked }, locked.problems.values.toList())
                assertFalse(keyStore().containsAlias("${trial.alias}empty.$SECRET"))
                val fresh = trial.schedule(folder, journal = "fresh")
                val scan = fresh.discover(trial.reference)
                assertTrue(scan.problems.isEmpty() && scan.manual.isEmpty())
                val copies = scan.scheduled.getValue(id)
                assertEquals(listOf(6L, 5L, 4L, 3L, 2L), copies.map { it.header.run?.number })
                val expected = db.backupSnapshot(limits.snapshot)
                database(trial.root.resolve("target.db")) { target ->
                    assertEquals(RecoveryResult.Applied, fresh.recover(target, copies.first(), "integration"))
                    assertEquals(expected, target.backupSnapshot(limits.snapshot))
                    assertEquals(RecoveryResult.Applied, fresh.recover(target, copies.first(), "integration"))
                }

                val saved = now
                trial.grants.releaseWrite(trial.reference)
                now += DAY
                assertEquals(CopyResult.LostAccess, schedule.onForeground(db))
                val lost = checkNotNull(schedule.retention())
                assertEquals(CopyResult.LostAccess, lost.schedule.result)
                assertEquals(saved, lost.schedule.lastSuccess)
                assertEquals(TreeRoom.Unknown, lost.room)
                assertEquals(TreeCleanup.Unknown, lost.cleanup)
                assertEquals(0L, memory.inUse)
                report("Run 6 resumed schedule $id after manual cleanup; restored ${expected.size} rows; lost access reported.")
            }
        }
    }

    /** Runs [cleanUp] after [block] fails, or always, and keeps the first failure. */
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

    private fun requireEncrypted(documents: TreeDocuments, calls: BlockingCalls, id: String) {
        val file = documents.input(id)
        DataInputStream(file).use { input ->
            calls.run(input::close) { check(input.readLong() == 0x524e4b454e430d0aL && input.readUnsignedByte() == 2) }
        }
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
