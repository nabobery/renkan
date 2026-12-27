package app.renkan.library

import app.renkan.backup.CountingDispatcher
import app.renkan.backup.until
import app.renkan.catalog.PackageFormat
import app.renkan.library.LibraryActivity.Adding
import app.renkan.library.LibraryActivity.Linking
import app.renkan.library.access.ChapterPicker
import app.renkan.library.access.GrantStore
import app.renkan.library.access.LocalDocument
import app.renkan.library.access.LocalDocuments
import app.renkan.library.access.PathDocuments
import app.renkan.library.index.ChapterIndex
import app.renkan.library.index.LocalChapterIndexer
import app.renkan.library.index.TestImages.png
import app.renkan.library.index.TestZip
import app.renkan.library.storage.ChapterId
import app.renkan.library.storage.EditionId
import app.renkan.library.storage.ImportFixture
import app.renkan.library.storage.ImportOutcome
import app.renkan.library.storage.ImportRecord
import app.renkan.library.storage.LibraryDatabase
import app.renkan.library.storage.integrityProblems
import app.renkan.library.storage.rawExecute
import app.renkan.library.storage.rows
import app.renkan.library.storage.withLibrary
import app.renkan.library.storage.withRawConnection
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Linking a file to a chapter of a title that came from a backup, as an action of the library: when it
 * may start, what it asks for, what it writes, and which grants it keeps.
 */
