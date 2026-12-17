package app.renkan.backup

import app.renkan.backup.AndroidBackupApp.Komikku
import app.renkan.backup.AndroidBackupApp.Mihon
import java.io.File
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Replays backups made by the pinned apps from generated content, when a local copy is supplied. Pass
 * the directory the paths are relative to and a list with one `<SHA-256>  <role>  <path>` per line.
 * The building guide describes the roles. Without both properties the test checks nothing and says so.
 */
class PinnedBackupsTest {

    private class Backup(val role: String, val digest: String, val bytes: ByteArray)

    private val roles = setOf(
        "mihon-seed", "mihon-seed-again", "komikku-seed", "komikku-seed-again", "instances", "cut",
        "mihon-clean", "mihon-instances", "mihon-later", "mihon-replay",
        "komikku-clean", "komikku-instances", "komikku-later", "komikku-replay",
    )

    private fun supplied(): Map<String, ByteArray>? {
        val directory = System.getProperty("renkan.backupDirectory")
        val list = System.getProperty("renkan.backupList")
        if (directory == null && list == null) {
            println("Pinned backup replay skipped: no backups supplied")
            return null
        }
        if (directory == null || list == null) fail("Supply both renkan.backupDirectory and renkan.backupList")
        val backups = File(list).readLines().filter { it.isNotBlank() }.map { line ->
            val (digest, role, path) = line.split("  ", limit = 3)
            val file = File(directory, path)
            if (!file.isFile) fail("The backup for $role is missing")
            val bytes = file.readBytes()
            val actual = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
            assertEquals(digest, actual, "The backup for $role is another file")
            Backup(role, digest, bytes)
        }
        assertEquals(roles.sorted(), backups.map { it.role }.sorted())
        val digests = backups.filter { it.role != "mihon-seed-again" }.map { it.digest }
        assertEquals(digests.distinct(), digests, "One backup has two roles")
        return backups.associate { it.role to it.bytes }
    }

    private suspend fun read(bytes: ByteArray, app: AndroidBackupApp? = null): BackupDecoding = CompressedBackup().decode(app) { bytes.inputStream() }

    private suspend fun Map<String, ByteArray>.snapshot(role: String, app: AndroidBackupApp? = null): ImportSnapshot {
        val result = assertIs<BackupDecoding.Decoded>(read(getValue(role), app), role)
        assertEquals(emptyList(), result.report.ambiguities, role)
        assertEquals(BlockedRecords(emptyMap(), emptyMap(), emptyMap(), emptySet()), result.report.blocked, role)
        assertTrue(result.report.losses.none { it.reason == LossReason.Unrecognised || it.reason == LossReason.OlderFormat }, "$role: ${result.report.losses}")
        return result.snapshot
    }

    private fun ImportSnapshot.all(): List<Pair<ImportedSeries, ImportedChapter>> = series.flatMap { one -> one.chapters.map { one to it } }

    private fun ImportSnapshot.one(local: Boolean, edition: String, name: String): ImportedChapter =
        all().single { (series, chapter) ->
            (series.key.source as ImportedSourceKey.Numbered).isLocalFiles == local && edition in series.title.value && name in chapter.name
        }.second

    private fun page(index: Long, isWritten: Boolean = true) = Stated(ImportedPage(index, PageBase.Zero), isWritten)

    @Test
    fun everyBackupDecodesAsItsAppOrAsksAndTheCutOneIsRefused() = decoding {
        val backups = supplied() ?: return@decoding
        val asks = setOf("komikku-clean", "komikku-instances", "komikku-later", "komikku-replay")
        val counts = mapOf("clean" to (2 to 9), "replay" to (2 to 9), "instances" to (5 to 12), "later" to (5 to 12))
        backups.forEach { (role, bytes) ->
            val unnamed = read(bytes)
            when (role) {
                "cut" -> AndroidBackupApp.entries.plus(null).forEach { assertEquals(BackupDecoding.Refused(BackupProblem.CompressedTruncated), read(bytes, it)) }
                in asks -> assertEquals(BackupDecoding.SourceAppNeeded(setOf(AppEvidence.SyncFields)), unnamed, role)
                "instances" -> assertEquals(null, assertIs<BackupDecoding.Decoded>(unnamed).snapshot.app)
                else -> assertEquals(if (role.startsWith("mihon")) Mihon else Komikku, assertIs<BackupDecoding.Decoded>(unnamed, role).snapshot.app, role)
            }
            counts[role.substringAfter('-', "")]?.let { (series, chapters) ->
                val snapshot = backups.snapshot(role, if (role in asks) Komikku else null)
                assertEquals(series to chapters, snapshot.series.size to snapshot.all().size, role)
            }
        }
        println("Pinned backups replayed: ${backups.size - 1} decoded, 1 refused")
    }

