package app.renkan.library.access

import app.renkan.catalog.PackageFormat
import app.renkan.library.Agreement
import app.renkan.library.LibraryActivity
import app.renkan.library.LibraryController
import app.renkan.library.LibraryState
import app.renkan.library.LocalLibrary
import app.renkan.library.index.ChapterIndex
import app.renkan.library.index.ChapterIndexLimits
import app.renkan.library.index.LocalChapterIndexer
import app.renkan.library.index.TestImages.png
import app.renkan.library.index.TestZip
import app.renkan.library.storage.ImportFixture
import app.renkan.library.storage.ImportOutcome
import app.renkan.library.storage.ImportRecord
import app.renkan.library.storage.withLibrary
import app.renkan.reader.DesktopPageImaging
import app.renkan.reader.PageReading
import app.renkan.reader.ReaderLimits
import app.renkan.reader.ReaderResources
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable
import java.net.URI
import java.nio.file.AccessDeniedException
import java.nio.file.FileSystemException
import java.nio.file.FileSystems
import java.nio.file.NoSuchFileException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermissions
import java.text.Normalizer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Assume.assumeTrue

/** A file or folder dropped on the desktop window is added exactly as choosing it in the picker adds it. */
class ChapterDropsTest {

    private val root: Path = Files.createTempDirectory("renkan-drops").toRealPath()
    private val files: Path = Files.createDirectories(root.resolve("files"))
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @AfterTest
    fun cleanUp() {
        scope.cancel()
        root.toFile().walkBottomUp().forEach { it.setReadable(true); it.setExecutable(true) }
        root.toFile().deleteRecursively()
    }

    /** Answers picks with the paths it was given, the way the desktop dialogs describe what was chosen. */
    private class ScriptedDialogs : ChapterPicker {
        val answers = ArrayDeque<Path>()
        var asked = 0

        /** When set, a dialog signals [shown] and stays open until [hold] completes. */
        var hold: CompletableDeferred<Unit>? = null
        val shown = CompletableDeferred<Unit>()

        override suspend fun pickArchive(): LocalDocument? = pick()

        override suspend fun pickFolder(): LocalDocument? = pick()

        private suspend fun pick(): LocalDocument? {
            asked++
            shown.complete(Unit)
            hold?.await()
            return answers.removeFirstOrNull()?.let(PathDocuments::describe)
        }
    }

    /** Reads through [PathDocuments], but each index waits at [gate] after signalling [entered]. */
    private class GatedDocuments : LocalDocuments by PathDocuments() {
        val entered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        private val delegate = PathDocuments()

        override suspend fun index(document: LocalDocument, indexer: LocalChapterIndexer): ChapterIndex {
            entered.complete(Unit)
            gate.await()
            return delegate.index(document, indexer)
        }
    }

    private inner class Side(
        name: String,
        indexer: LocalChapterIndexer,
        documents: LocalDocuments = PathDocuments(),
        reading: PageReading? = null,
        multipleReaders: Boolean = false,
        describe: (Path) -> LocalDocument = PathDocuments::describe,
        lookupTimeout: Duration = Duration.INFINITE,
        lookups: java.util.concurrent.Executor = PATH_LOOKUPS.asExecutor(),
    ) {
        val dialogs = ScriptedDialogs()
        val picker = DropPicker(dialogs, describe, lookupTimeout, lookups)
        val databasePath = root.resolve("$name.db").toString()
        val library = LibraryController(databasePath, PackageFormat.Jar, documents, picker, NoGrants, scope, indexer, afterCommit = {}, reading = reading, multipleReaders = multipleReaders)
        val drops = ChapterDrops(library, picker, scope)

        /** An offer of [path] that only an adding action may take, as a drop makes it. */
        fun offer(path: Path, isFolder: Boolean) =
            picker.offer(path, isFolder) { library.state.value.activity == LibraryActivity.Adding }

        suspend fun boundTo(path: Path): Boolean =
            library.openDatabase().read { it.localFileBinding(path.toRealPath().toString()) } != null

        suspend fun idle(): LibraryState = library.state.first { it.loaded && it.activity == null && !it.savingEditionChange && !it.savingImport }

        suspend fun pick(path: Path, folder: Boolean): Outcome {
            idle()
            dialogs.answers.addLast(path)
            if (folder) library.addFolder() else library.addFile()
            library.state.first { it.activity != null || dialogs.answers.isEmpty() }
            return Outcome(idle())
        }

        suspend fun drop(path: Path): Outcome {
            idle()
            val asked = dialogs.asked
            assertTrue(drops.drop(listOf(path)), "The drop of $path was refused: ${drops.state.value.refusal}")
            drops.state.first { !it.importing }
            assertNull(drops.state.value.refusal)
            assertEquals(asked, dialogs.asked, "A drop showed the picker.")
            return Outcome(idle())
        }

        /** Drops [paths] and returns the refusal shown, after checking nothing was added and no dialog was shown. */
        suspend fun refused(paths: List<Path>): String {
            idle()
            val before = Outcome(library.state.value)
            drops.drop(paths)
            val refusal = drops.state.first { !it.importing && it.refusal != null }.refusal!!
            assertEquals(before.editions, Outcome(idle()).editions)
            assertEquals(0, dialogs.asked)
            return refusal
        }

        fun close() = runBlocking { library.close() }
    }

