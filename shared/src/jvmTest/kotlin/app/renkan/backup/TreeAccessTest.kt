package app.renkan.backup

import app.renkan.catalog.PackageFormat
import app.renkan.library.LibraryController
import app.renkan.library.access.ChapterPicker
import app.renkan.library.access.PathDocuments
import app.renkan.library.access.TreeAccess
import app.renkan.library.access.TreeJournal
import app.renkan.library.access.TreePermissions
import app.renkan.library.storage.libraryTest
import java.nio.file.Files
import java.nio.file.Path
import java.util.Properties
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout

internal class TestTrees : TreePermissions {
    val reads = mutableSetOf<String>()
    val writes = mutableSetOf<String>()
    override fun held() = reads.toSet()
    override fun heldWrites() = writes.toSet()
    override fun takeTree(tree: String) {
        reads.add(tree)
        writes.add(tree)
    }
    override fun release(grant: String) { reads.remove(grant) }
    override fun releaseWrite(tree: String) { writes.remove(tree) }
}

class TreeAccessTest {
    private fun settings(tree: String) = Properties().apply { setProperty("tree", tree) }

    @Test
    fun replacementAndDisablingLeaveSharedChapterReadsAlone() = libraryTest { path ->
        val grants = TestTrees()
        val serial = Mutex()
        val journal = TreeJournal(Path.of(path))
        val access = TreeAccess(grants, journal, serial) { setOf("shared") }
        access.replace(settings("shared"))
        access.replace(settings("other"))
        assertEquals(setOf("shared", "other"), grants.reads)
        assertEquals(setOf("other"), grants.writes)
        access.replace(null)
        assertEquals(setOf("shared"), grants.reads)
        assertEquals(emptySet(), grants.writes)
    }

    @Test
    fun onlyTheCommittedChoiceOwnsAccessAfterAFailedSaveOrLostAcknowledgement() = libraryTest { path ->
        val grants = TestTrees()
        val journal = object : TreeJournal(Path.of(path)) {
            var fail = false
            var lost = false
            override fun save(settings: Properties) {
                if (fail) {
                    assertEquals(setOf("old", "new"), grants.writes)
                    if (lost) super.save(settings)
                    error("commit failed")
                }
                super.save(settings)
            }
        }
        val access = TreeAccess(grants, journal, Mutex()) { emptySet() }
        access.replace(settings("old"))
        journal.fail = true
        assertFailsWith<IllegalStateException> { access.replace(settings("new")) }
        assertEquals(setOf("old"), grants.reads)
        assertEquals(grants.reads, grants.writes)
        journal.lost = true
        assertFailsWith<IllegalStateException> { access.replace(settings("new")) }
        assertEquals(setOf("new"), grants.reads)
        assertEquals(grants.reads, grants.writes)
    }

    @Test
    fun unknownOwnersAndPendingLibraryPicksKeepTheirAccess() = libraryTest { path ->
        val grants = TestTrees()
        val serial = Mutex()
        val journal = TreeJournal(Path.of(path))
        var readable = false
        val access = TreeAccess(grants, journal, serial) {
            check(readable)
            setOf("pending")
        }
        grants.takeTree("orphan")
        access.settle()
        assertEquals(setOf("orphan"), grants.writes)
        readable = true
        Files.writeString(Path.of(path), "broken")
        access.settle()
        assertEquals(setOf("orphan"), grants.reads)
        journal.save(settings("orphan"))
        coroutineScope {
            serial.lock()
            grants.reads.add("pending")
            val pick = async(start = CoroutineStart.UNDISPATCHED) { access.replace(settings("new")) }
            assertFalse(pick.isCompleted)
            serial.unlock()
            pick.await()
        }
        assertEquals(setOf("pending", "new"), grants.reads)
        assertEquals(setOf("new"), grants.writes)
    }

    @Test
    fun startupKeepsTheScheduledTreeAndDropsOrphansByMode() = libraryTest { path ->
        val grants = TestTrees()
        grants.takeTree("schedule")
        grants.takeTree("orphan")
        grants.writes.add("write-only")
        Files.writeString(Path.of("$path.backup-tree"), "tree=schedule\n")
        val picker = object : ChapterPicker {
            override suspend fun pickArchive() = null
            override suspend fun pickFolder() = null
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val controller = LibraryController(path, PackageFormat.Apk, PathDocuments(), picker, grants, scope)
        try {
            withTimeout(10_000) { controller.state.first { it.loaded } }
            assertEquals(setOf("schedule"), grants.reads)
            assertEquals(setOf("schedule"), grants.writes)
        } finally {
            controller.close()
            scope.cancel()
        }
    }
}
