package app.renkan.library

import app.renkan.library.ChapterAvailability.Changed
import app.renkan.library.ChapterAvailability.Ready
import app.renkan.library.ChapterAvailability.Unavailable
import app.renkan.library.ChapterAvailability.Unverified
import app.renkan.library.LibraryActivity.Adding
import app.renkan.library.access.ChapterPicker
import app.renkan.library.access.FolderChildren
import app.renkan.library.access.GrantStore
import app.renkan.library.access.ListingIncompleteException
import app.renkan.library.access.LocalDocument
import app.renkan.library.access.LocalDocuments
import app.renkan.library.access.PathDocuments
import app.renkan.library.index.ChapterIndex
import app.renkan.library.index.ChapterIndexLimits
import app.renkan.library.index.LocalChapterIndexer
import app.renkan.library.index.TestImages.jpeg
import app.renkan.library.index.TestImages.png
import app.renkan.library.index.TestZip
import app.renkan.library.storage.ChapterId
import app.renkan.library.storage.ChapterKind
import app.renkan.library.storage.contents
import app.renkan.library.storage.integrityProblems
import app.renkan.library.storage.rawExecute
import app.renkan.library.storage.withLibrary
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Adds, rescans and relinks generated chapters through the coordinator, with real files, the desktop
 * file access and the on-disk library. The picker and the store of persisted grants are scripted.
 */
class LibraryControllerTest {

    /** Records grants the way a platform persists them: a pick takes one, and release drops it. */
    private class RecordingGrants : GrantStore {
        val held = linkedSetOf<String>()
        val released = mutableListOf<String>()

        override fun held(): Set<String> = synchronized(this) { held.toSet() }

        override fun release(grant: String) {
            synchronized(this) {
                held -= grant
                released += grant
            }
        }

        fun take(grant: String) = synchronized(this) { held += grant }
    }

    /** Answers picks in order. Each answer chooses a path, takes a new grant for it, or cancels. */
    private class ScriptedPicker(private val grants: RecordingGrants) : ChapterPicker {
        private val answers = ArrayDeque<Path?>()
        val asked = mutableListOf<String>()
        private var count = 0

        fun choose(vararg paths: Path?) = answers.addAll(paths)

        override suspend fun pickArchive(): LocalDocument? = pick("archive")

        override suspend fun pickFolder(): LocalDocument? = pick("folder")

        private fun pick(kind: String): LocalDocument? {
            asked += kind
            val path = answers.removeFirst() ?: return null
            val grant = "grant-${++count}"
            grants.take(grant)
            return PathDocuments.describe(path).copy(grant = grant)
        }
    }

    /** Reads through [PathDocuments], but each index waits at [gate] after signalling [entered]. */
    private class GatedDocuments(private val delegate: LocalDocuments = PathDocuments()) : LocalDocuments by delegate {
        val entered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()

        override suspend fun index(document: LocalDocument, indexer: LocalChapterIndexer): ChapterIndex {
            entered.complete(Unit)
            gate.await()
            return delegate.index(document, indexer)
        }
    }

    private class Library(val root: Path) {
        val databasePath: String = root.resolve("library.db").toString()
        val files: Path = Files.createDirectories(root.resolve("files"))
        val grants = RecordingGrants()
        val picker = ScriptedPicker(grants)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

        fun open(
            documents: LocalDocuments = PathDocuments(),
            indexer: LocalChapterIndexer = LocalChapterIndexer(),
            scope: CoroutineScope = this.scope,
            afterCommit: suspend () -> Unit = {},
        ) = LibraryController(databasePath, documents, picker, grants, scope, indexer, afterCommit)

        /** A CBZ with one PNG page per label, so equal labels mean equal page bytes. */
        fun archive(relative: String, vararg labels: String): Path {
            val file = files.resolve(relative)
            Files.createDirectories(file.parent)
            val entries = labels.mapIndexed { index, label -> TestZip.Entry("${index + 1}.png", png(800, 1200, label), TestZip.DEFLATED) }
            Files.write(file, TestZip.archive(entries))
            return file
        }

        fun folder(relative: String, vararg labels: String): Path {
            val folder = Files.createDirectories(files.resolve(relative))
            labels.forEachIndexed { index, label -> Files.write(folder.resolve("${index + 1}.png"), png(800, 1200, label)) }
            return folder
        }
    }

    private fun library(test: suspend Library.() -> Unit) {
        val root = Files.createTempDirectory("renkan-controller")
        val library = Library(root)
        try {
            runBlocking { withTimeout(60_000) { library.test() } }
        } finally {
            library.scope.cancel()
            root.toFile().deleteRecursively()
        }
    }

    private suspend fun LibraryController.idle(): LibraryState = state.first { it.loaded && it.activity == null }

    private suspend fun LibraryController.run(action: LibraryController.() -> Unit): LibraryState {
        idle()
        action()
        return idle()
    }

    private suspend fun LibraryController.question(): LibraryQuestion = state.mapNotNull { it.question }.first()

    /** Runs [action], answering every question it asks with [answer]. Returns the end state and the titles asked. */
    private suspend fun LibraryController.runAnswering(answer: Boolean, action: LibraryController.() -> Unit): Pair<LibraryState, List<String>> =
        coroutineScope {
            idle()
            val asked = mutableListOf<String>()
            val answering = launch {
                state.mapNotNull { it.question }.distinctUntilChanged { a, b -> a === b }.collect { question ->
                    synchronized(asked) { asked += question.title }
                    question.answer(answer)
                }
            }
            action()
            val end = idle()
            answering.cancel()
            end to synchronized(asked) { asked.toList() }
        }

    /** Runs coroutines on [Dispatchers.Default], or holds them while [paused] until [resume]. */
    private class PausableDispatcher : CoroutineDispatcher() {
        @Volatile
        var paused = false
        private val held = ConcurrentLinkedQueue<Pair<CoroutineContext, Runnable>>()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            if (paused) held += context to block else Dispatchers.Default.dispatch(context, block)
        }

