package app.renkan.backup

import java.io.File
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * Replays files written by Aidoku's own backup code from generated content, when a local copy is
 * supplied. The list has one `<SHA-256>  <role>  <path>` per line, with paths relative to the list.
 * Without it the test checks nothing and says so. These files come from a Mac program around that code, not from the app.
 */
class PinnedAidokuBackupsTest {

    private val roles = setOf("json", "binary", "json-renamed-as-binary")

    private suspend fun supplied(): Map<String, BackupDecoding.AidokuDecoded>? {
        val list = System.getProperty("renkan.aidokuBackupList")
        if (list == null) {
            println("Pinned Aidoku backup replay skipped: no backups supplied")
            return null
        }
        val files = File(list).readLines().filter { it.isNotBlank() }.map { line ->
            val (digest, role, path) = line.split("  ", limit = 3)
            val bytes = File(File(list).absoluteFile.parentFile, path).readBytes()
            assertEquals(digest, MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }, "The backup for $role is another file")
            role to assertIs<BackupDecoding.AidokuDecoded>(BackupFile().decode { bytes.inputStream() }, role)
        }
        assertEquals(roles.sorted(), files.map { it.first }.sorted())
        return files.toMap()
    }

    @Test
    fun everyFileKeepsTheSeedsIdentities() = decoding {
        val files = supplied() ?: return@decoding
        val titles = listOf("book", "both", "loose", "caf\u00E9", "cafe\u0301").map { scoped(it) } + scoped("book", "fixture.b")
        val chapters = listOf("one", "two", "zero", "never").map { scoped("book") to it } + (scoped("book", "fixture.b") to "one")
        val history = listOf("one", "two", "zero", "never", "inserted").map { scoped("book") to it } + (scoped("removed") to "old")
        files.forEach { (role, file) ->
            val snapshot = file.snapshot
            fun <T> same(expected: List<T>, actual: List<T>) {
                assertEquals(expected.size, actual.size, role)
                assertEquals(expected.toSet(), actual.toSet(), role)
            }
            val chapterRows = snapshot.chapters!!
            val historyRows = snapshot.history!!
            same(titles, snapshot.manga!!.map { it.key })
            same(titles + scoped("", ""), snapshot.library!!.map { it.series })
            same(chapters, chapterRows.map { it.series to it.key })
            same(history, historyRows.map { it.series to it.chapterKey })
            assertTrue(chapterRows.all { it.volume == 0f }, "$role: an older restore turns a missing volume into 0")
            assertEquals(listOf("inserted", "never"), historyRows.filter { it.lastReadAt.isUnknown }.map { it.chapterKey }.sorted(), role)
            val orphan = historyRows.indexOfFirst { it.chapterKey == "old" }
            assertTrue(orphan in file.report.unresolved(BackupGroup.History), role)
            // Neither version writes settings, so nothing proves what was locked.
            assertTrue(file.excluded(BackupGroup.Library).all { BlockReason.LibraryLockUnknown in it }, role)
            assertTrue(file.excluded(BackupGroup.History).all { BlockReason.HistoryLockUnknown in it }, role)
        }
    }

    @Test
    fun renamingMovesTheSameBackupToTheOtherContainer() = decoding {
        val files = supplied() ?: return@decoding
        val before = files.getValue("json").snapshot
        val after = files.getValue("json-renamed-as-binary").snapshot
        assertEquals(listOf(AidokuContainer.Json, AidokuContainer.BinaryPlist), listOf(before, after).map { it.container })
        assertEquals(listOf("0.4.3", "0.4.3", "0.5"), listOf(before, after, files.getValue("binary").snapshot).map { it.version })
        assertNotEquals(before.name, after.name)
        assertEquals(before.manga, after.manga)
        fun chapters(snapshot: AidokuSnapshot) = snapshot.chapters!!.map { listOf(it.series, it.key, it.number, it.volume, it.uploadedAt?.epochMilliseconds) }
        assertEquals(chapters(before), chapters(after))
        assertEquals(before.trackers, after.trackers)
        assertEquals(before.categories, after.categories)
        assertEquals(before.history!!.map { it.lastReadAt.epochMilliseconds }, after.history!!.map { it.lastReadAt.epochMilliseconds })
        assertEquals(before.library!!.map { it.openedAt?.epochMilliseconds }, after.library!!.map { it.openedAt?.epochMilliseconds })
    }
}