    /** What a person sees after adding: the notice and every edition with its chapters and their page counts. */
    private data class Outcome(val notice: String?, val editions: List<Pair<String, List<Pair<String, Int>>>>) {
        constructor(state: LibraryState) : this(
            state.notice,
            state.editions.map { edition -> edition.seriesTitle to edition.chapters.map { it.title to it.pageCount } }.sortedBy { it.first },
        )
    }

    private fun sides(indexer: LocalChapterIndexer = LocalChapterIndexer(), test: suspend (picked: Side, dropped: Side) -> Unit) {
        val picked = Side("picked", indexer)
        val dropped = Side("dropped", indexer)
        try {
            runBlocking { withTimeout(20_000) { test(picked, dropped) } }
        } finally {
            picked.close()
            dropped.close()
        }
    }

    private fun one(
        test: suspend (Side) -> Unit,
        documents: LocalDocuments = PathDocuments(),
        reading: PageReading? = null,
        multipleReaders: Boolean = false,
        describe: (Path) -> LocalDocument = PathDocuments::describe,
        lookupTimeout: Duration = Duration.INFINITE,
        lookups: java.util.concurrent.Executor = PATH_LOOKUPS.asExecutor(),
    ) {
        val side = Side("library", LocalChapterIndexer(), documents, reading, multipleReaders, describe, lookupTimeout, lookups)
        try {
            runBlocking { withTimeout(20_000) { test(side) } }
        } finally {
            side.close()
        }
    }

    /** Adds [path] by the picker on one side and by a drop on the other, and checks both show the same. */
    private suspend fun assertSameAsPicker(picked: Side, dropped: Side, path: Path, folder: Boolean): Outcome {
        val chosen = picked.pick(path, folder)
        assertEquals(chosen, dropped.drop(path))
        return chosen
    }

    private fun archive(relative: String, vararg labels: String): Path {
        val file = files.resolve(relative)
        Files.createDirectories(file.parent)
        val entries = labels.mapIndexed { index, label -> TestZip.Entry("${index + 1}.png", png(800, 1200, label), TestZip.DEFLATED) }
        Files.write(file, TestZip.archive(entries))
        return file
    }

    private fun assumePosix() =
        assumeTrue("This test needs POSIX links, permissions and named pipes.", "posix" in FileSystems.getDefault().supportedFileAttributeViews())

    private fun folder(relative: String, vararg labels: String): Path {
        val folder = Files.createDirectories(files.resolve(relative))
        labels.forEachIndexed { index, label -> Files.write(folder.resolve("${index + 1}.png"), png(800, 1200, label)) }
        return folder
    }

    @Test
    fun aDroppedArchiveIsAddedAsThePickerAddsIt() = sides { picked, dropped ->
        val file = archive("Series One.cbz", "a", "b")
        val outcome = assertSameAsPicker(picked, dropped, file, folder = false)
        assertEquals(listOf("Series One" to listOf("Series One" to 2)), outcome.editions)
    }

    @Test
    fun aDroppedFolderIsAddedAsThePickerAddsIt() = sides { picked, dropped ->
        val series = files.resolve("Series")
        archive("Series/Chapter 1.cbz", "a")
        folder("Series/Chapter 2", "b", "c")
        val outcome = assertSameAsPicker(picked, dropped, series, folder = true)
        assertEquals(1, outcome.editions.size)
        assertEquals(2, outcome.editions.single().second.size)
    }

    @Test
    fun aZipWithAnyCaseOfItsExtensionIsAccepted() = sides { picked, dropped ->
        assertSameAsPicker(picked, dropped, archive("Upper.ZIP", "a"), folder = false)
    }

    @Test
    fun aFileDroppedAgainAfterItMovedIsTreatedAsThePickerTreatsIt() = sides { picked, dropped ->
        val first = archive("Before/Moved.cbz", "a")
        assertSameAsPicker(picked, dropped, first, folder = false)
        val moved = Files.createDirectories(files.resolve("After")).resolve("Moved.cbz")
        Files.move(first, moved)
        assertSameAsPicker(picked, dropped, moved, folder = false)
    }

    @Test
    fun theSameNameInTwoPlacesIsTreatedAsThePickerTreatsIt() = sides { picked, dropped ->
        assertSameAsPicker(picked, dropped, archive("One/Same.cbz", "a"), folder = false)
        assertSameAsPicker(picked, dropped, archive("Two/Same.cbz", "b"), folder = false)
    }

    @Test
    fun aMalformedZipShowsWhatThePickerShows() = sides { picked, dropped ->
        val file = files.resolve("Broken.cbz")
        Files.write(file, "not a zip".toByteArray())
        val outcome = assertSameAsPicker(picked, dropped, file, folder = false)
        assertTrue(outcome.editions.isEmpty())
    }

