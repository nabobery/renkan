package app.renkan.backup

import app.renkan.catalog.PackageFormat
import app.renkan.library.LibraryController
import app.renkan.library.access.ChapterPicker
import app.renkan.library.access.NoGrants
import app.renkan.library.access.PathDocuments
import app.renkan.library.storage.assertReplayed
import app.renkan.library.storage.exportLimits
import app.renkan.library.storage.libraryTest
import app.renkan.library.storage.query
import app.renkan.library.storage.rawExecuteBetweenTransactions
import app.renkan.library.storage.seed
import app.renkan.reader.ResourceBudget
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermission.OWNER_READ
import java.nio.file.attribute.PosixFilePermission.OWNER_WRITE
import java.time.LocalDate
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeout

private const val MIB = 1024L * 1024
private val androidTargets = listOf(ExportTarget.Mihon, ExportTarget.Komikku)
private val testCapacity = ExportCapacity(chapters = 100, heapBytes = MIB, read = exportLimits(), file = BackupLimits())

class DesktopBackupExportsTest {
    private class Desktop(
        databasePath: String,
        capacity: ExportCapacity = testCapacity,
        val memory: ResourceBudget = ResourceBudget(16 * MIB),
        beforePublish: suspend (Path) -> Unit = {},
        tempName: (() -> String)? = null,
    ) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val library = LibraryController(databasePath, PackageFormat.Apk, PathDocuments(), object : ChapterPicker {
            override suspend fun pickArchive() = error("Unexpected archive")
            override suspend fun pickFolder() = error("Unexpected folder")
        }, NoGrants, scope)

        @Volatile var picked: Path? = null

        /** Until it completes, the save dialog stays open. */
        @Volatile var dialog: CompletableDeferred<Unit>? = null
        @Volatile var pickFailure: Exception? = null
        val suggested: MutableList<String> = java.util.Collections.synchronizedList(mutableListOf())
        val dialogsOpened = MutableStateFlow(0)
        val exports = DesktopBackupExports(
            library, memory, scope,
            { name ->
                suggested += name
                dialogsOpened.update { it + 1 }
                pickFailure?.let { throw it }
                dialog?.await()
                picked
            },
            capacity, format = { "at $it" },
            today = { LocalDate.of(2026, 12, 23) }, beforePublish = beforePublish,
            tempName = tempName ?: ::exportTempName,
        )

        suspend fun await(condition: (ExportState) -> Boolean): ExportState = withTimeout(20_000) { exports.state.first(condition) }

        suspend fun ready(): ExportSource.Collection {
            library.state.first { it.loaded && it.categoriesCurrent && it.activity == null }
            exports.findSources()
            return await { it.loaded }.sources.filterIsInstance<ExportSource.Collection>().single()
        }

        /** Clears what an earlier call showed, so that the next result can't be mistaken for it. */
        suspend fun cleared() {
            if (exports.state.value.step == ExportStep.Idle) return
            exports.dismiss()
            await { it.step == ExportStep.Idle }
        }

        suspend fun reviewed(request: ExportRequest): ExportReview {
            cleared()
            exports.review(request)
            val step = await { it.step !is ExportStep.Idle && it.step != ExportStep.Reading }.step
            return assertIs<ExportStep.Reviewed>(step, "$step").review
        }

        suspend fun refused(request: ExportRequest): ExportProblem {
            cleared()
            exports.review(request)
            return assertIs<ExportStep.Refused>(await { it.step is ExportStep.Refused || it.step is ExportStep.Reviewed }.step).problem
        }

        suspend fun saved(to: Path): ExportStep {
            picked = to
            exports.save()
            return await { it.step is ExportStep.Saved || it.step is ExportStep.Refused }.step
        }

