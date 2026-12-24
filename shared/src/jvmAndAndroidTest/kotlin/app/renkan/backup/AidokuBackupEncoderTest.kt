package app.renkan.backup

import app.renkan.reader.ResourceBudget
import java.io.IOException
import java.nio.file.DirectoryNotEmptyException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.listDirectoryEntries
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

class AidokuBackupEncoderTest {
    private val directory = Files.createTempDirectory("renkan-aidoku")
    private val sibling = Files.writeString(directory.resolve("other.aib"), "untouched")
    private val limits = BackupLimits(maxCompressedBytes = 8192, maxInflatedBytes = 8192, maxSeries = 10, maxRecords = 100)
    private val memory = ResourceBudget(16L * 1024 * 1024)
    private val encoder = AidokuBackupEncoder(directory, memory, limits)
    private val date = 1_760_000_000_125L
    private val category = "Reading \"本\""
    private val chapter = AidokuExportChapter("42A", "en", 0, "One", 42f, 1f, AidokuExportHistory(date, 3, 3, true))
    private val book = AidokuExportBook(
        ImportedSourceKey.Scoped("renkan.fixture"), "standard", "Line\nTwo \\ 📚", 1, 0, 2,
        date - 500, date, date + 500, setOf(category),
        listOf(chapter, chapter.copy(id = "42B", order = 1, history = AidokuExportHistory(date + 1000, 3, 3, false))),
    )
    private val export = AidokuExport("../other", date, listOf(category), listOf(book, book.copy(id = "collector", chapters = emptyList())))

