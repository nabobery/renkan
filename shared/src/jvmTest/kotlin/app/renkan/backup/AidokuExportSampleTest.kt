package app.renkan.backup

import app.renkan.catalog.ProtoWriter
import app.renkan.library.storage.ExportScope
import app.renkan.library.storage.exportLimits
import app.renkan.library.storage.libraryTest
import app.renkan.library.storage.seed
import app.renkan.library.storage.withLibrary
import app.renkan.reader.ResourceBudget
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.listDirectoryEntries
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Set RENKAN_EXPORT_SAMPLES=1 to keep synthetic files for recipient restore and replay checks. */
class AidokuExportSampleTest {
    private val created = 1_700_000_000_123L
    private val added = 1_690_000_000_456L
    private val read = 1_699_000_000_789L
    private val readOutside = 1_698_000_000_250L

    private fun ProtoWriter.sample() {
        source(42, "Sample source")
        category("Reading", 1)
        category("漫画の棚", 2)
        category("Caf\u00e9", 3)
        category("Cafe\u0301", 4)
        category("Unused", 5)
        series(42, "/series/favourite") {
            text(3, "Sample favourite"); varint(8, 1); varint(13, added)
            varint(17, 1); varint(17, 2); varint(17, 3); varint(17, 4)
            chapter("/c/1", "Chapter 1") { varint(4, 1); varint(6, 19); float(9, 1f); varint(10, 3) }
            chapter("/c/1.5", "Chapter 1.5") { varint(5, 1); float(9, 1.5f); varint(10, 2) }
            chapter("/c/2", "Chapter 2") { varint(6, 7); float(9, 2f); varint(10, 1) }
            chapter("/c/extra", "Extra") { varint(6, 40_000); float(9, -1f); varint(10, 0) }
            message(104) { text(1, "/c/1"); varint(2, read); varint(3, 600) }
        }
        series(42, "/series/hiatus") { text(3, "On hiatus"); varint(8, 6); chapter("/h/1", "One") { varint(10, 0) } }
        series(42, "/series/licensed") { text(3, "Licensed"); varint(8, 3); varint(13, added); varint(17, 1) }
        series(42, "/series/history-only") {
            text(3, "Read elsewhere"); varint(100, 0)
            chapter("/o/1", "Seen") { varint(4, 1); varint(6, 0); varint(10, 0) }
            message(104) { text(1, "/o/1"); varint(2, readOutside) }
        }
        series(42, "/series/forgotten") { text(3, "Forgotten"); varint(100, 0); chapter("/f/1", "Marked") { varint(5, 1) } }
    }

    @Test
    fun representativeLibraryRoundTripsThroughTheAidokuDecoder() = libraryTest { path ->
        val samples = if (System.getenv("RENKAN_EXPORT_SAMPLES") == "1") {
            Files.createTempDirectory(Files.createDirectories(Path.of("build", "export")), "aidoku-samples-")
        } else null
        seed(path) { sample() }
        val projection = withLibrary(path) { it.readExport(ExportScope.Collection(someCollection), exportLimits()) }
        val directory = Files.createDirectory(Path.of(path).parent.resolve("aidoku-stage"))
        for ((name, withCategories) in listOf("categories" to true, "no-categories" to false)) {
            val choices = ExportChoices(privatePaths = true, categories = withCategories, notes = true, searches = true)
            val plan = requireNotNull(projection.prepareAidoku(choices, JavaCanonicalText, BackupLimits(), "Renkan sample", created))
            assertEquals(1, plan.titlesLeftOut)
            AidokuBackupEncoder(directory, ResourceBudget(1024 * 1024), BackupLimits()).stage(plan.export) { file, size ->
                assertEquals(Files.size(file), size)
                val decoded = assertIs<BackupDecoding.AidokuDecoded>(BackupFile().decode { Files.newInputStream(file) })
                assertTrue(decoded.report.ambiguities.isEmpty())
                assertTrue(decoded.report.losses.all { it.reason == LossReason.UnknownTime })
                assertDecoded(decoded.snapshot, withCategories)
                if (samples != null) Files.copy(file, samples.resolve("aidoku-$name.aib"))
            }
        }
        assertTrue(directory.listDirectoryEntries().isEmpty())
    }