        suspend fun close() {
            exports.close()
            library.close()
            scope.cancel()
        }
    }

    private suspend fun decoded(file: Path, app: AndroidBackupApp): ImportSnapshot {
        val result = CompressedBackup().decode(app) { Files.newInputStream(file) }
        val decoded = assertIs<BackupDecoding.Decoded>(result)
        assertEquals(BackupEncoding.VerifiedGzip, decoded.encoding)
        return decoded.snapshot
    }

    /** Runs [body] with a library in a data folder of its own, and an empty folder beside it for files. */
    private fun exportTest(body: suspend (path: String, folder: Path) -> Unit) = libraryTest { root ->
        val base = Path.of(root).parent
        val path = Files.createDirectories(base.resolve("data")).resolve("library.db").toString()
        body(path, Files.createDirectory(base.resolve("out")))
    }

    private fun names(folder: Path) = Files.list(folder).use { files -> files.map { it.fileName.toString() }.sorted().toList() }

    private suspend fun seedLibrary(path: String) = seed(path) {
        category("Reading", 12) { varint(100, 64) }
        source(42, "Sample source")
        series(42, "/manga/one") {
            text(3, "One"); varint(13, 1_700_000_000_000); varint(17, 12); varint(101, 4); varint(103, 2); text(110, "Private note")
            chapter("/manga/one/1", "Chapter 1") { varint(4, 1); varint(5, 1); varint(6, 9); varint(10, 1) }
            chapter("/manga/one/2", "Chapter 2") { varint(6, 3); varint(10, 0) }
        }
        series(42, "/manga/outside") { varint(100, 0); chapter("/manga/outside/1") { varint(5, 1) } }
        generatedSearch(42)
        generatedSearch(42, query = "", filters = "")
        generatedSearch(42, query = "", filters = "[]")
    }

    @Test
    fun bothFormatsRoundTripThroughTheSavedFile() = exportTest { path, folder ->
        seedLibrary(path)
        val desktop = Desktop(path)
        try {
            val collection = desktop.ready()
            assertEquals("at ${collection.firstImported.epochMillis}", collection.firstImported.text)
            assertEquals(ExportSource.Library, desktop.exports.state.value.sources.first())
            for (target in androidTargets) {
                val request = ExportRequest(collection, target, paths = true, searches = true, acknowledged = true)
                val review = desktop.reviewed(request)
                assertEquals(ExportReview(request, 2, 3, 0, if (target.savesSearches) 1 else 0, if (target.savesSearches) 2 else 3, if (target == ExportTarget.Komikku) 2 else 0), review)
                val file = folder.resolve("${target.app}.tachibk")
                assertEquals(ExportStep.Saved(review), desktop.saved(file))
                val app = if (target == ExportTarget.Komikku) AndroidBackupApp.Komikku else AndroidBackupApp.Mihon
                val snapshot = decoded(file, app)
                val book = snapshot.series.single { it.isInLibrary.value }
                assertEquals("42" to "/manga/one", book.key.source.exactText to book.key.key)
                assertEquals("Sample source", snapshot.sources.single().name)
                assertEquals(1_700_000_000_000, book.addedAt.value.raw)
                assertEquals(4, book.chapterFlags.value)
                assertEquals(2, book.viewerFlags)
                assertFalse(book.notes.isWritten)
                assertEquals(listOf("Reading"), snapshot.categories.map { it.name })
                assertEquals(snapshot.categories.map { it.order.value }, book.categoryOrders)
                val first = book.chapters.single { it.key == "/manga/one/1" }
                assertTrue(first.isRead.value && first.isBookmarked.value)
                assertEquals(9, first.lastPage.value.index)
                val second = book.chapters.single { it.key == "/manga/one/2" }
                assertFalse(second.isRead.value || second.isBookmarked.value)
                assertEquals(3, second.lastPage.value.index)
                val outside = snapshot.series.single { !it.isInLibrary.value }
                assertEquals("/manga/outside", outside.key.key)
                assertTrue(outside.chapters.single().isBookmarked.value)
                if (target.savesSearches) {
                    val search = snapshot.savedSearches.single()
                    assertEquals("" to "[]", search.query.value to search.filters.value)
                } else {
                    assertTrue(snapshot.savedSearches.isEmpty())
                }
            }
            assertEquals(listOf("renkan-mihon-2026-12-23.tachibk", "renkan-komikku-2026-12-23.tachibk"), desktop.suggested)
            assertEquals(androidTargets.map { "${it.app}.tachibk" }.sorted(), names(folder))
            assertEquals(0L, desktop.memory.inUse)
        } finally {
            desktop.close()
        }
    }

    @Test
    fun repeatedKomikkuImportsOfTheFileAddNoSavedSearch() = exportTest { path, folder ->
        seedLibrary(path)
        val desktop = Desktop(path)
        val file = folder.resolve("komikku.tachibk")
        try {
            val request = ExportRequest(desktop.ready(), ExportTarget.Komikku, paths = true, searches = true, acknowledged = true)
            desktop.reviewed(request)
            assertIs<ExportStep.Saved>(desktop.saved(file))
        } finally {
            desktop.close()
        }
        val result = assertIs<BackupDecoding.Decoded>(CompressedBackup().decode(AndroidBackupApp.Komikku) { Files.newInputStream(file) })
        assertEquals(listOf(Stated("[]", true)), result.snapshot.savedSearches.map { it.filters })
        val contents = androidContents(result)
        val restored = "$path.restored"
        seed(restored, contents)
        assertReplayed(restored, contents, consenting(Q))
        assertEquals(1, query(restored, "SELECT name FROM imported_saved_search").size)
    }

    @Test
    fun theFacadeRefusesWhatWasNotAgreedTo() = exportTest { path, folder ->
        seedLibrary(path)
        val desktop = Desktop(path)
        try {
            val collection = desktop.ready()
            assertEquals(ExportProblem.NeedsPathAgreement, desktop.refused(ExportRequest(collection, ExportTarget.Mihon, notes = true)))
            assertEquals(ExportProblem.NeedsAcknowledgement, desktop.refused(ExportRequest(collection, ExportTarget.Komikku, paths = true)))
            desktop.picked = folder.resolve("never.tachibk")
            desktop.exports.save()
            assertTrue(names(folder).isEmpty())
            assertTrue(desktop.suggested.isEmpty())

            val plain = ExportRequest(collection, ExportTarget.Komikku, paths = true, acknowledged = true, categories = false)
            desktop.reviewed(plain)
            val withoutChoices = folder.resolve("plain.tachibk")
            assertIs<ExportStep.Saved>(desktop.saved(withoutChoices))
            val snapshot = decoded(withoutChoices, AndroidBackupApp.Komikku)
            assertTrue(snapshot.savedSearches.isEmpty() && snapshot.categories.isEmpty())
            assertTrue(snapshot.series.none { it.notes.isWritten || it.categoryOrders.isNotEmpty() })

            desktop.reviewed(plain.copy(notes = true))
            val withNotes = folder.resolve("notes.tachibk")
            assertIs<ExportStep.Saved>(desktop.saved(withNotes))
            assertEquals("Private note", decoded(withNotes, AndroidBackupApp.Komikku).series.single { it.isInLibrary.value }.notes.value)
        } finally {
            desktop.close()
        }
    }

    @Test
    fun aFailedOrCancelledSaveLeavesNoFileAndKeepsTheEarlierOne() = exportTest { path, folder ->
        seedLibrary(path)
        val destination = Files.writeString(folder.resolve("export.tachibk"), "earlier")
        val staged = CompletableDeferred<Path>()
        val tiny = ExportCapacity(100, MIB, exportLimits(), BackupLimits(maxCompressedBytes = 16))
        for (capacity in listOf(tiny, testCapacity)) {
            val desktop = Desktop(path, capacity, beforePublish = { file ->
                staged.complete(file)
                awaitCancellation()
            })
            try {
                val request = ExportRequest(desktop.ready(), ExportTarget.Mihon, paths = true)
                desktop.reviewed(request)
                if (capacity === tiny) {
                    assertEquals(ExportStep.Refused(ExportProblem.TooLarge), desktop.saved(destination))
                } else {
                    desktop.picked = destination
                    desktop.exports.save()
                    val file = withTimeout(20_000) { staged.await() }
                    assertEquals(folder, file.parent)
                    assertTrue(Files.exists(file))
                    desktop.exports.cancel()
                    desktop.await { it.step == ExportStep.Idle }
                }
                assertEquals(listOf("export.tachibk"), names(folder))
                assertEquals("earlier", Files.readString(destination))
                assertEquals(0L, desktop.memory.inUse)
            } finally {
                desktop.close()
            }
        }
    }

    @Test
    fun cancellingWhileTheDialogIsOpenEndsTheSaveAndAllowsAnother() = exportTest { path, folder ->
        seedLibrary(path)
        val desktop = Desktop(path)
        try {
            val request = ExportRequest(desktop.ready(), ExportTarget.Mihon, paths = true)
            desktop.reviewed(request)
            val open = CompletableDeferred<Unit>()
            desktop.dialog = open
            desktop.picked = folder.resolve("export.tachibk")
            desktop.exports.save()
            withTimeout(20_000) { desktop.dialogsOpened.first { it > 0 } }
            desktop.exports.cancel()
            desktop.await { it.step == ExportStep.Idle }
            open.complete(Unit)
            desktop.exports.save()
            assertTrue(names(folder).isEmpty())
            desktop.dialog = null
            desktop.reviewed(request)
            assertIs<ExportStep.Saved>(desktop.saved(folder.resolve("export.tachibk")))
        } finally {
            desktop.close()
        }
    }

    @Test
    fun aDialogThatFailsEndsTheSaveWithoutWriting() = exportTest { path, folder ->
        seedLibrary(path)
        val desktop = Desktop(path)
        try {
            val request = ExportRequest(desktop.ready(), ExportTarget.Mihon, paths = true)
            desktop.reviewed(request)
            desktop.pickFailure = IllegalStateException("No window")
            desktop.exports.save()
            assertEquals(ExportStep.Refused(ExportProblem.Failed), desktop.await { it.step is ExportStep.Refused }.step)
            assertTrue(names(folder).isEmpty())
            desktop.pickFailure = null
            desktop.reviewed(request)
            assertIs<ExportStep.Saved>(desktop.saved(folder.resolve("export.tachibk")))
        } finally {
            desktop.close()
        }
    }

    @Test
    fun closingDuringASaveRemovesTheStagedFile() = exportTest { path, folder ->
        seedLibrary(path)
        val staged = CompletableDeferred<Path>()
        val desktop = Desktop(path, beforePublish = { staged.complete(it); awaitCancellation() })
        try {
            desktop.reviewed(ExportRequest(desktop.ready(), ExportTarget.Mihon, paths = true))
            desktop.picked = folder.resolve("export.tachibk")
            desktop.exports.save()
            withTimeout(20_000) { staged.await() }
            desktop.exports.close()
            assertTrue(names(folder).isEmpty())
            assertEquals(0L, desktop.memory.inUse)
        } finally {
            desktop.close()
        }
    }

    @Test
    fun aLibraryBeyondTheLimitsOrWithoutMemoryIsRefusedBeforeWriting() = exportTest { path, folder ->
        seedLibrary(path)
        val small = Desktop(path, ExportCapacity(chapters = 2, heapBytes = MIB, read = exportLimits(), file = BackupLimits()))
        try {
            val request = ExportRequest(small.ready(), ExportTarget.Mihon, paths = true)
            assertEquals(ExportProblem.TooLarge, small.refused(request))
            val lease = small.memory.tryReserve(small.memory.capacity)
            try {
                assertEquals(ExportProblem.CapacityUnavailable, small.refused(request))
            } finally {
                lease?.release()
            }
        } finally {
            small.close()
        }
        val desktop = Desktop(path, testCapacity.let { ExportCapacity(it.chapters, it.heapBytes, exportLimits(amplyLimited.copy(maxRows = 1)), it.file) })
        try {
            assertEquals(ExportProblem.TooLarge, desktop.refused(ExportRequest(desktop.ready(), ExportTarget.Mihon, paths = true)))
        } finally {
            desktop.close()
        }
    }

    @Test
    fun aDestinationAmongTheAppsOwnFilesIsRefused() = exportTest { path, folder ->
        seedLibrary(path)
        val data = Path.of(path).parent
        val desktop = Desktop(path)
        try {
            val request = ExportRequest(desktop.ready(), ExportTarget.Mihon, paths = true)
            val inside = Files.createDirectory(data.resolve("inside"))
            val before = names(data)
            for (destination in listOf(Path.of(path), inside.resolve("export.tachibk"), folder.resolve("../data/export.tachibk"))) {
                desktop.reviewed(request)
                assertEquals(ExportStep.Refused(ExportProblem.LostAccess), desktop.saved(destination))
                assertEquals(before, names(data))
                assertTrue(names(inside).isEmpty())
            }
            assertEquals(2, desktop.reviewed(request).titles)
        } finally {
            desktop.close()
        }
    }

    @Test
    fun aChangeAfterTheReviewIsRefusedWithoutWriting() = exportTest { path, folder ->
        seedLibrary(path)
        val desktop = Desktop(path)
        try {
            val review = desktop.reviewed(ExportRequest(desktop.ready(), ExportTarget.Mihon, paths = true))
            desktop.library.rawExecuteBetweenTransactions(path, "DELETE FROM chapter_bookmark")
            assertEquals(ExportStep.Refused(ExportProblem.Changed), desktop.saved(folder.resolve("export.tachibk")))
            assertTrue(names(folder).isEmpty())
            assertNull(desktop.exports.state.value.step.let { it as? ExportStep.Reviewed })
            assertEquals(2, review.titles)
        } finally {
            desktop.close()
        }
    }

    @Test
    fun anExistingFileOfAnotherKindIsNeverReplaced() = exportTest { path, folder ->
        seedLibrary(path)
        val chapter = Files.writeString(folder.resolve("chapter.cbz"), "pages")
        val later = folder.resolve("later.cbz")
        val arrives = AtomicBoolean()
        val desktop = Desktop(path, beforePublish = { if (arrives.get()) Files.writeString(later, "later pages") })
        try {
            val request = ExportRequest(desktop.ready(), ExportTarget.Mihon, paths = true)
            desktop.reviewed(request)
            assertEquals(ExportStep.Refused(ExportProblem.NotABackup), desktop.saved(chapter))
            assertEquals("pages", Files.readString(chapter))
            val link = folder.resolve("link.tachibk")
            val linked = try {
                Files.createSymbolicLink(link, chapter)
                true
            } catch (_: UnsupportedOperationException) {
                false
            } catch (_: FileSystemException) {
                false
            }
            if (linked) {
                desktop.reviewed(request)
                assertEquals(ExportStep.Refused(ExportProblem.NotABackup), desktop.saved(link))
                assertTrue(Files.isSymbolicLink(link))
                assertEquals("pages", Files.readString(chapter))
                Files.delete(link)
            }
            // The name is checked again just before the move, after the file was written and checked.
            arrives.set(true)
            desktop.reviewed(request)
            assertEquals(ExportStep.Refused(ExportProblem.NotABackup), desktop.saved(later))
            assertEquals("later pages", Files.readString(later))
            assertEquals(listOf("chapter.cbz", "later.cbz"), names(folder))
            assertEquals(0L, desktop.memory.inUse)
        } finally {
            desktop.close()
        }
    }

    @Test
    fun anEarlierBackupIsReplacedAndANewNameOfAnyKindIsCreated() = exportTest { path, folder ->
        seedLibrary(path)
        val earlier = Files.writeString(folder.resolve("EARLIER.TACHIBK"), "earlier")
        val desktop = Desktop(path)
        try {
            val request = ExportRequest(desktop.ready(), ExportTarget.Mihon, paths = true)
            desktop.reviewed(request)
            assertIs<ExportStep.Saved>(desktop.saved(earlier))
            assertEquals(2, decoded(earlier, AndroidBackupApp.Mihon).series.size)
            desktop.reviewed(request)
            val fresh = folder.resolve("fresh.cbz")
            assertIs<ExportStep.Saved>(desktop.saved(fresh))
            assertEquals(2, decoded(fresh, AndroidBackupApp.Mihon).series.size)
            assertEquals(listOf("EARLIER.TACHIBK", "fresh.cbz"), names(folder))
        } finally {
            desktop.close()
        }
    }

    @Test
    fun theFileIsCheckedPrivatelyAndOnlyAFinishedCopyReachesTheFolder() = exportTest { path, folder ->
        seedLibrary(path)
        val staging = Path.of(path).parent.resolve("export-staging")
        class Seen(val temp: Path, val folder: List<String>, val staging: List<String>, val snapshot: ImportSnapshot)
        val seen = CompletableDeferred<Seen>()
        val desktop = Desktop(path, beforePublish = { temp ->
            seen.complete(Seen(temp, names(folder), if (Files.isDirectory(staging)) names(staging) else emptyList(), decoded(temp, AndroidBackupApp.Mihon)))
            awaitCancellation()
        })
        try {
            desktop.reviewed(ExportRequest(desktop.ready(), ExportTarget.Mihon, paths = true))
            desktop.picked = folder.resolve("export.tachibk")
            desktop.exports.save()
            val at = withTimeout(20_000) { seen.await() }
            assertEquals(folder, at.temp.parent)
            val name = at.temp.fileName.toString()
            assertTrue(name.startsWith("."), name)
            assertEquals(listOf(name), at.folder)
            assertEquals(1, at.staging.count { it.endsWith(".part") }, "${at.staging}")
            assertEquals(2, at.snapshot.series.size)
            if (Files.getFileAttributeView(folder, PosixFileAttributeView::class.java) != null) {
                assertEquals(setOf(OWNER_READ, OWNER_WRITE), Files.getPosixFilePermissions(at.temp, NOFOLLOW_LINKS))
            }
            desktop.exports.cancel()
            desktop.await { it.step == ExportStep.Idle }
            assertTrue(names(folder).isEmpty())
            assertTrue(names(staging).isEmpty())
            assertEquals(0L, desktop.memory.inUse)
        } finally {
            desktop.close()
        }
    }

    @Test
    fun aMovedFileIsSavedEvenWhenItsStagedCopyCannotBeDeleted() = exportTest { path, folder ->
        seedLibrary(path)
        val staging = Path.of(path).parent.resolve("export-staging")
        val blocked = AtomicReference<Path>()
        val desktop = Desktop(path, beforePublish = { blocked.set(blockStagedDeletion(staging)) })
        try {
            val review = desktop.reviewed(ExportRequest(desktop.ready(), ExportTarget.Mihon, paths = true))
            val chosen = Files.writeString(folder.resolve("export.tachibk"), "earlier")
            assertEquals(ExportStep.Saved(review), desktop.saved(chosen))
            assertNotNull(blocked.get())
            assertEquals(2, decoded(chosen, AndroidBackupApp.Mihon).series.size)
            assertEquals(listOf("export.tachibk"), names(folder))
            assertEquals(0L, desktop.memory.inUse)
        } finally {
            desktop.close()
            blocked.get()?.let(::unblock)
        }
    }

    @Test
    fun cancellingJustBeforeTheMoveLeavesTheEarlierFile() = exportTest { path, folder ->
        seedLibrary(path)
        val destination = Files.writeString(folder.resolve("export.tachibk"), "earlier")
        lateinit var desktop: Desktop
        desktop = Desktop(path, beforePublish = { desktop.exports.cancel() })
        try {
            desktop.reviewed(ExportRequest(desktop.ready(), ExportTarget.Mihon, paths = true))
            desktop.picked = destination
            desktop.exports.save()
            val step = desktop.await { it.step is ExportStep.Saved || it.step is ExportStep.Refused || it.step == ExportStep.Idle }.step
            assertEquals(ExportStep.Idle, step)
            assertEquals("earlier", Files.readString(destination))
            assertEquals(listOf("export.tachibk"), names(folder))
            assertEquals(0L, desktop.memory.inUse)
        } finally {
            desktop.close()
        }
    }

    @Test
    fun aLinkWhereTheTemporaryFileGoesIsNotFollowed() = exportTest { path, folder ->
        seedLibrary(path)
        val victim = Files.writeString(folder.resolve("victim.txt"), "victim")
        val temp = folder.resolve(".fixed.part")
        try {
            Files.createSymbolicLink(temp, victim)
        } catch (_: UnsupportedOperationException) {
            return@exportTest
        } catch (_: FileSystemException) {
            return@exportTest
        }
        val desktop = Desktop(path, tempName = { temp.fileName.toString() })
        try {
            desktop.reviewed(ExportRequest(desktop.ready(), ExportTarget.Mihon, paths = true))
            assertEquals(ExportStep.Refused(ExportProblem.Failed), desktop.saved(folder.resolve("export.tachibk")))
            assertEquals("victim", Files.readString(victim))
            assertTrue(Files.isSymbolicLink(temp))
            assertEquals(listOf(".fixed.part", "victim.txt"), names(folder))
        } finally {
            desktop.close()
        }
    }
}

/** Puts a folder that is not empty in place of the one staged file in [staging], so deleting it fails. Returns its content. */
internal fun blockStagedDeletion(staging: Path): Path {
    val staged = Files.list(staging).use { it.toList() }.single()
    Files.delete(staged)
    return Files.createFile(Files.createDirectory(staged).resolve("marker"))
}

internal fun unblock(marker: Path) {
    Files.delete(marker)
    Files.delete(marker.parent)
}