class LinkFilesTest {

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
            val path = answers.removeFirstOrNull() ?: return null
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
            scope: CoroutineScope = this.scope,
            afterCommit: suspend () -> Unit = {},
            database: (suspend (String) -> LibraryDatabase)? = null,
        ) = if (database == null) {
            LibraryController(databasePath, PackageFormat.Apk, documents, picker, grants, scope, LocalChapterIndexer(), afterCommit)
        } else {
            LibraryController(databasePath, PackageFormat.Apk, documents, picker, grants, scope, LocalChapterIndexer(), afterCommit, open = database)
        }

        /** A CBZ with one PNG page per label, so equal labels mean equal page bytes. */
        fun archive(relative: String, vararg labels: String): Path {
            val file = files.resolve(relative)
            Files.createDirectories(file.parent)
            val entries = labels.mapIndexed { index, label -> TestZip.Entry("${index + 1}.png", png(800, 1200, label), TestZip.DEFLATED) }
            Files.write(file, TestZip.archive(entries))
            return file
        }

        /**
         * A title in the library and a title outside it, both from a backup, with chapters that have
         * no pages. Returns the edition and chapters of the title in the library, and the edition of
         * the one outside it.
         */
        suspend fun seed(): Seeded {
            val member = ImportFixture.title(
                "/member", added = true,
                chapters = listOf(ImportFixture.chapter("/m1"), ImportFixture.chapter("/m2")),
            ).copy(shownTitle = "Member title")
            val outside = ImportFixture.title(
                "/outside", added = false,
                chapters = listOf(ImportFixture.chapter("/o1")),
            ).copy(shownTitle = "Outside title")
            val counts = mapOf(
                ImportRecord.Title to 1, ImportRecord.Nonmember to 1, ImportRecord.Chapter to 3,
            ).mapValues { mapOf(ImportOutcome.Stored to it.value) }
            withLibrary(databasePath) { db ->
                db.write {
                    it.imports.restoreFresh(
                        ImportFixture.attempt(),
                        ImportFixture.restore(listOf(member, outside), counts, categories = emptyList()),
                        ImportFixture.at,
                    )
                }
            }
            return withLibrary(databasePath) { db ->
                db.read { reader ->
                    val editions = reader.series().flatMap { series -> reader.editions(series.id) }
                    fun keyOf(id: EditionId) = reader.imports.title(id)?.facts?.seriesKey
                    val inLibrary = editions.single { keyOf(it.id) == "/member" }
                    val keptOutside = editions.single { keyOf(it.id) == "/outside" }
                    Seeded(inLibrary.id, reader.chapters(inLibrary.id).map { it.id }, keptOutside.id)
                }
            }
        }

        fun snapshot(): List<String> = withRawConnection(databasePath) { connection ->
            SNAPSHOT_TABLES.flatMap { table -> connection.rows("SELECT * FROM $table ORDER BY rowid").map { "$table $it" } }
        }
    }

    private class Seeded(val editionId: EditionId, val chapterIds: List<ChapterId>, val outsideId: EditionId)

    private fun library(test: suspend Library.() -> Unit) {
        val root = Files.createTempDirectory("renkan-link")
        val library = Library(root)
        try {
            runBlocking { withTimeout(60_000) { library.test() } }
        } finally {
            library.scope.cancel()
            root.toFile().deleteRecursively()
        }
    }

    private suspend fun LibraryController.idle(): LibraryState =
        state.first { it.loaded && it.activity == null && !it.savingEditionChange }

    /** The chapters of the seeded title in the library, as the listing shows them. */
    private suspend fun LibraryController.memberChapters(): List<LibraryChapter> =
        idle().editions.single { it.seriesTitle == "Member title" }.chapters

    @Test
    fun aListingBeingUpdatedCannotAuthorizeALink() {
        val shown = LibraryState(loaded = true, categoriesCurrent = true, listingVersion = 7)
        assertTrue(shown.agreesToListing(7))
        assertFalse(shown.copy(updatingPrivacy = true).agreesToListing(7))
        assertFalse(shown.copy(updatingRestore = true).agreesToListing(7))
        assertFalse(shown.copy(categoriesCurrent = false).agreesToListing(7))
        assertFalse(shown.copy(loaded = false).agreesToListing(7))
        assertFalse(shown.agreesToListing(6))
    }

    @Test
    fun linkingIsAnActionThatIsRefusedWhileAnotherRuns() = library {
        val seeded = seed()
        val gated = GatedDocuments()
        val controller = open(gated)
        picker.choose(archive("Later/Ch. 9.cbz", "9"))
        controller.idle()
        val chapter = controller.memberChapters().first()

        controller.addFile()
        gated.entered.await()
        picker.choose(archive("Linked/Chapter 1.cbz", "1", "2"))
        controller.linkFile(chapter, hiddenCategory = null, controller.state.value.listingVersion, Agreement())
        val refused = controller.state.value
        gated.gate.complete(Unit)
        val after = controller.idle()
        val binding = withLibrary(databasePath) { db -> db.read { it.chapterBinding(seeded.chapterIds.first()) } }
        val revisions = withLibrary(databasePath) { db -> db.read { it.manifestRevisions(seeded.chapterIds.first()) } }
        controller.close()

        // A link that cannot start asks for no file and writes nothing.
        assertEquals(Adding, refused.activity)
        assertEquals(listOf("archive"), picker.asked)
        assertEquals("Added 1 chapter.", after.notice)
        assertNull(binding)
        assertTrue(revisions.isEmpty())
        assertEquals(listOf(1), after.editions.single { it.seriesTitle == "Ch. 9" }.chapters.map { it.pageCount })
        assertEquals(emptyList(), integrityProblems(databasePath))
    }

    @Test
    fun linkingWritesNothingOnceClosingBegan() = library {
        val seeded = seed()
        val controller = open()
        val chapter = controller.memberChapters().first()
        controller.idle()
        val before = snapshot()

        val closing = controller.closeInBackground()
        withTimeout(10_000) { closing.join() }
        picker.choose(archive("Linked/Chapter 1.cbz", "1"))
        controller.linkFile(chapter, hiddenCategory = null, 1, Agreement())

        assertEquals(emptyList(), picker.asked)
        assertEquals(before, snapshot())
        assertTrue(withLibrary(databasePath) { db -> db.read { it.manifestRevisions(seeded.chapterIds.first()) } }.isEmpty())
        assertEquals(emptyList(), integrityProblems(databasePath))
    }

    @Test
    fun linkingRefusesAListingThatChangedBeforeItRan() = library {
        val seeded = seed()
        val controller = open()
        val listed = controller.idle()
        val chapter = controller.memberChapters().first()
        picker.choose(archive("Linked/Chapter 1.cbz", "1"))
        val before = snapshot()

        controller.linkFile(chapter, hiddenCategory = null, listed.listingVersion - 1, Agreement())
        val refused = controller.state.first { it.notice != null }
        controller.close()

        assertEquals("The library changed, so the chapter wasn't linked. Try again.", refused.notice)
        assertEquals(before, snapshot())
        assertEquals(listOf("grant-1"), grants.released)
        assertTrue(withLibrary(databasePath) { db -> db.read { it.manifestRevisions(seeded.chapterIds.first()) } }.isEmpty())
        assertEquals(emptyList(), integrityProblems(databasePath))
    }

    /**
     * The window that showed the chapter closes while the link waits to run, which ends the agreement
     * it was asked under. The write checks it again and refuses, so nothing is linked.
     */
    @Test
    fun linkingRefusesAnAgreementThatEndedBeforeTheWrite() = library {
        val seeded = seed()
        val tasks = CountingDispatcher()
        val published = CoroutineScope(SupervisorJob() + tasks)
        val controller = open(scope = published)
        try {
            val listed = controller.idle()
            val chapter = controller.memberChapters().first()
            picker.choose(archive("Linked/Chapter 1.cbz", "1"))
            val before = snapshot()
            val agreement = Agreement()
            // Accepted here, then held, so the agreement ends before the link runs.
            tasks.hold()
            controller.linkFile(chapter, hiddenCategory = null, listed.listingVersion, agreement)
            until { !tasks.isIdle }
            agreement.end()
            tasks.release()
            val after = controller.idle()

            assertEquals("The library changed, so the chapter wasn't linked. Try again.", after.notice)
            assertEquals(before, snapshot())
            assertTrue(withLibrary(databasePath) { db -> db.read { it.manifestRevisions(seeded.chapterIds.first()) } }.isEmpty())
            assertEquals(emptyList(), integrityProblems(databasePath))
        } finally {
            controller.close()
            published.cancel()
        }
    }

    @Test
    fun cancellingWhileTheFileIsIndexedReleasesTheNewGrantAndKeepsTheOneItsBindingUses() = library {
        val seeded = seed()
        // A chapter of an ordinary edition, so one grant belongs to a committed binding already.
        picker.choose(archive("Own/Ch. 1.cbz", "own"))
        val plain = open()
        plain.idle()
        plain.addFile()
        plain.idle()
        plain.close()
        val committed = withLibrary(databasePath) { db -> db.read { it.localFileBindings() }.mapNotNull { it.grantReference } }
        assertEquals(listOf("grant-1"), committed)

        val gated = GatedDocuments()
        val controller = open(gated)
        try {
            val chapter = controller.memberChapters().first()
            val before = snapshot()
            picker.choose(archive("Linked/Chapter 1.cbz", "1"))
            controller.linkFile(chapter, hiddenCategory = null, controller.state.value.listingVersion, Agreement())
            gated.entered.await()
            // The link registers itself as the running action, which is what closing waits for.
            assertEquals(Linking, controller.state.value.activity)
            controller.cancel()
            controller.idle()

            // Nothing reached the writer: the grant taken for the chosen file is released, and the
            // one its committed binding uses is kept.
            assertEquals(setOf("grant-1"), grants.held)
            assertEquals(listOf("grant-2"), grants.released)
            assertEquals(before, snapshot())
            assertTrue(withLibrary(databasePath) { db -> db.read { it.manifestRevisions(seeded.chapterIds.first()) } }.isEmpty())
            assertEquals(emptyList(), integrityProblems(databasePath))
        } finally {
            gated.gate.complete(Unit)
            controller.close()
        }
    }

    @Test
    fun aFailureBeforeTheWriteReleasesTheNewGrant() = library {
        val seeded = seed()
        // The start of an archive only, which is refused as a chapter before anything is written.
        val broken = files.resolve("Linked/Broken.cbz")
        Files.createDirectories(broken.parent)
        Files.write(broken, TestZip.archive(listOf(TestZip.Entry("1.png", png(4, 4)))).copyOf(40))
        val controller = open()
        picker.choose(broken)
        val chapter = controller.memberChapters().first()
        val before = snapshot()

        controller.linkFile(chapter, hiddenCategory = null, controller.state.value.listingVersion, Agreement())
        val refused = controller.state.first { it.notice != null }
        controller.close()

        assertEquals("“Broken.cbz” isn't a chapter Renkan can open.", refused.notice)
        assertTrue(grants.held.isEmpty())
        assertEquals(listOf("grant-1"), grants.released)
        assertEquals(before, snapshot())
        assertTrue(withLibrary(databasePath) { db -> db.read { it.manifestRevisions(seeded.chapterIds.first()) } }.isEmpty())
        assertEquals(emptyList(), integrityProblems(databasePath))
    }

    @Test
    fun aFailureAfterTheWriteKeepsTheNewGrant() = library {
        val seeded = seed()
        val controller = open(afterCommit = { throw IOException("The platform could not keep the new access.") })
        picker.choose(archive("Linked/Chapter 1.cbz", "1", "2"))
        val chapter = controller.memberChapters().first()
        controller.idle()

        controller.linkFile(chapter, hiddenCategory = null, controller.state.value.listingVersion, Agreement())
        val after = controller.state.first { it.notice != null }
        controller.close()

        assertNotNull(after.notice)
        // What committed stays, and the grant it uses is kept.
        val binding = withLibrary(databasePath) { db -> db.read { it.chapterBinding(seeded.chapterIds.first()) } }
        val revisions = withLibrary(databasePath) { db -> db.read { it.manifestRevisions(seeded.chapterIds.first()) } }
        assertEquals(seeded.chapterIds.first(), binding?.chapterId)
        assertEquals(1, revisions.single().revision)
        assertEquals(setOf("grant-1"), grants.held)
        assertEquals(emptyList(), grants.released)
        assertEquals(emptyList(), integrityProblems(databasePath))
    }

    /**
     * A read of the bindings that fails leaves the outcome unknown, so nothing is released and the
     * person keeps every grant the platform gave. The write itself cannot store anything either.
     */
    @Test
    fun anUnreadableOutcomeKeepsEveryGrant() = library {
        seed()
        val controller = open()
        try {
            val chapter = controller.memberChapters().first()
            rawExecute(databasePath, "ALTER TABLE local_file_binding RENAME TO bindings_away")
            picker.choose(archive("Linked/Chapter 1.cbz", "1"))

            controller.linkFile(chapter, hiddenCategory = null, controller.state.value.listingVersion, Agreement())
            val after = controller.state.first { it.notice != null }

            assertEquals("Renkan couldn't confirm whether the chapter was linked. Check the library before linking again.", after.notice)
            assertEquals(setOf("grant-1"), grants.held)
            assertEquals(emptyList(), grants.released)
            rawExecute(databasePath, "ALTER TABLE bindings_away RENAME TO local_file_binding")
            assertTrue(withLibrary(databasePath) { db -> db.read { it.localFileBindings() } }.isEmpty())
            assertEquals(emptyList(), integrityProblems(databasePath))
        } finally {
            controller.close()
        }
    }

    private class LinkDriver : androidx.sqlite.SQLiteDriver {
        var failCommit = false
        var failRead = false
        var failBeforeCommit = false
        override fun open(fileName: String): androidx.sqlite.SQLiteConnection {
            val db = androidx.sqlite.driver.bundled.BundledSQLiteDriver().open(fileName)
            return object : androidx.sqlite.SQLiteConnection by db {
                override fun prepare(sql: String): androidx.sqlite.SQLiteStatement {
                    if (failRead && sql == "BEGIN DEFERRED") throw IOException("Read unavailable")
                    val statement = db.prepare(sql)
                    if (sql != "COMMIT" || !failCommit) return statement
                    failCommit = false
                    return object : androidx.sqlite.SQLiteStatement by statement {
                        override fun step(): Boolean {
                            if (!failBeforeCommit) statement.step()
                            throw IOException("Commit outcome unavailable")
                        }
                    }
                }
            }
        }
    }

    @Test
    fun aCommitResponseFailureReadsBackTheCommittedLink() = linkWriteFailure(committed = true, unreadable = false)

    @Test
    fun aWriteFailureReadsBackTheAbsentLink() = linkWriteFailure(committed = false, unreadable = false)

    @Test
    fun aWriteFailureWithUnreadableOutcomeDoesNotClaimFailure() = linkWriteFailure(committed = true, unreadable = true)

    private fun linkWriteFailure(committed: Boolean, unreadable: Boolean) = library {
        val seeded = seed()
        val driver = LinkDriver()
        val controller = open(database = { LibraryDatabase.open(it, driver, PackageFormat.Apk) })
        try {
            val chapter = controller.memberChapters().first()
            picker.choose(archive("Linked/Chapter.cbz", "1"))
            driver.failBeforeCommit = !committed
            driver.failCommit = true
            driver.failRead = unreadable
            controller.linkFile(chapter, null, controller.state.value.listingVersion, Agreement())
            val after = controller.state.first { it.activity == null && it.notice != null }
            assertEquals(when {
                unreadable -> "Renkan couldn't confirm whether the chapter was linked. Check the library before linking again."
                committed -> "Linked 1 chapter."
                else -> "The chapter wasn't linked."
            }, after.notice)
            assertEquals(if (committed || unreadable) setOf("grant-1") else emptySet(), grants.held)
            driver.failRead = false
            assertEquals(committed, controller.openDatabase().read { it.chapterBinding(seeded.chapterIds.first()) != null })
        } finally {
            driver.failRead = false
            controller.close()
        }
    }

    @Test
    fun anUnavailableOutsideChapterCanBeRelinked() = library {
        val seeded = seed()
        val file = archive("Linked/Outside.cbz", "1", "2")
        val replacement = archive("Replacement.cbz", "1", "2")
        val controller = open()
        try {
            val listed = controller.idle()
            val chapter = assertNotNull(controller.outsideDetails(seeded.outsideId, null, 0)).chapters.rows.single()
            picker.choose(file)
            controller.linkFile(chapter, null, listed.listingVersion, Agreement())
            controller.state.first { it.notice == "Linked 1 chapter." }
            Files.delete(file)
            controller.rescan()
            controller.state.first { it.activity == null && it.notice?.contains("can't be opened") == true }
            assertEquals(ChapterAvailability.Unavailable, assertNotNull(controller.outsideDetails(seeded.outsideId, null, 0)).chapters.rows.single().availability)
            picker.choose(replacement)
            controller.relink(chapter.id)
            controller.state.first { it.activity == null && it.notice?.startsWith("Relinked") == true }
            assertEquals(ChapterAvailability.Ready, assertNotNull(controller.outsideDetails(seeded.outsideId, null, 0)).chapters.rows.single().availability)
        } finally { controller.close() }
    }

    @Test
    fun rescanChecksALinkedChapterOfATitleInTheLibrary() = library {
        val seeded = seed()
        val file = archive("Linked/Chapter 1.cbz", "1", "2")
        val controller = open()
        picker.choose(file)
        val listed = controller.idle()
        controller.linkFile(controller.memberChapters().first(), hiddenCategory = null, listed.listingVersion, Agreement())
        val linked = controller.state.first { it.notice == "Linked 1 chapter." }
        assertEquals(listOf(2, 0), linked.editions.single().chapters.map { it.pageCount })

        // The file now holds other pages, so a check of the linked chapter finds them.
        archive("Linked/Chapter 1.cbz", "1", "2", "3")
        val (after, asked) = controller.runAnswering(true) { rescan() }
        controller.close()

        assertEquals(listOf("Update changed chapters?"), asked)
        assertEquals("Updated 1 chapter.", after.notice)
        val revisions = withLibrary(databasePath) { db -> db.read { it.manifestRevisions(seeded.chapterIds.first()) } }
        assertEquals(listOf(1, 2), revisions.map { it.revision })
        assertEquals(emptyList(), integrityProblems(databasePath))
    }

    @Test
    fun rescanChecksALinkedChapterOfATitleOutsideTheLibrary() = library {
        val seeded = seed()
        val file = archive("Linked/Outside.cbz", "1", "2")
        val controller = open()
        picker.choose(file)
        val listed = controller.idle()
        val outside = assertNotNull(controller.outsideDetails(seeded.outsideId, hiddenCategory = null, page = 0))
        val chapter = outside.chapters.rows.single()

        controller.linkFile(chapter, hiddenCategory = null, listed.listingVersion, Agreement())
        val linked = controller.state.first { it.notice == "Linked 1 chapter." }
        // A title outside the library stays outside, and its chapter now has pages.
        assertEquals(listOf("Member title"), linked.editions.map { it.seriesTitle })
        assertEquals(1, linked.outside.visible)
        assertEquals(2, assertNotNull(controller.outsideDetails(seeded.outsideId, null, 0)).chapters.rows.single().pageCount)

        archive("Linked/Outside.cbz", "1", "2", "3")
        val (after, asked) = controller.runAnswering(true) { rescan() }
        controller.close()

        assertEquals(listOf("Update changed chapters?"), asked)
        assertEquals("Updated 1 chapter.", after.notice)
        val revisions = withLibrary(databasePath) { db -> db.read { it.manifestRevisions(chapter.id) } }
        assertEquals(listOf(1, 2), revisions.map { it.revision })
        assertEquals(emptyList(), integrityProblems(databasePath))
    }

    @Test
    fun aLinkedChapterOfATitleOutsideTheLibraryTakesMarksBeforeItIsOpened() = library {
        val seeded = seed()
        val controller = open()
        picker.choose(archive("Linked/Outside.cbz", "1", "2"))
        val listed = controller.idle()
        val outside = assertNotNull(controller.outsideDetails(seeded.outsideId, hiddenCategory = null, page = 0))
        controller.linkFile(outside.chapters.rows.single(), hiddenCategory = null, listed.listingVersion, Agreement())
        val linked = controller.state.first { it.notice == "Linked 1 chapter." }
        val shown = assertNotNull(controller.outsideDetails(seeded.outsideId, null, 0)).chapters.rows.single()
        assertNotNull(shown.revision)

        // Marking it read needs its edition, although the Outside window shows it and nothing opened it.
        controller.markRead(shown)
        val read = controller.state.first { it.listingVersion > linked.listingVersion }
        val completed = withLibrary(databasePath) { db -> db.read { it.readingProgress(shown.id).completed } }
        val marked = assertNotNull(controller.outsideDetails(seeded.outsideId, null, 0)).chapters.rows.single()
        controller.markUnread(marked)
        controller.state.first { it.listingVersion > read.listingVersion }
        controller.close()

        val progress = withLibrary(databasePath) { db -> db.read { it.readingProgress(shown.id) } }

        assertTrue(completed)
        assertEquals(1, progress.generation)
        assertNull(progress.position)
        assertEquals(emptyList(), integrityProblems(databasePath))
    }

    @Test
    fun aLinkNoticeNamesNoImportedTitleChapterOrBackupKey() = library {
        seed()
        val own = archive("Own/Ch. 1.cbz", "1")
        val controller = open()
        picker.choose(own)
        controller.addFile()
        // The listing the link is asked from, once the added chapter has a file of its own.
        val listed = controller.idle()
        val chapters = controller.memberChapters()
        picker.choose(archive("Linked/Chapter 1.cbz", "1"), own, archive("Linked/Chapter 2.cbz", "1"))
        controller.linkFile(chapters.first(), hiddenCategory = null, listed.listingVersion, Agreement())
        val linked = controller.state.first { it.notice == "Linked 1 chapter." }
        // The chosen file already belongs to another chapter.
        controller.linkFile(chapters.last(), hiddenCategory = null, linked.listingVersion, Agreement())
        val refused = controller.state.first { it.notice == "This chapter can't be linked." }
        // The listing that showed the chapter is no longer the one it agreed to.
        controller.linkFile(chapters.last(), hiddenCategory = null, 0, Agreement())
        val changed = controller.state.first { it.notice == "The library changed, so the chapter wasn't linked. Try again." }
        controller.close()

        val notices = listOf(linked, refused, changed).map { assertNotNull(it.notice) }
        assertEquals(
            listOf(
                "Linked 1 chapter.",
                "This chapter can't be linked.",
                "The library changed, so the chapter wasn't linked. Try again.",
            ),
            notices,
        )
        for (notice in notices) {
            for (secret in listOf("/member", "/m1", "Member title", "Name of /m1", "/outside", "7")) {
                assertFalse(secret in notice, "$notice names $secret")
            }
        }
    }

    /** Runs [action], answering every question it asks with [answer]. Returns the end state and the titles asked. */
    private suspend fun LibraryController.runAnswering(answer: Boolean, action: LibraryController.() -> Unit): Pair<LibraryState, List<String>> =
        coroutineScope {
            idle()
            val asked = mutableListOf<String>()
            val answering = launch {
                state.mapNotNull { it.question }.collect { question ->
                    synchronized(asked) { asked += question.title }
                    question.answer(answer)
                }
            }
            action()
            val end = idle()
            answering.cancel()
            end to synchronized(asked) { asked.toList() }
        }
}

/** Every table a link, a rescan or a mark could write, to show what one of them left untouched. */
private val SNAPSHOT_TABLES = listOf(
    "imported_edition", "imported_chapter", "series", "edition", "chapter",
    "local_file_binding", "manifest_revision", "page", "reading_progress", "chapter_completion", "reading_history",
)