    @AfterTest
    fun cleanUp() {
        try {
            assertEquals(0L, memory.inUse)
            assertEquals(listOf(sibling), directory.listDirectoryEntries())
            assertEquals("untouched", Files.readString(sibling))
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun namedCopyKeepsKeysDatesAndExplicitCompletion() = decoding {
        encoder.stage(export) { path, size ->
            assertEquals(memory.capacity, memory.inUse)
            assertEquals(directory, path.parent)
            assertTrue(path.fileName.toString().endsWith(".aib.part"))
            assertEquals(Files.size(path), size)
            val file = assertIs<BackupDecoding.AidokuDecoded>(BackupFile().decode { Files.newInputStream(path) })
            val result = file.snapshot
            assertEquals(AidokuContainer.Json, result.container)
            assertEquals(export.name, result.name)
            assertEquals(AidokuTime(1760000000.125, TimeEpoch.Since1970, false), result.createdAt)
            assertNull(result.version)
            assertNull(result.sources)
            assertNull(result.trackers)
            assertEquals(AidokuLocks(AidokuLock.Unknown, null, AidokuLock.Unknown), result.locks)
            assertNull(file.visibleMembership(0))
            val keys = listOf("standard", "collector").map { scoped(it, "renkan.fixture") }
            val manga = result.manga!!
            assertEquals(keys, manga.map { it.key })
            assertEquals(book.title, manga.first().title)
            assertEquals(listOf(1L, 0L, 2L), manga.first().run { listOf(status, contentRating, viewer) })
            assertEquals(category, result.categories!!.single().title)
            val library = result.library!!
            assertEquals(keys, library.map { it.series })
            assertTrue(library.all { it.categories == listOf(category) })
            assertEquals(listOf(date - 500, date, date + 500), library.first().run {
                listOf(addedAt.epochMilliseconds, openedAt?.epochMilliseconds, updatedAt.epochMilliseconds)
            })
            val chapters = result.chapters!!
            assertEquals(listOf("42A", "42B"), chapters.map { it.key })
            assertTrue(chapters.all { it.series == keys.first() && it.language == "en" && it.number == 42f && it.volume == 1f })
            assertEquals(listOf(0L, 1L), chapters.map { it.order })
            val history = result.history!!
            assertEquals(chapters.map { it.key }, history.map { it.chapterKey })
            assertEquals(listOf(true, false), history.map { it.isCompleted })
            assertEquals(listOf(date, date + 1000), history.map { it.lastReadAt.epochMilliseconds })
            assertTrue(history.all { it.series == keys.first() && it.progress == ImportedPage(3, PageBase.Unknown) && it.total == 3L })
            assertEquals(BackupDecoding.Refused(BackupProblem.AidokuDisabled), previewDecode(limits).decode(null) { Files.newInputStream(path) })
            assertIs<BackupDecoding.Refused>(BackupFile().decode { Files.readAllBytes(path).copyOf(size.toInt() - 1).inputStream() })
        }
    }

    @Test
    fun absentGroupsStayAbsentAndTheSameBookKeyCanBelongToTwoSources() = decoding {
        val first = book.copy(categories = emptySet(), chapters = emptyList())
        val second = first.copy(source = ImportedSourceKey.Scoped("other"))
        encoder.stage(export.copy(categories = emptyList(), books = listOf(first, second))) { path, _ ->
            val result = assertIs<BackupDecoding.AidokuDecoded>(BackupFile().decode { Files.newInputStream(path) }).snapshot
            assertNull(result.history)
            assertNull(result.categories)
            assertEquals(listOf(emptyList<String>(), emptyList()), result.library!!.map { it.categories })
            assertNull(result.chapters)
            assertEquals(listOf(first.source, second.source), result.manga!!.map { it.key.source })
        }
    }

    private suspend fun refused(input: AidokuExport, bounds: BackupLimits = limits) {
        assertFailsWith<IllegalArgumentException> {
            AidokuBackupEncoder(directory, memory, bounds).stage(input) { _, _ -> fail("Bad export reached the caller") }
        }
    }

    @Test
    fun refusesInvalidAndAmbiguousRowsBeforeHandoff() = decoding {
        refused(export.copy(books = emptyList()))
        refused(export.copy(name = " "))
        refused(export.copy(createdAtMillis = Long.MAX_VALUE))
        refused(export.copy(books = listOf(book.copy(addedAtMillis = 21_600_000L))))
        refused(export.copy(books = listOf(book.copy(source = ImportedSourceKey.Scoped("")))))
        val a = book.copy(source = ImportedSourceKey.Scoped("café"))
        val b = book.copy(source = ImportedSourceKey.Scoped("cafe\u0301"), id = "other")
        refused(export.copy(books = listOf(a, b)))
        refused(export.copy(books = listOf(book, book)))
        refused(export.copy(categories = emptyList()))
        val accent = book.copy(categories = setOf("café"))
        refused(export.copy(books = listOf(accent), categories = listOf("cafe\u0301")))
        refused(export.copy(categories = listOf(category, "é", "e\u0301")))
        refused(export.copy(books = listOf(book.copy(id = "a\u0000b"))))
        refused(export.copy(books = listOf(book.copy(title = "\uD800"))))
        refused(export.copy(books = listOf(book.copy(title = "\uDC00"))))
        refused(export.copy(books = listOf(book.copy(chapters = listOf(chapter.copy(id = "é"), chapter.copy(id = "e\u0301"))))))
        refused(export.copy(books = listOf(book.copy(chapters = listOf(chapter.copy(number = Float.NaN))))))
    }

    @Test
    fun checksEncodedByteAndDecodeBoundsBeforeHandoff() = decoding {
        val size = encoder.stage(export) { _, length -> length }
        val exact = limits.copy(maxCompressedBytes = size, maxInflatedBytes = size)
        assertEquals(size, AidokuBackupEncoder(directory, memory, exact).stage(export) { _, length -> length })
        tooLarge(export, exact.copy(maxCompressedBytes = size - 1))
        tooLarge(export, exact.copy(maxInflatedBytes = size - 1))
        tooLarge(export, limits.copy(maxRecords = 1))
        tooLarge(export, limits.copy(maxSeries = 1))
        refused(export, limits.copy(maxDepth = 3))
        val wide = export.copy(name = "本".repeat(8))
        AidokuBackupEncoder(directory, memory, limits.copy(maxTextBytes = 24)).stage(wide) { _, _ -> Unit }
        refused(wide, limits.copy(maxTextBytes = 23))
        tooLarge(export.copy(name = "a".repeat(8192)))
    }

    @Test
    fun longKeysCountAsTheDecoderCountsThem() = decoding {
        val long = book.copy(id = "k".repeat(2048), chapters = listOf(chapter.copy(id = "c".repeat(1024))))
        val wide = export.copy(books = listOf(long), categories = listOf(category))
        val roomy = limits.copy(maxCompressedBytes = 65_536, maxInflatedBytes = 65_536)
        var accepted = 0
        for (records in 1..40) {
            try {
                AidokuBackupEncoder(directory, memory, roomy.copy(maxRecords = records)).stage(wide) { _, _ -> Unit }
                if (accepted == 0) accepted = records
            } catch (_: AidokuExportTooLargeException) {
                assertEquals(0, accepted, "A larger budget was refused after a smaller one passed")
            }
        }
        // Five rows and one membership, the long title key in four rows and the long chapter key in two.
        assertEquals(6 + 2 * 4 + 1 * 2, accepted)
    }

    /** Refused from the counted size, before a file is created: the staging folder does not exist. */
    private suspend fun tooLarge(input: AidokuExport, bounds: BackupLimits = limits) {
        val missing = directory.resolve("missing")
        assertFailsWith<AidokuExportTooLargeException> {
            AidokuBackupEncoder(missing, memory, bounds).stage(input) { _, _ -> fail("Oversized export reached the caller") }
        }
        assertFalse(Files.exists(missing))
    }

    @Test
    fun preservesOptionalFieldsAndTheUnsetHistoryPosition() = decoding {
        val row = chapter.copy(title = null, number = null, volume = null, history = AidokuExportHistory(-1, null, null, false))
        encoder.stage(export.copy(books = listOf(book.copy(chapters = listOf(row))))) { path, _ ->
            val file = assertIs<BackupDecoding.AidokuDecoded>(BackupFile().decode { Files.newInputStream(path) })
            val decoded = file.snapshot.chapters!!.single()
            assertNull(decoded.title)
            assertNull(decoded.number)
            assertNull(decoded.volume)
            val history = file.snapshot.history!!.single()
            assertNull(history.progress)
            assertNull(history.total)
            assertEquals(-1L, history.lastReadAt.epochMilliseconds)
        }
    }

    @Test
    fun aHistoryRowWithoutTimePageOrCompletionIsWritten() = decoding {
        val row = chapter.copy(history = AidokuExportHistory(null, null, null, false))
        encoder.stage(export.copy(books = listOf(book.copy(chapters = listOf(row))))) { path, _ ->
            val file = assertIs<BackupDecoding.AidokuDecoded>(BackupFile().decode { Files.newInputStream(path) })
            val history = file.snapshot.history!!.single()
            assertTrue(history.lastReadAt.isUnknown)
            assertNull(history.progress)
            assertFalse(history.isCompleted)
        }
    }

    @Test
    fun absentTimesUseTheTwoAidokuSentinelsAndEpochZeroRemainsKnown() = decoding {
        val never = chapter.copy(history = AidokuExportHistory(null, -1, 0, false))
        val row = book.copy(addedAtMillis = 0, openedAtMillis = null, updatedAtMillis = null, chapters = listOf(never))
        encoder.stage(export.copy(books = listOf(row))) { path, _ ->
            val file = assertIs<BackupDecoding.AidokuDecoded>(BackupFile().decode { Files.newInputStream(path) })
            val membership = file.snapshot.library!!.single()
            assertEquals(0L, membership.addedAt.epochMilliseconds)
            assertTrue(membership.openedAt!!.isUnknown)
            assertTrue(membership.updatedAt.isUnknown)
            val history = file.snapshot.history!!.single()
            assertTrue(history.lastReadAt.isUnknown)
            assertEquals(ImportedPage(-1, PageBase.Unknown), history.progress)
            assertEquals(0L, history.total)
        }
        val collision = chapter.copy(history = AidokuExportHistory(-62_135_769_600_000L, -1, 0, false))
        refused(export.copy(books = listOf(book.copy(chapters = listOf(collision)))))
    }

    @Test
    fun deletionFailureIsSuppressedOnFailureAndCancellation() = decoding {
        for (primary in listOf(IOException("handoff"), CancellationException("cancelled"))) {
            val thrown = assertFailsWith<Exception> { stageWithBlockedDeletion { throw primary } }
            assertEquals(primary::class, thrown::class)
            assertSame(primary, thrown.cause ?: thrown)
            assertIs<DirectoryNotEmptyException>(primary.suppressedExceptions.single())
        }
    }

    @Test
    fun deletionFailurePropagatesAfterSuccessfulHandoff() = decoding {
        assertFailsWith<DirectoryNotEmptyException> { stageWithBlockedDeletion {} }
    }

    private suspend fun stageWithBlockedDeletion(handoff: () -> Unit) {
        var marker: Path? = null
        try {
            encoder.stage(export) { path, _ ->
                Files.delete(path)
                marker = Files.createFile(Files.createDirectory(path).resolve("marker"))
                handoff()
            }
        } finally {
            marker?.let {
                Files.delete(it)
                Files.delete(it.parent)
            }
        }
    }

    @Test
    fun failedAndCancelledHandoffsRemoveOnlyTheirOwnCopy() = decoding {
        assertFailsWith<IOException> { encoder.stage(export) { _, _ -> throw IOException() } }
        val ready = CompletableDeferred<Path>()
        val job = launch {
            encoder.stage(export) { path, _ ->
                ready.complete(path)
                awaitCancellation()
            }
        }
        val path = withTimeout(10_000) { ready.await() }
        assertTrue(Files.exists(path))
        job.cancelAndJoin()
        assertFalse(Files.exists(path))
    }
}