        fun resume() {
            paused = false
            while (true) {
                val (context, block) = held.poll() ?: break
                Dispatchers.Default.dispatch(context, block)
            }
        }
    }

    private val LibraryState.chapters get() = editions.flatMap { it.chapters }

    private suspend fun Library.contents(): List<String> = withLibrary(databasePath) { it.contents() }

    @Test
    fun addingTheSameFileTwiceKeepsOneChapterAndOnlyTheNewestGrant() = library {
        val chapter = archive("Original/Chapter 42.cbz", "a", "b", "c")
        picker.choose(chapter, chapter)
        val controller = open()

        val first = controller.run { addFile() }
        val second = controller.run { addFile() }
        controller.close()

        assertEquals("Added 1 chapter.", first.notice)
        assertEquals("Already in your library.", second.notice)
        assertEquals(first.editions.map { it.copy(chapters = emptyList()) }, second.editions.map { it.copy(chapters = emptyList()) })
        assertEquals(listOf("Chapter 42"), second.chapters.map { it.title })
        assertEquals(listOf(3), second.chapters.map { it.pageCount })
        assertEquals(setOf("grant-2"), grants.held)
        assertEquals(listOf("grant-1"), grants.released)
        val binding = withLibrary(databasePath) { db -> db.read { it.localFileBindings() } }.single()
        assertEquals("grant-2", binding.grantReference)
        assertEquals(ChapterKind.Archive, binding.kind)
        assertEquals(emptyList(), integrityProblems(databasePath))
    }

    @Test
    fun seriesFolderAddsItsArchivesAndImageFoldersAndSkipsLooseImagesAndBrokenFiles() = library {
        archive("Standard/Ch. 41.cbz", "41-1", "41-2")
        archive("Standard/Ch. 42 - Translation A.cbz", "42a-1", "42a-2")
        folder("Standard/Ch. 43", "43-1", "43-2")
        Files.write(files.resolve("Standard/cover.jpg"), jpeg(600, 900))
        Files.write(files.resolve("Standard/Broken.cbz"), TestZip.archive(listOf(TestZip.Entry("1.png", png(4, 4)))).copyOf(40))
        Files.createDirectories(files.resolve("Standard/Extras"))
        picker.choose(files.resolve("Standard"))
        val controller = open()

        val state = controller.run { addFolder() }
        controller.close()

        assertEquals("Added 3 chapters. 1 file couldn't be read.", state.notice)
        val edition = state.editions.single()
        assertEquals("Standard", edition.seriesTitle)
        assertEquals(listOf("Ch. 41", "Ch. 42 - Translation A", "Ch. 43"), edition.chapters.map { it.title })
        val bindings = withLibrary(databasePath) { db -> db.read { it.localFileBindings() } }
        assertEquals(listOf(null, ChapterKind.Archive, ChapterKind.Archive, ChapterKind.Folder), bindings.map { it.kind })
        assertEquals(listOf(null, "grant-1", "grant-1", "grant-1"), bindings.map { it.grantReference })
        assertTrue(bindings.first().editionId != null, "The folder itself is bound to the edition")
        assertEquals(setOf("grant-1"), grants.held)
    }

    private fun Library.series(): Path {
        archive("Series/Ch. 1.cbz", "1-1", "1-2")
        archive("Series/Ch. 2.cbz", "2-1", "2-2")
        return files.resolve("Series")
    }

    private suspend fun Library.bindingGrants(): Map<String, String?> =
        withLibrary(databasePath) { db -> db.read { it.localFileBindings() } }
            .associate { Path.of(it.accessReference).fileName.toString() to it.grantReference }

    @Test
    fun fileInsideAnAddedFolderIsTheSameChapterWhenAddedAlone() = library {
        val folder = series()
        picker.choose(folder, folder.resolve("Ch. 1.cbz"))
        val controller = open()
        val first = controller.run { addFolder() }
        val second = controller.run { addFile() }
        controller.close()

        assertEquals("Already in your library.", second.notice)
        assertEquals(first.chapters.map { it.id }, second.chapters.map { it.id })
        assertEquals(mapOf("Series" to null, "Ch. 1.cbz" to "grant-2", "Ch. 2.cbz" to "grant-1"), bindingGrants())
        assertEquals(setOf("grant-1", "grant-2"), grants.held)
    }

    @Test
    fun folderAddedAfterOneOfItsFilesJoinsThatFilesSeries() = library {
        val folder = series()
        picker.choose(folder.resolve("Ch. 1.cbz"), folder)
        val controller = open()
        val first = controller.run { addFile() }.chapters.single()
        val state = controller.run { addFolder() }
        controller.close()

        assertEquals("Added 1 chapter.", state.notice)
        val edition = state.editions.single()
        assertEquals("Ch. 1", edition.seriesTitle)
        assertEquals(listOf(first.id), edition.chapters.take(1).map { it.id })
        assertEquals(mapOf("Ch. 1.cbz" to "grant-2", "Series" to null, "Ch. 2.cbz" to "grant-2"), bindingGrants())
        assertEquals(setOf("grant-2"), grants.held)
    }

    @Test
    fun folderWhoseFilesWereAddedAsSeparateSeriesIsRefusedWithoutChanges() = library {
        val folder = series()
        picker.choose(folder.resolve("Ch. 1.cbz"), folder.resolve("Ch. 2.cbz"), folder)
        val controller = open()
        controller.run { addFile() }
        controller.run { addFile() }
        val before = contentsWhileOpen(controller)
        val state = controller.run { addFolder() }
        controller.close()

        assertEquals("Those files are already in your library in a different arrangement.", state.notice)
        assertEquals(before, contents())
        assertEquals(setOf("grant-1", "grant-2"), grants.held)
    }

    @Test
    fun folderGrantIsReleasedOnceEveryChapterWasRelinkedElsewhere() = library {
        val folder = series()
        picker.choose(folder)
        val controller = open()
        val added = controller.run { addFolder() }.chapters
        val moved = Files.createDirectories(files.resolve("Moved"))
        for (chapter in listOf("Ch. 1.cbz", "Ch. 2.cbz")) Files.move(folder.resolve(chapter), moved.resolve(chapter))
        picker.choose(moved.resolve("Ch. 1.cbz"), moved.resolve("Ch. 2.cbz"))
        added.forEach { chapter -> controller.run { relink(chapter.id) } }
        controller.close()

        assertEquals(setOf("grant-2", "grant-3"), grants.held)
        assertEquals(listOf("grant-1"), grants.released)
    }

    @Test
    fun folderOfImagesIsOneChapter() = library {
        picker.choose(folder("Long folder", "strip"))
        val controller = open()

        val state = controller.run { addFolder() }
        controller.close()

        assertEquals("Long folder", state.editions.single().seriesTitle)
        assertEquals(listOf("Long folder"), state.chapters.map { it.title })
        assertEquals(ChapterKind.Folder, withLibrary(databasePath) { db -> db.read { it.localFileBindings() } }.single().kind)
    }

    @Test
    fun folderReturnedWhenAskedForAFileIsStoredAsAFolderAndStaysReadyAfterARescan() = library {
        picker.choose(folder("Chapter 7", "a", "b"))
        val controller = open()

        controller.run { addFile() }
        val scanned = controller.run { rescan() }
        controller.close()

        assertEquals(Ready, scanned.chapters.single().availability)
        assertEquals("All chapters are ready.", scanned.notice)
        assertEquals(ChapterKind.Folder, withLibrary(databasePath) { db -> db.read { it.localFileBindings() } }.single().kind)
    }

    @Test
    fun identicalCopyAtAnotherPathStaysASeparateChapter() = library {
        val original = archive("Original/Chapter 42.cbz", "a", "b", "c")
        val second = files.resolve("Second edition/Chapter 42.cbz")
        Files.createDirectories(second.parent)
        Files.copy(original, second)
        picker.choose(original, second)
        val controller = open()

        controller.run { addFile() }
        val state = controller.run { addFile() }
        controller.close()

        assertEquals("Added 1 chapter.", state.notice)
        assertEquals(2, state.chapters.map { it.id }.distinct().size)
        assertEquals(setOf("grant-1", "grant-2"), grants.held)
    }

    @Test
    fun movedChapterIsFoundUnavailableAndRelinkedInPlaceWithoutAsking() = library {
        val original = archive("Original/Chapter 42.cbz", "a", "b", "c")
        picker.choose(original)
        val controller = open()
        val added = controller.run { addFile() }.chapters.single()
        val before = contentsWhileOpen(controller)

        val moved = files.resolve("Moved/Chapter 42.cbz")
        Files.createDirectories(moved.parent)
        Files.move(original, moved)
        val scanned = controller.run { rescan() }
        picker.choose(moved)
        val relinked = controller.run { relink(added.id) }
        controller.close()

        assertEquals(Unavailable, scanned.chapters.single().availability)
        assertEquals("1 chapter can't be opened. Use Relink to find it.", scanned.notice)
        assertEquals(listOf("archive", "archive"), picker.asked)
        assertEquals("Relinked “Chapter 42”.", relinked.notice)
        assertEquals(added.id, relinked.chapters.single().id)
        assertEquals(Ready, relinked.chapters.single().availability)
        val oldReference = original.toRealPathOf()
        assertEquals(before.map { it.replace(oldReference, moved.toRealPath().toString()) }, contents())
        assertEquals(setOf("grant-2"), grants.held)
    }

    @Test
    fun relinkToDifferentPagesAsksAndKeepsTheLibraryWhenDeclined() = library {
        picker.choose(archive("Original/Chapter 42.cbz", "a", "b", "c"))
        val controller = open()
        val added = controller.run { addFile() }.chapters.single()
        val before = contentsWhileOpen(controller)

        picker.choose(archive("Replacement/Chapter 42.cbz", "d", "e", "f"))
        controller.relink(added.id)
        val question = controller.question()
        assertEquals("Use these pages?", question.title)
        assertEquals("The pages in “Chapter 42.cbz” don't match “Chapter 42”. Use them as a new version of this chapter?", question.message)
        assertEquals("Use new pages", question.confirmLabel)
        assertEquals("Cancel", question.dismissLabel)
        question.answer(false)
        val declined = controller.idle()

        assertNull(declined.question)
        assertEquals(before, contentsWhileOpen(controller))
        assertEquals(setOf("grant-1"), grants.held)

        picker.choose(files.resolve("Replacement/Chapter 42.cbz"))
        controller.relink(added.id)
        controller.question().answer(true)
        val accepted = controller.idle()
        controller.close()

        assertEquals(added.id, accepted.chapters.single().id)
        val revisions = withLibrary(databasePath) { db -> db.read { it.manifestRevisions(added.id) } }
        assertEquals(listOf(1, 2), revisions.map { it.revision })
        assertEquals(setOf("grant-3"), grants.held)
    }

    @Test
    fun relinkToAFileSharingOnlySomePagesStillAsks() = library {
        picker.choose(archive("Original/Chapter 42.cbz", "a", "b", "c"))
        val controller = open()
        val added = controller.run { addFile() }.chapters.single()

        picker.choose(archive("Shared page/Chapter 42.cbz", "a", "e", "f"))
        controller.relink(added.id)
        val question = controller.question()
        question.answer(false)
        controller.idle()
        controller.close()

        assertEquals("Use these pages?", question.title)
        assertEquals(1, withLibrary(databasePath) { db -> db.read { it.manifestRevisions(added.id) } }.size)
    }

    @Test
    fun relinkToAnIdenticalCopyWithAnUnreadablePageStillAsks() = library {
        val original = files.resolve("Original/Chapter 42.cbz")
        Files.createDirectories(original.parent)
        val damaged = TestZip.Entry("2.png", png(800, 1200, "b"), TestZip.DEFLATED, compressed = ByteArray(64) { 0x7f })
        Files.write(original, TestZip.archive(listOf(TestZip.Entry("1.png", png(800, 1200, "a")), damaged)))
        val copy = files.resolve("Copy/Chapter 42.cbz")
        Files.createDirectories(copy.parent)
        Files.copy(original, copy)
        picker.choose(original, copy)
        val controller = open()
        val added = controller.run { addFile() }.chapters.single()

        controller.relink(added.id)
        val question = controller.question()
        question.answer(false)
        controller.idle()
        controller.close()

        assertEquals(1, added.failedPages)
        assertEquals("Use these pages?", question.title)
        assertEquals(original.toRealPath().toString(), withLibrary(databasePath) { db -> db.read { it.chapterBinding(added.id) } }?.accessReference)
    }

    @Test
    fun relinkOntoAFileOfAnotherChapterIsRefused() = library {
        val first = archive("A/Chapter 42.cbz", "a", "b", "c")
        val second = archive("B/Chapter 43.cbz", "d", "e", "f")
        picker.choose(first, second)
        val controller = open()
        val added = controller.run { addFile() }.chapters.single()
        controller.run { addFile() }
        val before = contentsWhileOpen(controller)

        picker.choose(second)
        val state = controller.run { relink(added.id) }
        controller.close()

        assertEquals("“Chapter 43.cbz” is already in your library.", state.notice)
        assertEquals(before, contents())
        assertEquals(setOf("grant-1", "grant-2"), grants.held)
    }

    @Test
    fun changedPagesAtTheSamePathNeedAnExplicitUpdate() = library {
        val chapter = archive("Original/Chapter 42.cbz", "a", "b", "c")
        val time = Files.getLastModifiedTime(chapter)
        picker.choose(chapter)
        val controller = open()
        val added = controller.run { addFile() }.chapters.single()
        val before = contentsWhileOpen(controller)

        archive("Original/Chapter 42.cbz", "d", "e", "f")
        Files.setLastModifiedTime(chapter, time)
        picker.choose(chapter)
        controller.addFile()
        val readded = controller.question()
        readded.answer(false)
        val keptOnAdd = controller.idle()

        controller.rescan()
        val rescanned = controller.question()
        rescanned.answer(false)
        val keptOnRescan = controller.idle()
        val keptContents = contentsWhileOpen(controller)

        controller.rescan()
        controller.question().answer(true)
        val updated = controller.idle()
        controller.close()

        assertEquals("Update changed chapters?", readded.title)
        assertEquals(
            "1 chapter already in your library now has different pages. Updating keeps its place in your library.",
            readded.message,
        )
        assertEquals("Update", readded.confirmLabel)
        assertEquals("Keep current", readded.dismissLabel)
        assertEquals("Kept your library as it was.", keptOnAdd.notice)
        assertEquals(Changed, keptOnRescan.chapters.single().availability)
        assertEquals(before, keptContents)
        assertEquals("Updated 1 chapter.", updated.notice)
        assertEquals(Ready, updated.chapters.single().availability)
        assertEquals(added.id, updated.chapters.single().id)
        assertEquals(listOf(1, 2), withLibrary(databasePath) { db -> db.read { it.manifestRevisions(added.id) } }.map { it.revision })
    }

    @Test
    fun rescanAfterAnAcceptedUpdateFindsTheChapterReadyWithoutAsking() = library {
        val chapter = archive("Original/Chapter 42.cbz", "a", "b", "c")
        picker.choose(chapter)
        val controller = open()
        controller.run { addFile() }
        archive("Original/Chapter 42.cbz", "d", "e", "f")
        val (updated, askedFirst) = controller.runAnswering(true) { rescan() }
        val (rescanned, askedAgain) = controller.runAnswering(true) { rescan() }
        controller.close()

        assertEquals("Updated 1 chapter.", updated.notice)
        assertEquals(listOf("Update changed chapters?"), askedFirst)
        assertEquals(emptyList(), askedAgain)
        assertEquals("All chapters are ready.", rescanned.notice)
        assertEquals(Ready, rescanned.chapters.single().availability)
    }

    @Test
    fun decliningToUpdateWhenAddingAFolderKeepsTheWholeLibraryAndReleasesTheFolderGrant() = library {
        val chapter = archive("Original/Chapter 42.cbz", "a", "b", "c")
        picker.choose(chapter)
        val controller = open()
        val added = controller.run { addFile() }.chapters.single()
        archive("Original/Chapter 42.cbz", "d", "e", "f")
        archive("Original/Extra.cbz", "x", "y")
        val before = contentsWhileOpen(controller)

        picker.choose(files.resolve("Original"))
        val (kept, askedToKeep) = controller.runAnswering(false) { addFolder() }
        val keptContents = contentsWhileOpen(controller)
        val heldAfterKeeping = grants.held.toSet()

        picker.choose(files.resolve("Original"))
        val (updated, askedToUpdate) = controller.runAnswering(true) { addFolder() }
        controller.close()

        assertEquals(listOf("Update changed chapters?"), askedToKeep)
        assertEquals("Kept your library as it was.", kept.notice)
        assertEquals(before, keptContents)
        assertEquals(setOf("grant-1"), heldAfterKeeping)
        assertEquals(listOf("Update changed chapters?"), askedToUpdate)
        assertEquals("Added 1 chapter. Updated 1 chapter.", updated.notice)
        val edition = updated.editions.single()
        assertEquals(setOf("Chapter 42", "Extra"), edition.chapters.mapTo(HashSet()) { it.title })
        assertTrue(added.id in edition.chapters.map { it.id })
        assertEquals(listOf(1, 2), withLibrary(databasePath) { db -> db.read { it.manifestRevisions(added.id) } }.map { it.revision })
        assertEquals(setOf("grant-3"), grants.held)
        assertEquals(emptyList(), integrityProblems(databasePath))
    }

    @Test
    fun folderWhoseChangedFilesBelongToSeparateSeriesIsRefusedWithoutAsking() = library {
        val folder = series()
        picker.choose(folder.resolve("Ch. 1.cbz"), folder.resolve("Ch. 2.cbz"))
        val controller = open()
        controller.run { addFile() }
        controller.run { addFile() }
        archive("Series/Ch. 1.cbz", "changed 1", "changed 2")
        val before = contentsWhileOpen(controller)

        for (answer in listOf(false, true)) {
            picker.choose(folder)
            val (state, asked) = controller.runAnswering(answer) { addFolder() }

            assertEquals(emptyList(), asked, "answering $answer")
            assertEquals("Those files are already in your library in a different arrangement.", state.notice)
            assertEquals(before, contentsWhileOpen(controller), "answering $answer")
        }
        controller.close()
        assertEquals(setOf("grant-1", "grant-2"), grants.held)
    }

    @Test
    fun linksAndSpecialFilesInsideAnAddedFolderAreNotAdded() = library {
        val outside = archive("Outside/Elsewhere.cbz", "x")
        val images = folder("Outside/Images", "y")
        archive("Selected/Ch. 1.cbz", "1")
        Files.createSymbolicLink(files.resolve("Selected/Linked.cbz"), outside)
        Files.createSymbolicLink(files.resolve("Selected/Linked images"), images)
        picker.choose(files.resolve("Selected"))
        val controller = open()

        val state = controller.run { addFolder() }
        controller.close()

        assertEquals("Added 1 chapter.", state.notice)
        assertEquals(listOf("Ch. 1"), state.chapters.map { it.title })
        val selected = files.resolve("Selected").toRealPath().toString()
        val references = withLibrary(databasePath) { db -> db.read { it.localFileBindings() } }.map { it.accessReference }
        assertEquals(listOf(selected, files.resolve("Selected/Ch. 1.cbz").toRealPath().toString()), references)
    }

    @Test
    fun chapterReplacedByALinkIsUnavailableAndStaysBoundToItsOwnPath() = library {
        val chapter = archive("Original/Chapter 42.cbz", "a", "b", "c")
        picker.choose(chapter)
        val controller = open()
        controller.run { addFile() }
        val before = contentsWhileOpen(controller)
        val elsewhere = archive("Elsewhere/Chapter 42.cbz", "d", "e", "f")
        Files.delete(chapter)
        Files.createSymbolicLink(chapter, elsewhere)

        val (state, asked) = controller.runAnswering(true) { rescan() }
        controller.close()

        assertEquals(emptyList(), asked)
        assertEquals(Unavailable, state.chapters.single().availability)
        assertEquals(before, contents())
    }

    @Test
    fun folderStillBeingListedIsNotAddedInPartAndCanBeAddedOnceListed() = library {
        archive("Series/Ch. 1.cbz", "1-1", "1-2")
        folder("Series/Ch. 2", "2-1", "2-2")
        var incompleteListings = 1
        var incompleteChapters = 1
        val documents = object : LocalDocuments by PathDocuments() {
            override suspend fun children(folder: LocalDocument, limit: Int): FolderChildren {
                if (folder.name == "Series" && incompleteListings-- > 0) throw ListingIncompleteException(folder.name)
                return PathDocuments().children(folder, limit)
            }

            override suspend fun index(document: LocalDocument, indexer: LocalChapterIndexer): ChapterIndex {
                if (document.name == "Ch. 2" && incompleteChapters-- > 0) throw ListingIncompleteException(document.name)
                return PathDocuments().index(document, indexer)
            }
        }
        picker.choose(files.resolve("Series"), files.resolve("Series"), files.resolve("Series"))
        val controller = open(documents)

        val listing = controller.run { addFolder() }
        val indexing = controller.run { addFolder() }
        val afterwards = contentsWhileOpen(controller)
        val complete = controller.run { addFolder() }
        controller.close()

        assertEquals("“Series” isn't fully available yet. Try again in a moment.", listing.notice)
        assertEquals("“Ch. 2” isn't fully available yet. Try again in a moment.", indexing.notice)
        assertEquals(emptyList(), afterwards)
        assertEquals("Added 2 chapters.", complete.notice)
        assertEquals(setOf("grant-3"), grants.held)
    }

    @Test
    fun folderWithMoreFilesThanTheLimitIsRefused() = library {
        repeat(5) { archive("Big/Ch. $it.cbz", "$it") }
        picker.choose(files.resolve("Big"))
        val controller = open(indexer = LocalChapterIndexer(ChapterIndexLimits(maxEntries = 3)))

        val state = controller.run { addFolder() }
        controller.close()

        assertEquals("“Big” has too many files to add.", state.notice)
        assertEquals(emptyList(), contents())
        assertEquals(emptySet(), grants.held)
    }

    @Test
    fun subfolderWithMoreFilesThanTheLimitRefusesTheWholeFolderBeforeLookingForPages() = library {
        val limits = ChapterIndexLimits(maxEntries = 3)
        picker.choose(archive("Other/Ch. 9.cbz", "9"))
        val controller = open(indexer = LocalChapterIndexer(limits))
        controller.run { addFile() }
        Files.write(files.resolve("Series/cover.jpg").also { Files.createDirectories(it.parent) }, jpeg(600, 900))
        val chapter = Files.createDirectories(files.resolve("Series/Ch. 1"))
        val notes = (1..4).map { Files.write(chapter.resolve("notes $it.txt"), byteArrayOf(1)) }
        val before = contentsWhileOpen(controller)

        // No page among the first entries listed, as when the pages come after the limit.
        picker.choose(files.resolve("Series"))
        val withoutPages = controller.run { addFolder() }
        val afterWithoutPages = contentsWhileOpen(controller)

        notes.drop(2).forEach(Files::delete)
        folder("Series/Ch. 1", "1-1", "1-2")
        picker.choose(files.resolve("Series"))
        val withPages = controller.run { addFolder() }
        val afterWithPages = contentsWhileOpen(controller)
        val heldAfterRefusals = grants.held.toSet()

        notes.take(2).forEach(Files::delete)
        picker.choose(files.resolve("Series"))
        val retried = controller.run { addFolder() }
        controller.close()

        assertEquals("“Ch. 1” has too many files to add.", withoutPages.notice)
        assertEquals("“Ch. 1” has too many files to add.", withPages.notice)
        assertEquals(before, afterWithoutPages)
        assertEquals(before, afterWithPages)
        assertEquals(setOf("grant-1"), heldAfterRefusals)
        assertEquals("Added 1 chapter.", retried.notice)
        assertEquals(listOf("Ch. 1"), retried.editions.single { it.seriesTitle == "Series" }.chapters.map { it.title })
        assertEquals(setOf("grant-1", "grant-4"), grants.held)
    }

    @Test
    fun folderIsRefusedWhenSkippingAnUnreadableFileWouldSeparateItFromItsSeries() = library {
        val one = archive("Selected/One.cbz", "1-1", "1-2")
        val good = Files.readAllBytes(one)
        picker.choose(one)
        val controller = open()
        val added = controller.run { addFile() }.chapters.single()
        Files.write(one, "broken".encodeToByteArray())
        archive("Selected/Two.cbz", "2-1")
        val before = contentsWhileOpen(controller)

        picker.choose(files.resolve("Selected"))
        val refused = controller.run { addFolder() }
        val afterRefusal = contentsWhileOpen(controller)
        val heldAfterRefusal = grants.held.toSet()

        Files.write(one, good)
        picker.choose(files.resolve("Selected"))
        val retried = controller.run { addFolder() }

        Files.write(one, "broken".encodeToByteArray())
        picker.choose(files.resolve("Selected"))
        val inItsSeries = controller.run { addFolder() }
        controller.close()

        assertEquals("“One.cbz” isn't a chapter Renkan can open.", refused.notice)
        assertEquals(before, afterRefusal)
        assertEquals(setOf("grant-1"), heldAfterRefusal)
        assertEquals("Added 1 chapter.", retried.notice)
        val edition = retried.editions.single()
        assertEquals(listOf(added.id), edition.chapters.filter { it.title == "One" }.map { it.id })
        assertEquals(setOf("One", "Two"), edition.chapters.mapTo(HashSet()) { it.title })
        assertEquals("1 file couldn't be read.", inItsSeries.notice)
        assertEquals(retried.editions.map { it.id }, inItsSeries.editions.map { it.id })
        assertEquals(setOf("grant-3", "grant-4"), grants.held)
        assertEquals(emptyList(), integrityProblems(databasePath))
    }

    private val isWindows = System.getProperty("os.name").startsWith("Windows", ignoreCase = true)

    /**
     * Adds Selected/One.cbz alone, moves it away, puts [replacement] at its path and adds Selected,
     * which also holds [others]. Then restores One.cbz and adds Selected again.
     */
    private fun boundFileSkippedInsideAnAddedFolder(
        others: Library.() -> Unit,
        replacement: Library.(Path) -> Unit,
        check: suspend Library.(refused: LibraryState, retried: LibraryState, unchanged: Boolean, addedId: ChapterId) -> Unit,
    ) = library {
        val one = archive("Selected/One.cbz", "1-1", "1-2")
        picker.choose(one)
        val controller = open()
        val added = controller.run { addFile() }.chapters.single()
        val moved = Files.move(one, files.resolve("One moved.cbz"))
        replacement(one)
        others()
        val before = contentsWhileOpen(controller)

        picker.choose(files.resolve("Selected"))
        val refused = controller.run { addFolder() }
        val unchanged = before == contentsWhileOpen(controller) && grants.held == setOf("grant-1")

        Files.deleteIfExists(one)
        Files.move(moved, one)
        picker.choose(files.resolve("Selected"))
        val retried = controller.run { addFolder() }
        controller.close()

        check(refused, retried, unchanged, added.id)
        assertEquals(emptyList(), integrityProblems(databasePath))
    }

    private fun Library.linkToElsewhere(path: Path) {
        Files.createSymbolicLink(path, archive("Elsewhere/One.cbz", "x"))
    }

    private fun Library.namedPipe(path: Path) {
        check(ProcessBuilder("mkfifo", path.toString()).inheritIO().start().waitFor() == 0) { "mkfifo failed" }
    }

    private suspend fun Library.assertRefusedThenAddedToItsSeries(
        refused: LibraryState,
        retried: LibraryState,
        unchanged: Boolean,
        addedId: ChapterId,
        notice: String = "Renkan couldn't read “One.cbz”.",
    ) {
        assertEquals(notice, refused.notice)
        assertTrue(unchanged, "The refused folder changed the library or kept its grant.")
        assertEquals("Added 1 chapter.", retried.notice)
        val edition = retried.editions.single()
        assertEquals(listOf(addedId), edition.chapters.filter { it.title == "One" }.map { it.id })
        assertEquals(setOf("One", "Two"), edition.chapters.mapTo(HashSet()) { it.title })
        assertEquals(setOf("grant-3"), grants.held)
    }

    @Test
    fun folderIsRefusedWhenAFileOfItsSeriesWasReplacedByALinkAndAddedOnceRestored() = boundFileSkippedInsideAnAddedFolder(
        others = { archive("Selected/Two.cbz", "2-1") },
        replacement = { linkToElsewhere(it) },
        check = { refused, retried, unchanged, addedId -> assertRefusedThenAddedToItsSeries(refused, retried, unchanged, addedId) },
    )

    @Test
    fun folderIsRefusedWhenAFileOfItsSeriesWasReplacedByANamedPipeAndAddedOnceRestored() {
        if (isWindows) return
        boundFileSkippedInsideAnAddedFolder(
            others = { archive("Selected/Two.cbz", "2-1") },
            replacement = { namedPipe(it) },
            check = { refused, retried, unchanged, addedId -> assertRefusedThenAddedToItsSeries(refused, retried, unchanged, addedId) },
        )
    }

    @Test
    fun folderOfLooseImagesIsRefusedWhenAFileOfItsSeriesInsideItWasReplacedByALink() = boundFileSkippedInsideAnAddedFolder(
        others = { folder("Selected", "loose-1", "loose-2") },
        replacement = { linkToElsewhere(it) },
        check = { refused, retried, unchanged, addedId ->
            assertEquals("Renkan couldn't read “One.cbz”.", refused.notice)
            assertTrue(unchanged, "The refused folder changed the library or kept its grant.")
            assertEquals("Already in your library.", retried.notice)
            assertEquals(listOf(listOf(addedId)), retried.editions.map { edition -> edition.chapters.map { it.id } })
        },
    )

    private val oneMissingFromSelected =
        "“One.cbz” from your library is no longer in “Selected”. Put it back, or use Rescan and Relink to find it, then add the folder again."

    @Test
    fun folderIsRefusedWhenAFileOfItsSeriesIsMissingFromItAndAddedOnceRestored() = boundFileSkippedInsideAnAddedFolder(
        others = { archive("Selected/Two.cbz", "2-1") },
        replacement = {},
        check = { refused, retried, unchanged, addedId ->
            assertRefusedThenAddedToItsSeries(refused, retried, unchanged, addedId, notice = oneMissingFromSelected)
        },
    )

    @Test
    fun folderOfLooseImagesIsRefusedWhenAFileOfItsSeriesInsideItIsMissing() = boundFileSkippedInsideAnAddedFolder(
        others = { folder("Selected", "loose-1", "loose-2") },
        replacement = {},
        check = { refused, retried, unchanged, addedId ->
            assertEquals(oneMissingFromSelected, refused.notice)
            assertTrue(unchanged, "The refused folder changed the library or kept its grant.")
            assertEquals("Already in your library.", retried.notice)
            assertEquals(listOf(listOf(addedId)), retried.editions.map { edition -> edition.chapters.map { it.id } })
        },
    )

    @Test
    fun folderRefusedForAMissingFileIsAddedOnceThatFileIsRelinkedElsewhere() = library {
        val one = archive("Selected/One.cbz", "1-1", "1-2")
        picker.choose(one)
        val controller = open()
        val added = controller.run { addFile() }
        val moved = Files.move(one, files.resolve("One moved.cbz"))
        archive("Selected/Two.cbz", "2-1")

        picker.choose(files.resolve("Selected"))
        val refused = controller.run { addFolder() }
        val rescanned = controller.run { rescan() }
        picker.choose(moved)
        controller.run { relink(added.chapters.single().id) }
        picker.choose(files.resolve("Selected"))
        val retried = controller.run { addFolder() }
        controller.close()

        assertEquals(oneMissingFromSelected, refused.notice)
        assertEquals(Unavailable, rescanned.chapters.single().availability)
        assertEquals("Added 1 chapter.", retried.notice)
        val oneId = added.chapters.single().id
        assertEquals(listOf(added.editions.single().id), retried.editions.filter { edition -> edition.chapters.any { it.id == oneId } }.map { it.id })
        assertEquals(listOf(listOf("Two")), retried.editions.filter { it.id != added.editions.single().id }.map { edition -> edition.chapters.map { it.title } })
        assertEquals(setOf("grant-3", "grant-4"), grants.held)
        assertEquals(emptyList(), integrityProblems(databasePath))
    }

    @Test
    fun chapterMissingFromAFolderOfItsOwnSeriesDoesNotStopAddingTheRest() = library {
        val one = archive("Selected/One.cbz", "1-1")
        archive("Selected/Two.cbz", "2-1")
        picker.choose(files.resolve("Selected"))
        val controller = open()
        val first = controller.run { addFolder() }
        val moved = Files.move(one, files.resolve("One moved.cbz"))
        archive("Selected/Three.cbz", "3-1")

        picker.choose(files.resolve("Selected"))
        val whileMissing = controller.run { addFolder() }
        Files.move(moved, one)
        picker.choose(files.resolve("Selected"))
        val restored = controller.run { addFolder() }
        controller.close()

        assertEquals("Added 1 chapter.", whileMissing.notice)
        assertEquals(first.editions.map { it.id }, whileMissing.editions.map { it.id })
        assertEquals(first.chapters.mapTo(HashSet()) { it.id }, whileMissing.chapters.filter { it.title != "Three" }.mapTo(HashSet()) { it.id })
        assertEquals("Already in your library.", restored.notice)
        assertEquals(whileMissing.chapters.mapTo(HashSet()) { it.id }, restored.chapters.mapTo(HashSet()) { it.id })
        assertEquals(setOf("grant-3"), grants.held)
        assertEquals(emptyList(), integrityProblems(databasePath))
    }

    @Test
    fun missingChaptersBesideTheFolderOrDeeperInsideItDoNotStopAddingIt() = library {
        val elsewhere = listOf(
            archive("Selected 2/One.cbz", "similar folder"),
            archive("SelectedOne.cbz", "same start"),
            archive("Selected/Sub/Deep.cbz", "deeper"),
        )
        picker.choose(*elsewhere.toTypedArray())
        val controller = open()
        elsewhere.forEach { _ -> controller.run { addFile() } }
        val away = Files.createDirectories(files.resolve("Away"))
        elsewhere.forEachIndexed { index, path -> Files.move(path, away.resolve("$index.cbz")) }
        archive("Selected/Two.cbz", "2-1")
        val before = controller.idle().editions

        picker.choose(files.resolve("Selected"))
        val state = controller.run { addFolder() }
        controller.close()

        assertEquals("Added 1 chapter.", state.notice)
        assertEquals(before, state.editions.filter { edition -> edition.id in before.map { it.id } })
        assertEquals(listOf(listOf("Two")), state.editions.filter { edition -> edition.id !in before.map { it.id } }.map { e -> e.chapters.map { it.title } })
        assertEquals(emptyList(), integrityProblems(databasePath))
    }

    @Test
    fun linkInPlaceOfAFileAlreadyInTheFoldersSeriesIsSkippedAndTheRestIsAdded() = library {
        val one = archive("Selected/One.cbz", "1-1")
        archive("Selected/Two.cbz", "2-1")
        picker.choose(files.resolve("Selected"))
        val controller = open()
        val first = controller.run { addFolder() }
        Files.delete(one)
        Files.createSymbolicLink(one, archive("Elsewhere/One.cbz", "x"))
        archive("Selected/Three.cbz", "3-1")

        picker.choose(files.resolve("Selected"))
        val second = controller.run { addFolder() }
        controller.close()

        assertEquals("Added 1 chapter.", second.notice)
        assertEquals(first.editions.map { it.id }, second.editions.map { it.id })
        assertEquals(setOf("One", "Two", "Three"), second.chapters.mapTo(HashSet()) { it.title })
        assertEquals(first.chapters.mapTo(HashSet()) { it.id }, second.chapters.filter { it.title != "Three" }.mapTo(HashSet()) { it.id })
    }

    @Test
    fun folderIsRefusedWhenAChapterFolderOfItsSeriesNoLongerHasPages() = library {
        val one = folder("Selected/One", "1-1", "1-2")
        picker.choose(one)
        val controller = open()
        val added = controller.run { addFolder() }.chapters.single()
        val pages = listOf(one.resolve("1.png"), one.resolve("2.png"))
        pages.forEach { Files.move(it, it.resolveSibling("${it.fileName}.hidden")) }
        archive("Selected/Two.cbz", "2-1")
        val before = contentsWhileOpen(controller)

        picker.choose(files.resolve("Selected"))
        val refused = controller.run { addFolder() }
        val afterRefusal = contentsWhileOpen(controller)

        pages.forEach { Files.move(it.resolveSibling("${it.fileName}.hidden"), it) }
        picker.choose(files.resolve("Selected"))
        val retried = controller.run { addFolder() }
        controller.close()

        assertEquals("Renkan couldn't read “One”.", refused.notice)
        assertEquals(before, afterRefusal)
        assertEquals("Added 1 chapter.", retried.notice)
        assertEquals(listOf(added.id), retried.editions.single().chapters.filter { it.title == "One" }.map { it.id })
        assertEquals(setOf("grant-3"), grants.held)
    }

    @Test
    fun folderOfLooseImagesIsRefusedWhenAChapterFolderInsideItNoLongerHasPages() = library {
        val one = folder("Selected/One", "1-1", "1-2")
        picker.choose(one)
        val controller = open()
        val added = controller.run { addFolder() }.chapters.single()
        val pages = listOf(one.resolve("1.png"), one.resolve("2.png"))
        pages.forEach { Files.move(it, it.resolveSibling("${it.fileName}.hidden")) }
        Files.write(files.resolve("Selected/cover.jpg"), jpeg(600, 900))
        val before = contentsWhileOpen(controller)

        picker.choose(files.resolve("Selected"))
        val refused = controller.run { addFolder() }
        val afterRefusal = contentsWhileOpen(controller)

        pages.forEach { Files.move(it.resolveSibling("${it.fileName}.hidden"), it) }
        picker.choose(files.resolve("Selected"))
        val retried = controller.run { addFolder() }
        controller.close()

        assertEquals("Renkan couldn't read “One”.", refused.notice)
        assertEquals(before, afterRefusal)
        assertEquals("Already in your library.", retried.notice)
        assertEquals(listOf(added.id), retried.chapters.map { it.id })
        assertEquals(setOf("grant-3"), grants.held)
    }

    /** A CBZ whose second page cannot be inflated, so that page has no digest. */
    private fun Library.archiveWithUnreadablePage(relative: String, label: String): Path {
        val file = files.resolve(relative)
        Files.createDirectories(file.parent)
        val damaged = TestZip.Entry("2.png", png(800, 1200, "$label-2"), TestZip.DEFLATED, compressed = ByteArray(64) { 0x7f })
        Files.write(file, TestZip.archive(listOf(TestZip.Entry("1.png", png(800, 1200, "$label-1")), damaged)))
        return file
    }

    @Test
    fun chapterAddedWithAnUnreadablePageIsUnverifiedAtOnceAndAfterARescan() = library {
        picker.choose(archiveWithUnreadablePage("Original/Chapter 42.cbz", "a"))
        val controller = open()

        val added = controller.run { addFile() }.chapters.single()
        val (rescanned, _) = controller.runAnswering(false) { rescan() }
        controller.close()

        assertEquals(Unverified, added.availability)
        assertEquals(Unverified, rescanned.chapters.single().availability)
    }

    @Test
    fun chapterUpdatedToPagesWithoutDigestsIsUnverifiedAtOnceWhetherAddedRescannedOrRelinked() = library {
        val viaAdd = archive("Add/Chapter 1.cbz", "a1", "a2")
        val viaRescan = archive("Rescan/Chapter 2.cbz", "r1", "r2")
        val viaRelink = archive("Relink/Chapter 3.cbz", "l1", "l2")
        picker.choose(viaAdd, viaRescan, viaRelink)
        val controller = open()
        repeat(3) { controller.run { addFile() } }
        fun LibraryState.availabilityOf(title: String) = chapters.single { it.title == title }.availability

        archiveWithUnreadablePage("Add/Chapter 1.cbz", "a")
        picker.choose(viaAdd)
        val (updatedByAdd, askedOnAdd) = controller.runAnswering(true) { addFile() }

        archiveWithUnreadablePage("Rescan/Chapter 2.cbz", "r")
        val (updatedByRescan, askedOnRescan) = controller.runAnswering(true) { rescan() }

        val replacement = archiveWithUnreadablePage("Replacement/Chapter 3.cbz", "l")
        picker.choose(replacement)
        val relinkedId = updatedByRescan.chapters.single { it.title == "Chapter 3" }.id
        val (updatedByRelink, askedOnRelink) = controller.runAnswering(true) { relink(relinkedId) }

        val (rescanned, askedAgain) = controller.runAnswering(true) { rescan() }
        controller.close()

        assertEquals(listOf("Update changed chapters?"), askedOnAdd)
        assertEquals(Unverified, updatedByAdd.availabilityOf("Chapter 1"))
        assertEquals(listOf("Update changed chapters?"), askedOnRescan)
        assertEquals(Unverified, updatedByRescan.availabilityOf("Chapter 2"))
        assertEquals(Ready, updatedByRescan.availabilityOf("Chapter 3"))
        assertEquals(listOf("Use these pages?"), askedOnRelink)
        assertEquals(Unverified, updatedByRelink.availabilityOf("Chapter 3"))
        assertEquals(emptyList(), askedAgain)
        assertEquals(listOf(Unverified, Unverified, Unverified), listOf("Chapter 1", "Chapter 2", "Chapter 3").map(rescanned::availabilityOf))
    }

    @Test
    fun chapterWithUnreadablePagesIsUnverifiedAndRelinkingToItsOwnFileAsks() = library {
        val original = files.resolve("Original/Chapter 42.cbz")
        Files.createDirectories(original.parent)
        val damaged = TestZip.Entry("2.png", png(800, 1200, "b"), TestZip.DEFLATED, compressed = ByteArray(64) { 0x7f })
        Files.write(original, TestZip.archive(listOf(TestZip.Entry("1.png", png(800, 1200, "a")), damaged)))
        picker.choose(original)
        val controller = open()
        val added = controller.run { addFile() }.chapters.single()
        val before = contentsWhileOpen(controller)

        val (rescanned, askedOnRescan) = controller.runAnswering(true) { rescan() }
        picker.choose(original)
        val (relinked, askedOnRelink) = controller.runAnswering(false) { relink(added.id) }
        controller.close()

        assertEquals(emptyList(), askedOnRescan)
        assertEquals(Unverified, rescanned.chapters.single().availability)
        assertEquals("1 chapter has pages that can't be read, so it couldn't be fully checked.", rescanned.notice)
        assertEquals(listOf("Use these pages?"), askedOnRelink)
        assertNull(relinked.notice)
        assertEquals(before, contents())
    }

    @Test
    fun libraryThatCannotBeOpenedOffersNoActionAndNeverAsksForAFile() = library {
        rawExecute(databasePath, "PRAGMA application_id = ${0x524E4B4E}", "PRAGMA user_version = 99")
        picker.choose(archive("Original/Chapter 42.cbz", "a"), files.resolve("Original"))
        val controller = open()

        val loaded = controller.idle()
        controller.addFile()
        controller.addFolder()
        val state = controller.idle()
        controller.close()

        assertFalse(loaded.writable)
        assertEquals("Renkan can't open the library on this device.", state.notice)
        assertEquals(emptyList(), picker.asked)
        assertEquals(emptySet(), grants.held)
    }

    @Test
    fun actionCancelledBeforeItIsDispatchedEndsAndTheNextActionRuns() = library {
        val dispatcher = PausableDispatcher()
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        try {
            val controller = open(scope = scope)
            controller.idle()

            dispatcher.paused = true
            controller.addFile()
            controller.cancel()
            dispatcher.resume()
            val cancelled = withTimeoutOrNull(5_000) { controller.idle() }

            picker.choose(archive("Original/Chapter 42.cbz", "a"))
            val next = withTimeoutOrNull(10_000) { controller.run { addFile() } }
            controller.close()

            assertNotNull(cancelled, "the cancelled action should end")
            assertEquals(listOf("archive"), picker.asked)
            assertEquals("Added 1 chapter.", next?.notice)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun actionCancelledWhileWaitingForAnEarlierOneEndsAndTheNextActionRuns() = library {
        val startUp = CountDownLatch(1)
        val documents = object : LocalDocuments by PathDocuments() {
            override fun discardStagedCopies() = startUp.await()
        }
        val controller = open(documents)

        controller.addFile()
        val waiting = controller.state.value.activity
        controller.cancel()
        startUp.countDown()
        val cancelled = withTimeoutOrNull(5_000) { controller.idle() }

        picker.choose(archive("Original/Chapter 42.cbz", "a"))
        val next = withTimeoutOrNull(10_000) { controller.run { addFile() } }
        controller.close()

        assertEquals(Adding, waiting)
        assertNotNull(cancelled, "the cancelled action should end")
        assertEquals(listOf("archive"), picker.asked)
        assertEquals("Added 1 chapter.", next?.notice)
    }

    @Test
    fun cancellingWhileReadingLeavesNoChapterAndReleasesTheNewGrant() = library {
        picker.choose(archive("Original/Chapter 42.cbz", "a", "b", "c"))
        val documents = GatedDocuments()
        val controller = open(documents)
        controller.idle()

        controller.addFile()
        documents.entered.await()
        controller.cancel()
        val state = controller.idle()
        controller.close()

        assertEquals(emptyList(), state.editions)
        assertNull(state.notice)
        assertEquals(emptyList(), contents())
        assertEquals(emptySet(), grants.held)
        assertEquals(listOf("grant-1"), grants.released)
    }

    @Test
    fun cancellingWhileAQuestionIsOpenKeepsTheLibraryAndItsGrant() = library {
        picker.choose(archive("Original/Chapter 42.cbz", "a", "b", "c"))
        val controller = open()
        val added = controller.run { addFile() }.chapters.single()
        val before = contentsWhileOpen(controller)

        picker.choose(archive("Replacement/Chapter 42.cbz", "d", "e", "f"))
        controller.relink(added.id)
        controller.question()
        controller.cancel()
        val state = controller.idle()
        controller.close()

        assertNull(state.question)
        assertEquals(before, contents())
        assertEquals(setOf("grant-1"), grants.held)
        assertEquals(listOf("grant-2"), grants.released)
    }

    @Test
    fun cancellingRightAfterCommitKeepsTheChapterAndTheGrantItUses() = library {
        picker.choose(archive("Original/Chapter 42.cbz", "a", "b", "c"))
        lateinit var controller: LibraryController
        controller = open(afterCommit = {
            controller.cancel()
            yield()
        })

        val state = controller.run { addFile() }
        controller.close()

        assertEquals(listOf("Chapter 42"), state.chapters.map { it.title })
        assertEquals(setOf("grant-1"), grants.held)
        assertEquals(emptyList(), grants.released)
    }

    @Test
    fun restartReleasesGrantsLeftByAnInterruptedPickAndKeepsTheLibrary() = library {
        picker.choose(archive("Original/Chapter 42.cbz", "a", "b", "c"))
        val first = open()
        val added = first.run { addFile() }.chapters.single()
        first.close()
        grants.take("grant-left-by-a-killed-process")

        val second = open()
        val reopened = second.idle()
        second.close()

        assertEquals(added.copy(availability = ChapterAvailability.Unchecked), reopened.chapters.single())
        assertEquals(setOf("grant-1"), grants.held)
        assertEquals(listOf("grant-left-by-a-killed-process"), grants.released)
    }

    @Test
    fun startDiscardsCopiesStagedByAnInterruptedRunBeforeAnyAction() = library {
        val events = mutableListOf<String>()
        val documents = object : LocalDocuments by PathDocuments() {
            override fun discardStagedCopies() {
                synchronized(events) { events += "discard" }
            }
        }
        picker.choose(null)
        val controller = open(documents)

        controller.run {
            synchronized(events) { events += "pick" }
            addFile()
        }
        controller.close()

        assertEquals(listOf("discard", "pick"), events)
    }

    @Test
    fun actionStartedWhileAnotherRunsIsIgnoredAndOneStartedRightAfterRuns() = library {
        val chapter = archive("Original/Chapter 42.cbz", "a", "b", "c")
        picker.choose(chapter, chapter)
        val controller = open()
        controller.idle()

        controller.addFile()
        controller.addFolder()
        controller.idle()
        controller.addFile()
        val state = controller.idle()
        controller.close()

        assertEquals(listOf("archive", "archive"), picker.asked)
        assertEquals("Already in your library.", state.notice)
    }

    @Test
    fun cancelledPickChangesNothing() = library {
        picker.choose(null)
        val controller = open()

        val state = controller.run { addFolder() }
        controller.close()

        assertEquals(emptyList(), state.editions)
        assertNull(state.notice)
        assertEquals(emptySet(), grants.held)
    }

    @Test
    fun fileThatIsNotAChapterIsReportedAndItsGrantReleased() = library {
        val notes = files.resolve("notes.cbz")
        Files.write(notes, "not an archive".encodeToByteArray())
        picker.choose(notes)
        val controller = open()

        val state = controller.run { addFile() }
        controller.close()

        assertEquals("“notes.cbz” isn't a chapter Renkan can open.", state.notice)
        assertEquals(emptySet(), grants.held)
        assertNotEquals(emptyList(), grants.released)
    }

    private suspend fun Library.contentsWhileOpen(controller: LibraryController): List<String> {
        controller.idle()
        return withLibrary(databasePath) { it.contents() }
    }

    private fun Path.toRealPathOf(): String = parent.toRealPath().resolve(fileName).toString()
}