    private fun assertDecoded(snapshot: AidokuSnapshot, withCategories: Boolean) {
        val source = ImportedSourceKey.Scoped("42")
        fun key(id: String) = ImportedSeriesKey(source, id)
        assertEquals(AidokuContainer.Json, snapshot.container)
        assertEquals("Renkan sample", snapshot.name)
        assertEquals(created, snapshot.createdAt.epochMilliseconds)

        val manga = snapshot.manga!!
        val ids = listOf("/series/favourite", "/series/hiatus", "/series/licensed", "/series/history-only")
        assertEquals(ids.map(::key), manga.map { it.key })
        assertEquals(listOf("Sample favourite", "On hiatus", "Licensed", "Read elsewhere"), manga.map { it.title })
        assertEquals(listOf(1L, 4L, 0L, 0L), manga.map { it.status })
        assertTrue(manga.all { it.contentRating == 0L && it.viewer == 0L })
        assertTrue(manga.all { it.author == null && it.description == null && it.coverAddress == null && it.address == null })

        val library = snapshot.library!!
        assertEquals(ids.take(3).map(::key), library.map { it.series })
        assertEquals(listOf(added, null, added), library.map { it.addedAt.epochMilliseconds })
        assertTrue(library.all { it.openedAt?.epochMilliseconds == null && it.updatedAt.epochMilliseconds == null })
        val shelves = if (withCategories) listOf("Reading", "漫画の棚") else emptyList()
        assertEquals(listOf(shelves, emptyList(), shelves.take(1)), library.map { it.categories })
        if (withCategories) {
            assertEquals(shelves, snapshot.categories!!.map { it.title })
            assertTrue(snapshot.categories.all { it.order == null && !it.isSavedFilter })
        } else {
            assertNull(snapshot.categories)
        }

        val chapters = snapshot.chapters!!
        val favourite = key("/series/favourite")
        val chapterSeries = listOf(favourite, favourite, favourite, favourite, key("/series/hiatus"), key("/series/history-only"))
        assertEquals(chapterSeries.zip(listOf("/c/extra", "/c/2", "/c/1.5", "/c/1", "/h/1", "/o/1")), chapters.map { it.series to it.key })
        assertEquals(listOf(0L, 1L, 2L, 3L, 0L, 0L), chapters.map { it.order })
        assertEquals(listOf(null, 2f, 1.5f, 1f, null, null), chapters.map { it.number })
        assertEquals(listOf("Extra", "Chapter 2", "Chapter 1.5", "Chapter 1", "One", "Seen"), chapters.map { it.title })
        assertTrue(chapters.all { it.language == "" && it.volume == null && it.uploadedAt == null && it.address == null })

        val histories = snapshot.history!!
        val historySeries = listOf(favourite, favourite, favourite, key("/series/history-only"))
        assertEquals(historySeries.zip(listOf("/c/extra", "/c/2", "/c/1", "/o/1")), histories.map { it.series to it.chapterKey })
        val history = histories.associateBy { it.chapterKey }
        val first = history.getValue("/c/1")
        assertTrue(first.isCompleted)
        assertEquals(ImportedPage(20, PageBase.Unknown), first.progress)
        assertEquals(read, first.lastReadAt.epochMilliseconds)
        val resumed = history.getValue("/c/2")
        assertFalse(resumed.isCompleted)
        assertEquals(ImportedPage(8, PageBase.Unknown), resumed.progress)
        assertNull(resumed.lastReadAt.epochMilliseconds)
        val beyond = history.getValue("/c/extra")
        assertFalse(beyond.isCompleted)
        assertNull(beyond.progress)
        assertNull(beyond.lastReadAt.epochMilliseconds)
        val outside = history.getValue("/o/1")
        assertTrue(outside.isCompleted)
        assertEquals(ImportedPage(1, PageBase.Unknown), outside.progress)
        assertEquals(readOutside, outside.lastReadAt.epochMilliseconds)
        assertTrue(history.values.all { it.total == null })

        assertNull(snapshot.trackers)
        assertNull(snapshot.sources)
    }
}