    @Test
    fun expandedLibrariesKeepEveryIdentityAndReadingState() = decoding {
        val backups = supplied() ?: return@decoding
        for (role in listOf("mihon-seed", "mihon-seed-again", "komikku-seed", "komikku-seed-again")) {
            val snapshot = backups.snapshot(role)
            val chapters = snapshot.all()
            assertEquals(7, snapshot.series.map { it.key }.toSet().size, role)
            assertEquals(20, chapters.map { (series, chapter) -> series.key to chapter.key }.toSet().size, role)
            assertEquals(20, chapters.size, role)
            assertEquals(3, snapshot.series.count { (it.key.source as ImportedSourceKey.Numbered).isLocalFiles }, role)
            assertEquals(1, snapshot.series.count { !it.isInLibrary.value }, role)
            assertEquals(if (role.startsWith("mihon")) 5 else 4, chapters.count { it.second.isRead.value }, role)
            assertEquals(2, chapters.count { it.second.isBookmarked.value }, role)

            val server = snapshot.one(local = false, edition = "Standard", name = "Ch. 43")
            assertEquals(Stated(5.0f, true), server.number, role)
            assertEquals(Stated(true, true), server.isRead, role)
            assertEquals(page(2), server.lastPage, role)
            val a = snapshot.one(local = true, edition = "Standard", name = "Translation A")
            val b = snapshot.one(local = true, edition = "Standard", name = "Translation B")
            assertEquals(listOf(42f, 42f), listOf(a, b).map { it.number.value }, role)
            assertEquals(listOf(true, false), listOf(a, b).map { it.isRead.value }, role)
            assertTrue(a.key != b.key, role)
            val extra = snapshot.one(local = true, edition = "Standard", name = "42.5")
            assertEquals(42.5f, extra.number.value, role)
            assertEquals(Stated(true, true), extra.isBookmarked, role)
            val collector = snapshot.one(local = true, edition = "Collector", name = "Ch. 42")
            assertEquals(42f, collector.number.value, role)
            assertEquals(false, collector.isRead.value, role)
            assertEquals(page(1), collector.lastPage, role)

            assertEquals(listOf("Fixture Hidden", "Fixture Reading"), snapshot.categories.map { it.name }.sorted(), role)
            assertEquals(listOf(listOf(0L), listOf(1L)), snapshot.series.map { it.categoryOrders }.filter { it.isNotEmpty() }.sortedBy { it.first() }, role)
            val hidden = snapshot.categories.single { it.name == "Fixture Hidden" }
            assertEquals(Stated(role.startsWith("komikku"), role.startsWith("komikku")), hidden.isHidden, role)
        }
    }

    @Test
    fun reExportsDifferOnlyWhereThePinnedInventorySaysSo() = decoding {
        val backups = supplied() ?: return@decoding
        assertTrue(backups.getValue("mihon-seed").contentEquals(backups.getValue("mihon-seed-again")))
        val mihon = compareSnapshots(backups.snapshot("mihon-seed"), backups.snapshot("mihon-seed-again"))
        assertEquals(SnapshotComparison(emptyList(), emptyList(), savedSearchesDiffer = false, feedsDiffer = false), mihon)

        val before = backups.snapshot("komikku-seed")
        val after = backups.snapshot("komikku-seed-again")
        val comparison = compareSnapshots(before, after)
        val counts = comparison.differences.groupingBy { (it.record::class.simpleName ?: "") to it.field }.eachCount()
        assertEquals<Map<Pair<String, String?>, Int>>(
            mapOf(
                ("Source" to "name") to 3,
                ("Series" to "changedAt") to 7,
                ("Series" to "membershipChangedAt") to 3,
                ("Series" to "version") to 2,
                ("Chapter" to "changedAt") to 6,
            ),
            counts,
        )
        assertEquals(false, comparison.savedSearchesDiffer)
        val search = after.savedSearches.single()
        assertEquals("Fixture saved search" to "Renkan Fixture Seed", search.name to search.query.value)
        assertTrue(search.filters.value.isNotBlank())

        val known = before.sourceLabels().associate { it.source to it.text }
        assertTrue(before.sourceLabels().all { it.origin == SourceLabel.Origin.Backup && it.text.isNotBlank() })
        val alone = after.sourceLabels()
        assertEquals(3, alone.count { it.origin == SourceLabel.Origin.ExactId && it.text == it.source.exactText })
        val labelled = after.sourceLabels(known)
        assertEquals(3, labelled.count { it.origin == SourceLabel.Origin.LastKnown })
        assertEquals(known, labelled.associate { it.source to it.text })
    }

    @Test
    fun sourcesWithOnePathStayApart() = decoding {
        val backups = supplied() ?: return@decoding
        val snapshot = backups.snapshot("instances")
        assertEquals(3, snapshot.series.map { it.key.source }.toSet().size)
        assertEquals(1, snapshot.series.map { it.key.key }.toSet().size)
        assertEquals(3, snapshot.series.map { it.key }.toSet().size)
        assertEquals(setOf(42f), snapshot.all().map { it.second.number.value }.toSet())
        assertTrue(snapshot.all().all { it.second.isRead.isWritten && it.second.isBookmarked.isWritten })
        assertEquals(3, snapshot.sourceLabels().count { it.origin == SourceLabel.Origin.Backup })
    }
}
