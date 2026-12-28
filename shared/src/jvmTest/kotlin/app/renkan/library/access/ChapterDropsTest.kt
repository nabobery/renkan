package app.renkan.library.access

import app.renkan.catalog.PackageFormat
import app.renkan.library.LibraryActivity
import app.renkan.library.LibraryController
import app.renkan.library.LibraryState
import app.renkan.library.index.ChapterIndex
import app.renkan.library.index.ChapterIndexLimits
import app.renkan.library.index.LocalChapterIndexer
import app.renkan.library.index.TestImages.png
import app.renkan.library.index.TestZip
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.text.Normalizer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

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

        override suspend fun pickArchive(): LocalDocument? = pick()

        override suspend fun pickFolder(): LocalDocument? = pick()

        private fun pick(): LocalDocument? {
            asked++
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

    private inner class Side(name: String, indexer: LocalChapterIndexer, documents: LocalDocuments = PathDocuments()) {
        val dialogs = ScriptedDialogs()
        val picker = DropPicker(dialogs)
        val library = LibraryController(root.resolve("$name.db").toString(), PackageFormat.Jar, documents, picker, NoGrants, scope, indexer, afterCommit = {})
        val drops = ChapterDrops(library, picker, scope)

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

    private fun one(test: suspend (Side) -> Unit, documents: LocalDocuments = PathDocuments()) {
        val side = Side("library", LocalChapterIndexer(), documents)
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
        val target = archive("Target.cbz", "a")
        val link = Files.createSymbolicLink(files.resolve("Link.cbz"), target)
        val outcome = assertSameAsPicker(picked, dropped, link, folder = false)
        assertEquals(listOf("Target"), outcome.editions.map { it.first })
        val folderTarget = folder("Pages", "b")
        assertSameAsPicker(picked, dropped, Files.createSymbolicLink(files.resolve("Folder link"), folderTarget), folder = true)
    }

    @Test
    fun anUnreadableFileShowsWhatThePickerShows() = sides { picked, dropped ->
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
        val pipe = files.resolve("pipe.cbz")
        check(ProcessBuilder("mkfifo", pipe.toString()).inheritIO().start().waitFor() == 0) { "mkfifo failed" }
        assertEquals("“pipe.cbz” isn't a CBZ or ZIP file or a folder.", side.refused(listOf(pipe)))
    })

    @Test
    fun aLinkToAFileOfAnotherFormatIsRefused() = one({ side ->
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
        const val NOT_LOCAL = "Only files and folders on this computer can be added."
    }
}