    @Test
    fun anOversizeEntryShowsWhatThePickerShows() = sides(LocalChapterIndexer(ChapterIndexLimits(maxEntryBytes = 16))) { picked, dropped ->
        assertSameAsPicker(picked, dropped, archive("Oversize.cbz", "a"), folder = false)
    }

    @Test
    fun aLinkIsFollowedToWhatItLeadsToAsThePickerFollowsIt() = sides { picked, dropped ->
        assumePosix()
        val target = archive("Target.cbz", "a")
        val link = Files.createSymbolicLink(files.resolve("Link.cbz"), target)
        val outcome = assertSameAsPicker(picked, dropped, link, folder = false)
        assertEquals(listOf("Target"), outcome.editions.map { it.first })
        val folderTarget = folder("Pages", "b")
        assertSameAsPicker(picked, dropped, Files.createSymbolicLink(files.resolve("Folder link"), folderTarget), folder = true)
    }

    @Test
    fun anUnreadableFileShowsWhatThePickerShows() = sides { picked, dropped ->
        assumePosix()
        val file = archive("Locked.cbz", "a")
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("---------"))
        val outcome = assertSameAsPicker(picked, dropped, file, folder = false)
        assertTrue(outcome.editions.isEmpty())
    }

    @Test
    fun unusualNamesAreAddedAsThePickerAddsThem() = sides { picked, dropped ->
        val composed = Normalizer.normalize("Café", Normalizer.Form.NFC)
        val decomposed = Normalizer.normalize("Résumé", Normalizer.Form.NFD)
        val long = "Nested ".repeat(20).trim()
        val names = listOf(
            "With spaces in it.cbz",
            "Emoji 📚✨.cbz",
            "$composed.cbz",
            "$decomposed.cbz",
            "$long/$long/$long/Deep chapter.cbz",
        )
        names.forEachIndexed { index, name -> assertSameAsPicker(picked, dropped, archive(name, "page $index"), folder = false) }
    }

    @Test
    fun aNameDifferingOnlyInCaseIsTreatedAsThePickerTreatsIt() = sides { picked, dropped ->
        archive("Case.cbz", "a")
        val other = files.resolve("CASE.cbz")
        if (!Files.exists(other)) archive("CASE.cbz", "b")
        assertSameAsPicker(picked, dropped, files.resolve("Case.cbz"), folder = false)
        assertSameAsPicker(picked, dropped, other, folder = false)
    }

    @Test
    fun moreThanOneItemIsRefused() = one({ side ->
        val refusal = side.refused(listOf(archive("One.cbz", "a"), archive("Two.cbz", "b")))
        assertEquals("Drop one file or folder at a time.", refusal)
    })

    @Test
    fun nothingDroppedIsRefused() = one({ side ->
        assertEquals("Drop one file or folder at a time.", side.refused(emptyList()))
    })

    @Test
    fun aFileOfAnotherFormatIsRefused() = one({ side ->
        val notes = files.resolve("notes.txt")
        Files.writeString(notes, "hello")
        assertEquals("“notes.txt” isn't a CBZ or ZIP file or a folder.", side.refused(listOf(notes)))
        val shortcut = files.resolve("Chapter.cbz.lnk")
        Files.writeString(shortcut, "shortcut")
        assertEquals("“Chapter.cbz.lnk” isn't a CBZ or ZIP file or a folder.", side.refused(listOf(shortcut)))
    })

    @Test
    fun aSpecialFileIsRefused() = one({ side ->
        assumePosix()
        val pipe = files.resolve("pipe.cbz")
        check(ProcessBuilder("mkfifo", pipe.toString()).inheritIO().start().waitFor() == 0) { "mkfifo failed" }
        assertEquals("“pipe.cbz” isn't a CBZ or ZIP file or a folder.", side.refused(listOf(pipe)))
    })

    @Test
    fun aLinkToAFileOfAnotherFormatIsRefused() = one({ side ->
        assumePosix()
        val notes = files.resolve("notes.txt")
        Files.writeString(notes, "hello")
        val link = Files.createSymbolicLink(files.resolve("notes link"), notes)
        assertEquals("“notes link” isn't a CBZ or ZIP file or a folder.", side.refused(listOf(link)))
    })

    @Test
    fun aMissingFileIsRefused() = one({ side ->
        assertEquals("“Gone.cbz” can't be found.", side.refused(listOf(files.resolve("Gone.cbz"))))
    })

    @Test
    fun aDropWhileAnImportRunsIsRefused() {
        val documents = GatedDocuments()
        one({ side ->
            val first = archive("First.cbz", "a")
            val second = archive("Second.cbz", "b")
            assertTrue(side.drops.drop(listOf(first)))
            documents.entered.await()
            assertFalse(side.drops.drop(listOf(first)))
            assertEquals(BUSY, side.drops.state.value.refusal)
            assertFalse(side.drops.drop(listOf(second)))
            documents.gate.complete(Unit)
            side.drops.state.first { !it.importing }
            val end = side.idle()
            assertEquals(listOf("First"), end.editions.map { it.seriesTitle })
            assertEquals(0, side.dialogs.asked)
        }, documents)
    }

    @Test
    fun aDropWhileAPickedImportRunsIsRefused() {
        val documents = GatedDocuments()
        one({ side ->
            side.dialogs.answers.addLast(archive("Picked.cbz", "a"))
            side.library.addFile()
            documents.entered.await()
            assertEquals(LibraryActivity.Adding, side.library.state.value.activity)
            assertFalse(side.drops.drop(listOf(archive("Dropped.cbz", "b"))))
            assertEquals(BUSY, side.drops.state.value.refusal)
            documents.gate.complete(Unit)
            val end = side.idle()
            assertEquals(listOf("Picked"), end.editions.map { it.seriesTitle })
        }, documents)
    }

    @Test
    fun theNextPickAfterADropShowsTheDialogAgain() = one({ side ->
        side.drop(archive("Dropped.cbz", "a"))
        val picked = side.pick(archive("Picked.cbz", "b"), folder = false)
        assertEquals(1, side.dialogs.asked)
        assertEquals(listOf("Dropped", "Picked"), picked.editions.map { it.first })
    })

    @Test
    fun aDismissedRefusalIsNoLongerShown() = one({ side ->
        side.refused(emptyList())
        side.drops.dismiss()
        assertNull(side.drops.state.value.refusal)
    })

    @Test
    fun aRelinkWhileADropWaitsOpensItsOwnDialogAndLeavesTheDrop() = one({ side ->
        side.drop(archive("Bound.cbz", "a"))
        val chapter = side.idle().editions.single().chapters.single()
        // The same pages, so a relink that took the dropped file would bind it without asking.
        val dropped = archive("Dropped.cbz", "a")
        val chosen = archive("Chosen.cbz", "a")
        val offer = side.offer(dropped, isFolder = false)
        side.dialogs.answers.addLast(chosen)
        side.library.relink(chapter.id)
        val end = side.idle()
        assertEquals(1, side.dialogs.asked)
        assertEquals("Relinked “Bound”.", end.notice)
        assertTrue(side.boundTo(chosen))
        assertFalse(side.boundTo(dropped))
        assertTrue(side.picker.withdraw(offer), "The relink took the dropped file.")
    })

    @Test
    fun aLinkWhileADropWaitsOpensItsOwnDialogAndLeavesTheDrop() {
        runBlocking { seedBackupTitle(root.resolve("library.db").toString()) }
        linkWhileADropWaits()
    }

    private fun linkWhileADropWaits() = one({ side ->
        val chapter = side.idle().editions.single { it.seriesTitle == "Member title" }.chapters.first()
        val dropped = archive("Dropped.cbz", "a")
        val chosen = archive("Chosen.cbz", "b")
        val offer = side.offer(dropped, isFolder = false)
        side.dialogs.answers.addLast(chosen)
        side.library.linkFile(chapter, hiddenCategory = null, side.library.state.value.listingVersion, Agreement())
        side.idle()
        assertEquals(1, side.dialogs.asked)
        assertTrue(side.boundTo(chosen))
        assertFalse(side.boundTo(dropped))
        assertTrue(side.picker.withdraw(offer), "The link took the dropped file.")
    })

    @Test
    fun aDropWhoseActionLosesToARelinkIsRefusedAndLeavesTheRelinkItsDialog() = one({ side ->
        side.drop(archive("Bound.cbz", "a"))
        val chapter = side.idle().editions.single().chapters.single()
        val dropped = archive("Dropped.cbz", "a")
        val chosen = archive("Chosen.cbz", "a")
        side.dialogs.answers.addLast(chosen)
        // A relink is admitted after the drop offered its file and before the drop's own action starts.
        val racing = object : LocalLibrary by side.library {
            override fun addFile() {
                side.library.relink(chapter.id)
                side.library.addFile()
            }
        }
        val drops = ChapterDrops(racing, side.picker, scope)
        assertTrue(drops.drop(listOf(dropped)))
        drops.state.first { !it.importing }
        side.idle()
        assertEquals(BUSY, drops.state.value.refusal)
        assertEquals(1, side.dialogs.asked)
        assertTrue(side.boundTo(chosen))
        assertFalse(side.boundTo(dropped))
    })

    @Test
    fun aDroppedFileReplacedByAFolderBeforeItIsPickedAddsNothing() = one({ side ->
        val dropped = archive("Swapped.cbz", "a")
        val replacing = object : LocalLibrary by side.library {
            override fun addFile() {
                Files.delete(dropped)
                Files.createDirectories(dropped)
                Files.write(dropped.resolve("1.png"), png(800, 1200, "b"))
                side.library.addFile()
            }
        }
        val drops = ChapterDrops(replacing, side.picker, scope)
        assertTrue(drops.drop(listOf(dropped)))
        val shown = drops.state.first { !it.importing }
        assertEquals("“Swapped.cbz” changed before it could be added. Drop it again.", shown.refusal)
        val end = side.idle()
        assertNull(end.notice, "The library showed a general failure beside the drop's refusal.")
        assertTrue(end.editions.isEmpty())
        assertEquals(0, side.dialogs.asked)
        assertFalse(side.boundTo(dropped))
    })

    @Test
    fun aDropWhileAChapterIsOpenIsRefused() {
        val reading = PageReading(ReaderResources(ReaderLimits.Desktop, ArchiveStaging(root.resolve("pages"), Long.MAX_VALUE)), DesktopPageImaging())
        one({ side ->
            side.drop(archive("Open.cbz", "a"))
            side.library.openChapter(side.idle().editions.single().chapters.single().id)
            side.library.reader.first { it != null }
            assertFalse(side.drops.drop(listOf(archive("Other.cbz", "b"))))
            assertEquals("Close the chapter to add files.", side.drops.state.value.refusal)
            side.library.closeChapter()
            side.library.reader.first { it == null }
            assertEquals(listOf("Open"), side.idle().editions.map { it.seriesTitle })
        }, reading = reading)
    }

    @Test
    fun aDropWhileAChapterIsOpenInItsOwnWindowIsAddedBesideIt() {
        val reading = PageReading(ReaderResources(ReaderLimits.Desktop, ArchiveStaging(root.resolve("pages"), Long.MAX_VALUE)), DesktopPageImaging())
        one({ side ->
            side.drop(archive("Open.cbz", "a"))
            side.library.openChapter(side.idle().editions.single().chapters.single().id)
            val reader = side.library.readers.first { it.isNotEmpty() }.single()
            assertEquals(listOf("Open", "Other"), side.drop(archive("Other.cbz", "b")).editions.map { it.first })
            assertEquals(listOf(reader), side.library.readers.value)
        }, reading = reading, multipleReaders = true)
    }

    /** A title from a backup, in the library, whose two chapters have no pages yet. */
    private suspend fun seedBackupTitle(databasePath: String) {
        val member = ImportFixture.title(
            "/member", added = true,
            chapters = listOf(ImportFixture.chapter("/m1"), ImportFixture.chapter("/m2")),
        ).copy(shownTitle = "Member title")
        val counts = mapOf(ImportRecord.Title to 1, ImportRecord.Chapter to 2).mapValues { mapOf(ImportOutcome.Stored to it.value) }
        withLibrary(databasePath) { db ->
            db.write { it.imports.restoreFresh(ImportFixture.attempt(), ImportFixture.restore(listOf(member), counts, categories = emptyList()), ImportFixture.at) }
        }
    }

    /**
     * Drops whose check of what was dropped signals [checking] and waits at [checked]. [addAsked]
     * completes once a drop's request to add a file returned, so the library has admitted or refused it.
     */
    private class GatedChecks(side: Side, scope: CoroutineScope) {
        val checking = CompletableDeferred<Unit>()
        val checked = CompletableDeferred<Unit>()
        val addAsked = CompletableDeferred<Unit>()
        private val library = object : LocalLibrary by side.library {
            override fun addFile() {
                side.library.addFile()
                addAsked.complete(Unit)
            }
        }
        val drops = ChapterDrops(library, side.picker, scope, { path ->
            checking.complete(Unit)
            runBlocking { checked.await() }
            Files.readAttributes(path, BasicFileAttributes::class.java)
        })
    }

    @Test
    fun aDropWhoseActionLosesToAFolderAddIsRefused() = one({ side ->
        val gated = GatedChecks(side, scope)
        val dialog = CompletableDeferred<Unit>()
        // Released however the test ends, so no lookup or dialog stays blocked behind it.
        try {
            val dropped = archive("A.cbz", "a")
            assertTrue(gated.drops.drop(listOf(dropped)))
            gated.checking.await()
            // A person adds a folder while the drop is still being checked, and its dialog stays open.
            side.dialogs.hold = dialog
            side.dialogs.answers.addLast(folder("Pages", "b"))
            side.library.addFolder()
            side.dialogs.shown.await()
            gated.checked.complete(Unit)
            // The folder's dialog stays open until the drop has asked for its own add, so that add finds the folder's running.
            gated.addAsked.await()
            dialog.complete(Unit)
            gated.drops.state.first { !it.importing }
            val end = side.idle()
            assertEquals(BUSY, gated.drops.state.value.refusal)
            assertEquals(listOf("Pages"), end.editions.map { it.seriesTitle })
            assertFalse(side.boundTo(dropped))
        } finally {
            gated.checked.complete(Unit)
            dialog.complete(Unit)
        }
    })

    @Test
    fun aLateRefusalOfAnEarlierDropLeavesTheLaterRefusalShown() = one({ side ->
        val gated = GatedChecks(side, scope)
        try {
            val notes = files.resolve("notes.txt")
            Files.writeString(notes, "hello")
            assertTrue(gated.drops.drop(listOf(notes)))
            gated.checking.await()
            assertFalse(gated.drops.drop(listOf(archive("chapter.cbz", "a"))))
            assertEquals(BUSY, gated.drops.state.value.refusal)
            gated.checked.complete(Unit)
            gated.drops.state.first { !it.importing }
            assertEquals(BUSY, gated.drops.state.value.refusal)
            assertTrue(side.idle().editions.isEmpty())
        } finally {
            gated.checked.complete(Unit)
        }
    })

    /** Lookups of what was dropped that block until [released], as a share that stopped answering does. */
    private class StalledLookups {
        val released = CountDownLatch(1)
        val threads = java.util.concurrent.CopyOnWriteArrayList<Thread>()
        val started = CompletableDeferred<Unit>()

        fun <T> stall(): T {
            threads += Thread.currentThread()
            started.complete(Unit)
            released.await()
            throw NoSuchFileException("released")
        }
    }

    /** A single thread standing in for the window thread, which delivers drops. */
    private suspend fun windowThread(test: suspend (CoroutineScope, Thread) -> Unit) {
        val executor = Executors.newSingleThreadExecutor { Thread(it, "window") }
        val window = executor.submit<Thread> { Thread.currentThread() }.get()
        val windowScope = CoroutineScope(SupervisorJob() + executor.asCoroutineDispatcher())
        try {
            test(windowScope, window)
        } finally {
            windowScope.cancel()
            executor.shutdownNow()
        }
    }

    @Test
    fun whatWasDroppedIsLookedUpOffTheWindowThread() = one({ side ->
        val stalled = StalledLookups()
        try {
            windowThread { windowScope, window ->
                // No timeout can end the lookup first: it stays blocked until the test releases it.
                val drops = ChapterDrops(side.library, side.picker, windowScope, { stalled.stall() }, lookupTimeout = Duration.INFINITE)
                val dropped = files.resolve("Share/Chapter.cbz")
                assertTrue(withContext(windowScope.coroutineContext) { drops.drop(listOf(dropped)) })
                stalled.started.await()
                assertTrue(stalled.threads.none { it === window }, "The lookup ran on the window thread.")
                // The window thread still runs work while the lookup is blocked.
                withContext(windowScope.coroutineContext) { assertTrue(drops.state.value.importing) }
                stalled.released.countDown()
                val end = withTimeout(5_000) { drops.state.first { !it.importing } }
                assertEquals("“Chapter.cbz” can't be found.", end.refusal)
                assertEquals(0, side.dialogs.asked)
                assertTrue(side.idle().editions.isEmpty())
            }
        } finally {
            stalled.released.countDown()
        }
    })

    @Test
    fun aShareThatDisconnectedIsRefusedWithTheSystemsReason() = one({ side ->
        val reasons = mapOf(
            FileSystemException("/Volumes/Share/Chapter.cbz", null, "Host is down") to "Renkan can't read “Chapter.cbz”: Host is down.",
            FileSystemException("\\\\server\\share\\Chapter.cbz", null, "The network path was not found.") to
                "Renkan can't read “Chapter.cbz”: The network path was not found.",
            AccessDeniedException("/Volumes/Share/Chapter.cbz") to "Renkan isn't allowed to read “Chapter.cbz”.",
            java.io.IOException("Stale file handle") to "Renkan can't read “Chapter.cbz”.",
        )
        for ((failure, refusal) in reasons) {
            val drops = ChapterDrops(side.library, side.picker, scope, { throw failure })
            drops.drop(listOf(files.resolve("Chapter.cbz")))
            assertEquals(refusal, drops.state.first { !it.importing && it.refusal != null }.refusal, "For $failure")
        }
        assertEquals(0, side.dialogs.asked)
        assertTrue(side.idle().editions.isEmpty())
    })

    @Test
    fun aShareThatStopsAnsweringWhileItsDropIsPickedIsRefusedAsUnreachable() {
        val stalled = StalledLookups()
        one({ side ->
            // Released before the library closes, which waits for the action.
            try {
                windowThread { windowScope, window ->
                    val drops = ChapterDrops(side.library, side.picker, windowScope)
                    assertTrue(withContext(windowScope.coroutineContext) { drops.drop(listOf(archive("Chapter.cbz", "a"))) })
                    stalled.started.await()
                    assertTrue(stalled.threads.none { it === window }, "The description ran on the window thread.")
                    val end = withTimeout(5_000) { drops.state.first { !it.importing } }
                    assertEquals("“Chapter.cbz” can't be reached. Check that its drive or network share is connected.", end.refusal)
                    assertNull(side.idle().notice, "The library showed a general failure beside the drop's refusal.")
                    assertTrue(side.idle().editions.isEmpty())
                    assertEquals(0, side.dialogs.asked)
                }
            } finally {
                stalled.released.countDown()
            }
        }, describe = { stalled.stall() }, lookupTimeout = 200.milliseconds, lookups = startedBeforeHandedOver(stalled))
    }

    /** Hands each lookup to the budget only once it has started, so its timeout can't end it while it still waits for a thread. */
    private fun startedBeforeHandedOver(stalled: StalledLookups) = java.util.concurrent.Executor { task ->
        PATH_LOOKUPS.asExecutor().execute(task)
        runBlocking { stalled.started.await() }
    }

    private fun describeFails(failure: Exception, refusal: String) = one({ side ->
        val end = Outcome(side.library.state.value)
        assertTrue(side.drops.drop(listOf(archive("Chapter.cbz", "a"))))
        val shown = withTimeout(5_000) { side.drops.state.first { !it.importing } }
        assertEquals(refusal, shown.refusal)
        assertNull(side.idle().notice, "The library showed a general failure beside the drop's refusal.")
        assertEquals(end.editions, Outcome(side.idle()).editions)
        assertEquals(0, side.dialogs.asked, "A failed description opened the dialog instead.")
    }, describe = { throw failure })

    @Test
    fun aShareThatRefusesAccessWhileItsDropIsPickedSaysSo() =
        describeFails(AccessDeniedException("/Volumes/Share/Chapter.cbz"), "Renkan isn't allowed to read “Chapter.cbz”.")

    @Test
    fun aShareThatDisconnectsWhileItsDropIsPickedGivesTheSystemsReason() =
        describeFails(FileSystemException("/Volumes/Share/Chapter.cbz", null, "Host is down"), "Renkan can't read “Chapter.cbz”: Host is down.")

    @Test
    fun lookupsThatNeverReturnHoldAtMostTheirOwnThreads() = one({ side ->
        val released = CountDownLatch(1)
        val lookupsRun = java.util.concurrent.atomic.AtomicInteger()
        val twoRunning = CountDownLatch(PATH_LOOKUP_THREADS)
        val lookUp: (Path) -> BasicFileAttributes = {
            lookupsRun.incrementAndGet()
            twoRunning.countDown()
            released.await()
            throw NoSuchFileException("released")
        }
        // Every lookup submitted to the budget, counted once it finished running or skipping.
        val submitted = PATH_LOOKUP_THREADS + 3
        val finished = CountDownLatch(submitted)
        val lookups = java.util.concurrent.Executor { task -> PATH_LOOKUPS.asExecutor().execute { try { task.run() } finally { finished.countDown() } } }
        try {
            // Two drops whose lookups never time out take both threads.
            val holders = List(PATH_LOOKUP_THREADS) { ChapterDrops(side.library, side.picker, scope, lookUp, Duration.INFINITE, lookups) }
            holders.forEachIndexed { index, drops -> assertTrue(drops.drop(listOf(files.resolve("Dead/held-$index.cbz")))) }
            withContext(Dispatchers.IO) { twoRunning.await() }
            // Later drops wait for a thread and give up before one frees.
            val waiting = ChapterDrops(side.library, side.picker, scope, lookUp, 50.milliseconds, lookups)
            repeat(3) { index ->
                assertTrue(waiting.drop(listOf(files.resolve("Dead/$index.cbz"))))
                val end = withTimeout(5_000) { waiting.state.first { !it.importing } }
                assertEquals("Renkan is still waiting for an earlier drop's drive or network share. Try again shortly.", end.refusal)
            }
            assertEquals(PATH_LOOKUP_THREADS, lookupsRun.get(), "Abandoned lookups held more threads than their budget.")
        } finally {
            released.countDown()
        }
        withContext(Dispatchers.IO) { finished.await() }
        assertEquals(PATH_LOOKUP_THREADS, lookupsRun.get(), "A lookup whose caller gave up still read the path.")
    })

    @Test
    fun aLookupThatRanAndTimedOutSaysTheShareCantBeReached() = one({ side ->
        val stalled = StalledLookups()
        try {
            val drops = ChapterDrops(side.library, side.picker, scope, { stalled.stall() }, 50.milliseconds, startedBeforeHandedOver(stalled))
            assertTrue(drops.drop(listOf(files.resolve("Dead/Chapter.cbz"))))
            val end = withTimeout(5_000) { drops.state.first { !it.importing } }
            assertEquals("“Chapter.cbz” can't be reached. Check that its drive or network share is connected.", end.refusal)
        } finally {
            stalled.released.countDown()
        }
    })

    /** [delegate], except that the first idle state seen once [armed] waits at [resume] after signalling [paused]. */
    @OptIn(kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi::class)
    private class PausingState(private val delegate: kotlinx.coroutines.flow.StateFlow<LibraryState>) : kotlinx.coroutines.flow.StateFlow<LibraryState> {
        @Volatile
        var armed = false
        val paused = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()

        override val value: LibraryState get() = delegate.value
        override val replayCache: List<LibraryState> get() = delegate.replayCache

        override suspend fun collect(collector: kotlinx.coroutines.flow.FlowCollector<LibraryState>): Nothing = delegate.collect { state ->
            if (armed && state.activity == null) {
                armed = false
                paused.complete(Unit)
                resume.await()
            }
            collector.emit(state)
        }
    }

    @Test
    fun aDropWhoseOfferAnotherAddTookAfterItSawTheLibraryIdleShowsWhyThatAddFailed() {
        val describing = CompletableDeferred<Unit>()
        val described = CompletableDeferred<Unit>()
        one({ side ->
            val checking = CompletableDeferred<Unit>()
            val checked = CompletableDeferred<Unit>()
            val addAsked = CompletableDeferred<Unit>()
            val dialog = CompletableDeferred<Unit>()
            val state = PausingState(side.library.state)
            val library = object : LocalLibrary by side.library {
                override val state = state

                override fun addFile() {
                    side.library.addFile()
                    addAsked.complete(Unit)
                }
            }
            val drops = ChapterDrops(library, side.picker, scope, { path ->
                checking.complete(Unit)
                runBlocking { checked.await() }
                Files.readAttributes(path, BasicFileAttributes::class.java)
            })
            try {
                assertTrue(drops.drop(listOf(archive("Dropped.cbz", "a"))))
                checking.await()
                // The drop's own add loses to a folder add whose dialog stays open.
                side.dialogs.hold = dialog
                side.dialogs.answers.addLast(folder("Pages", "b"))
                side.library.addFolder()
                side.dialogs.shown.await()
                checked.complete(Unit)
                addAsked.await()
                // The drop sees the library idle once the folder is added, and waits there before it withdraws its offer.
                state.armed = true
                dialog.complete(Unit)
                state.paused.await()
                // Meanwhile another add takes the offer, and describing the dropped file is still under way.
                side.library.addFile()
                describing.await()
                state.resume.complete(Unit)
                described.complete(Unit)
                val end = withTimeout(5_000) { drops.state.first { !it.importing } }
                assertEquals("Renkan isn't allowed to read “Dropped.cbz”.", end.refusal)
                assertNull(side.idle().notice?.takeIf { "couldn't read" in it }, "The library showed a general failure.")
            } finally {
                checked.complete(Unit)
                dialog.complete(Unit)
                state.resume.complete(Unit)
                described.complete(Unit)
            }
        }, describe = {
            describing.complete(Unit)
            runBlocking { described.await() }
            throw AccessDeniedException(it.toString())
        })
    }

    @Test
    fun aDroppedFileListIsReadAsPaths() {
        val file = archive("Listed.cbz", "a")
        val transferable = FakeTransferable(mapOf(DataFlavor.javaFileListFlavor to listOf(file.toFile())))
        assertEquals(DroppedItems.Local(listOf(file)), transferable.droppedItems())
    }

    @Test
    fun aDroppedLinkToTheWebIsRefusedWithoutReadingIt() {
        val url = DataFlavor("application/x-java-url; class=java.net.URL")
        val uriList = DataFlavor("text/uri-list; class=java.lang.String")
        val transferable = FakeTransferable(
            mapOf(
                url to URI("https://example.com/chapter.cbz").toURL(),
                uriList to "https://example.com/chapter.cbz",
                DataFlavor.stringFlavor to "https://example.com/chapter.cbz",
            ),
        )
        assertEquals(DroppedItems.Refused(NOT_LOCAL), transferable.droppedItems())
        assertEquals(emptyList(), transferable.read)
    }

    @Test
    fun aDroppedFileUriIsStillRefusedWithoutReadingIt() {
        val uriList = DataFlavor("text/uri-list; class=java.lang.String")
        val transferable = FakeTransferable(mapOf(uriList to files.resolve("Some.cbz").toUri().toString()))
        assertEquals(DroppedItems.Refused(NOT_LOCAL), transferable.droppedItems())
        assertEquals(emptyList(), transferable.read)
    }

    @Test
    fun aFileListThatCannotBeReadIsRefused() {
        val transferable = object : Transferable {
            override fun getTransferDataFlavors() = arrayOf(DataFlavor.javaFileListFlavor)
            override fun isDataFlavorSupported(flavor: DataFlavor) = flavor == DataFlavor.javaFileListFlavor
            override fun getTransferData(flavor: DataFlavor): Any = throw java.io.IOException("gone")
        }
        assertEquals(DroppedItems.Refused(NOT_LOCAL), transferable.droppedItems())
    }

    @Test
    fun aRefusedTransferableAddsNothing() = one({ side ->
        val transferable = FakeTransferable(mapOf(DataFlavor.stringFlavor to "https://example.com/chapter.cbz"))
        assertFalse(side.drops.drop(transferable))
        assertEquals(NOT_LOCAL, side.drops.state.value.refusal)
        assertTrue(side.idle().editions.isEmpty())
        assertEquals(emptyList(), transferable.read)
    })

    /** Offers [data] by flavor and records which flavors were read. */
    private class FakeTransferable(private val data: Map<DataFlavor, Any>) : Transferable {
        val read = mutableListOf<DataFlavor>()

        override fun getTransferDataFlavors(): Array<DataFlavor> = data.keys.toTypedArray()

        override fun isDataFlavorSupported(flavor: DataFlavor) = flavor in data

        override fun getTransferData(flavor: DataFlavor): Any {
            read += flavor
            return data.getValue(flavor)
        }
    }

    private companion object {
        const val BUSY = "Wait for the current action to finish, then drop again."
        const val NOT_LOCAL = "Only files and folders can be added, not web addresses or text."
    }
}
