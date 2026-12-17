package app.renkan.backup

import app.renkan.backup.BackupProblem.*
import app.renkan.catalog.proto
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.zip.GZIPOutputStream
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async

class BackupFileTest {

    /** Can't be rewound, returns at most [step] bytes and counts how often it is closed. */
    private class Stream(private val bytes: ByteArray, private val step: Int, private val beforeRead: (Int) -> Unit = {}) : InputStream() {
        var closes = 0
            private set
        private var position = 0
        private var reads = 0

        override fun read(): Int = throw AssertionError("Read in blocks")
        override fun read(into: ByteArray, offset: Int, count: Int): Int {
            check(closes == 0)
            beforeRead(reads++)
            if (position == bytes.size) return -1
            val length = minOf(count, step, bytes.size - position)
            bytes.copyInto(into, offset, position, position + length)
            position += length
            return length
        }
        override fun markSupported() = false
        override fun mark(limit: Int) = throw AssertionError("mark")
        override fun reset() = throw AssertionError("reset")
        override fun close() { closes++ }
    }

    private suspend fun decodeFile(bytes: ByteArray, step: Int = Int.MAX_VALUE, app: AndroidBackupApp? = null): BackupDecoding {
        var opens = 0
        val stream = Stream(bytes, step)
        return BackupFile().decode(app) { opens++; stream }.also {
            assertEquals(1, opens)
            assertEquals(1, stream.closes)
        }
    }

    private suspend fun refusal(bytes: ByteArray, step: Int = Int.MAX_VALUE) = assertIs<BackupDecoding.Refused>(decodeFile(bytes, step)).problem

    private fun gzip(bytes: ByteArray) = ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(bytes) } }.toByteArray()

    /** Root field 12 with 112 bytes, which no supported app defines. Its key and length are "bp". */
    private fun fieldTwelve(start: String) = proto {
        text(12, "list$start".padEnd(112, '.'))
        series(1, "key")
    }

    private suspend fun androidOnly(bytes: ByteArray) = AndroidBackupDecoder().decode(ByteInput(bytes))

    private val android = proto { series(1, "key") { text(3, "T".repeat(114)) } }
    private val aidokuRoot = backup("manga" to listOf(mangaRow("book")))

    @Test
    fun rawAndroidThatStartsWithANewlineAndABraceIsNotJson() = decoding {
        assertEquals(listOf<Byte>(0x0A, 0x7B), android.take(2))
        assertEquals(125, android.size)
        for (step in 1..9) {
            val series = assertIs<BackupDecoding.Decoded>(decodeFile(android, step)).snapshot.series.single()
            assertEquals(seriesKey(1, "key"), series.key)
            assertEquals("T".repeat(114), series.title.value)
        }
    }

    @Test
    fun theFirstBytesChooseTheFormatHoweverTheyArrive() = decoding {
        for (step in listOf(1, 2, 5, 7, 8, 9, Int.MAX_VALUE)) {
            assertEquals(assertIs<BackupDecoding.Decoded>(decodeFile(android)).copy(encoding = BackupEncoding.VerifiedGzip), decodeFile(gzip(android), step))
            assertEquals(AidokuContainer.BinaryPlist, assertIs<BackupDecoding.AidokuDecoded>(decodeFile(plist(aidokuRoot), step)).snapshot.container)
            assertEquals(AidokuContainer.Json, assertIs<BackupDecoding.AidokuDecoded>(decodeFile(json(aidokuRoot).encodeToByteArray(), step)).snapshot.container)
            listOf("<?xml version=\"1.0\"?><plist/>", "<!DOCTYPE html><html></html>", "<svg/>", "<").forEach {
                assertEquals(UnsupportedMarkup, refusal(it.encodeToByteArray(), step), it)
            }
        }
    }

    @Test
    fun anAndroidBackupMayStartWithThePropertyListName() = decoding {
        for (start in listOf("AB", "0A", "A0", "..", "-1")) {
            val bytes = fieldTwelve(start)
            assertEquals("bplist$start", bytes.decodeToString(0, 8))
            for (step in listOf(1, 5, 6, 7, 8, Int.MAX_VALUE)) {
                assertEquals(seriesKey(1, "key"), assertIs<BackupDecoding.Decoded>(decodeFile(bytes, step)).snapshot.series.single().key)
            }
        }
    }

    /** Both formats can start with these eight bytes. They are kept for property lists, so the raw Android file is refused. */
    @Test
    fun aVersionHeaderIsNeverReadAsAndroid() = decoding {
        for (start in listOf("00", "01")) {
            val bytes = fieldTwelve(start)
            assertIs<BackupDecoding.Decoded>(androidOnly(bytes))
            assertIs<BackupDecoding.Decoded>(decodeFile(gzip(bytes)))
            if (start == "00") assertIs<MalformedDocument>(refusal(bytes)) else assertEquals(UnsupportedPropertyListVersion, refusal(bytes))
        }
    }

    @Test
    fun nothingIsTrimmedOrTriedAsAnotherFormat() = decoding {
        val text = json(aidokuRoot)
        listOf("\n", " ", "\uFEFF").forEach { assertEquals(androidOnly((it + text).encodeToByteArray()), decodeFile((it + text).encodeToByteArray())) }
        assertEquals(CompressedTruncated, refusal(gzip(android).dropLast(1).toByteArray()))
        assertEquals(ChecksumMismatch, refusal(gzip(android).also { it[it.size - 8] = (it[it.size - 8] + 1).toByte() }))
        assertEquals(Json, refusal("""{"date":1,"version":"0.9.1"}""".encodeToByteArray()))
        assertEquals(Json, refusal("""{"version":2,"mangas":[]}""".encodeToByteArray()))
        assertIs<MalformedDocument>(refusal(plist(aidokuRoot).copyOf(20)))
        // A backup inside gzip is always Android's. Aidoku never compresses.
        assertEquals(androidOnly(plist(aidokuRoot)), decodeFile(gzip(plist(aidokuRoot))))
        assertEquals(Json, refusal(gzip(text.encodeToByteArray())))
    }

    @Test
    fun shortAndEmptyFilesAreRefused() = decoding {
        assertEquals(NotABackup, refusal(byteArrayOf()))
        assertEquals(MalformedDocument(DocumentFault.Truncated), refusal("{".encodeToByteArray()))
        assertEquals(MalformedDocument(DocumentFault.Structure), refusal("bplist00".encodeToByteArray()))
        listOf("b", "bplis", "bplist", "bplist0").forEach {
            assertEquals(androidOnly(it.encodeToByteArray()), decodeFile(it.encodeToByteArray()), it)
            assertIs<BackupDecoding.Refused>(decodeFile(it.encodeToByteArray()), it)
        }
        assertIs<BackupDecoding.Refused>(decodeFile(byteArrayOf(0x1F)))
    }

    /** Fails if anything after the first eight bytes is asked for. */
    private class StartOnly(private val bytes: ByteArray, private val step: Int) : InputStream() {
        var closes = 0
            private set
        private var position = 0

        override fun read(): Int = throw AssertionError("Read in blocks")
        override fun read(into: ByteArray, offset: Int, count: Int): Int {
            if (position == minOf(bytes.size, 8)) {
                if (bytes.size > 8) throw AssertionError("Read past the start")
                return -1
            }
            val length = minOf(count, step, minOf(bytes.size, 8) - position)
            bytes.copyInto(into, offset, position, position + length)
            position += length
            return length
        }
        override fun close() { closes++ }
    }

    @Test
    fun aDisabledAidokuFileIsRefusedFromItsStartAlone() = decoding {
        val android = BackupFile(readsAidoku = false)
        val files = listOf(
            plist(aidokuRoot), json(aidokuRoot).encodeToByteArray(),
            "bplist00 and damage".encodeToByteArray(), "bplist17 of a later version".encodeToByteArray(), "{\"date\": damage".encodeToByteArray(),
            """{"version":2,"mangas":[]}""".encodeToByteArray(), "{".encodeToByteArray(), "bplist00".encodeToByteArray(),
            fieldTwelve("00"), fieldTwelve("01"),
        )
        for (bytes in files) for (step in listOf(1, 3, 7, 8)) for (app in listOf(null) + AndroidBackupApp.entries) {
            val stream = StartOnly(bytes, step)
            assertEquals(BackupDecoding.Refused(AidokuDisabled), android.decode(app) { stream }, "${bytes.decodeToString(0, minOf(8, bytes.size))}, $app")
            assertEquals(1, stream.closes)
        }
    }

    @Test
    fun disablingAidokuChangesNothingElse() = decoding {
        val files = listOf(
            android, gzip(android), fieldTwelve("AB"), gzip(fieldTwelve("00")), gzip(plist(aidokuRoot)), gzip(json(aidokuRoot).encodeToByteArray()),
            "\n{}".encodeToByteArray(), " {}".encodeToByteArray(), "bplist0".encodeToByteArray(), "<plist/>".encodeToByteArray(), byteArrayOf(),
        )
        for (bytes in files) for (step in listOf(1, 8, Int.MAX_VALUE)) {
            val stream = Stream(bytes, step)
            assertEquals(decodeFile(bytes, step), BackupFile(readsAidoku = false).decode { stream })
            assertEquals(1, stream.closes)
        }
        assertIs<BackupDecoding.Decoded>(BackupFile(readsAidoku = false).decode { Stream(android, step = 1) })
    }

    /** Only a start that can still become a property list needs all eight bytes. */
    @Test
    fun theStartIsReadNoFurtherThanNeeded() = decoding {
        val limits = BackupLimits(maxCompressedBytes = 4, maxInflatedBytes = 4)
        fun failing() = Stream(android, step = 1) { if (it == 5) throw IOException("gone") }
        assertEquals(BackupDecoding.Refused(CompressedTooLarge(4)), CompressedBackup(limits).decode { failing() })
        assertEquals(BackupDecoding.Refused(CompressedTooLarge(4)), BackupFile(limits).decode { failing() })
        for ((start, needed) in listOf("{\"date\":1" to 1, "<plist/>" to 1, "bplist00.." to 8, "bplistX..." to 7, "bplist0X.." to 8, "bpX......." to 3)) {
            var reads = 0
            val stream = Stream(start.encodeToByteArray(), step = 1) {
                reads = it + 1
                if (reads > needed) throw IOException("gone")
            }
            runCatching { BackupFile(BackupLimits(maxCompressedBytes = maxOf(1, needed - 1L)), readsAidoku = false).decode { stream } }.onFailure { throw AssertionError("$start was read too far", it) }
            assertEquals(needed, reads, start)
        }
    }

    @Test
    fun cancellingBetweenShortReadsOfTheStartStopsThem() = decoding {
        lateinit var job: kotlinx.coroutines.Deferred<BackupDecoding>
        var reads = 0
        val stream = Stream(plist(aidokuRoot), step = 1) { if (++reads == 3) job.cancel() }
        job = async(start = CoroutineStart.LAZY) { BackupFile().decode { stream } }
        assertFailsWith<CancellationException> { job.await() }
        assertEquals(3, reads)
        assertEquals(1, stream.closes)
    }

    @Test
    fun limitsCountTheInspectedBytes() = decoding {
        suspend fun refusal(bytes: ByteArray, limits: BackupLimits) =
            assertIs<BackupDecoding.Refused>(BackupFile(limits).decode { Stream(bytes, step = 3) }).problem

        for (bytes in listOf(android, gzip(android))) {
            val size = bytes.size.toLong()
            assertIs<BackupDecoding.Decoded>(BackupFile(BackupLimits(maxCompressedBytes = size)).decode { Stream(bytes, step = 3) })
            for (limit in listOf(size - 1, 4)) assertEquals(CompressedTooLarge(limit), refusal(bytes, BackupLimits(maxCompressedBytes = limit)))
        }
        for (bytes in listOf(plist(aidokuRoot), json(aidokuRoot).encodeToByteArray())) {
            val size = bytes.size.toLong()
            assertIs<BackupDecoding.AidokuDecoded>(BackupFile(BackupLimits(maxInflatedBytes = size)).decode { Stream(bytes, step = 3) })
            for (limit in listOf(size - 1, 4)) assertEquals(InflatedTooLarge(limit), refusal(bytes, BackupLimits(maxInflatedBytes = limit)))
        }
    }

    @Test
    fun aFailureToOpenIsThrown() = decoding {
        assertFailsWith<IOException> { BackupFile().decode { throw IOException("gone") } }
    }

    /** Covers every read, the last one with bytes and the one that finds the end included. */
    @Test
    fun theStreamIsClosedOnceWhicheverReadFailsOrIsCancelled() = decoding {
        for (bytes in listOf(android, gzip(android), plist(aidokuRoot), json(aidokuRoot).encodeToByteArray())) {
            var reads = 0
            assertTrue(BackupFile().decode { Stream(bytes, step = 8) { reads = it + 1 } } !is BackupDecoding.Refused)
            assertTrue(reads > bytes.size / 8, "The end is read too")
            for (failing in 0 until reads) {
                val broken = Stream(bytes, step = 8) { if (it == failing) throw IOException("gone") }
                assertFailsWith<IOException> { BackupFile().decode { broken } }
                assertEquals(1, broken.closes)

                lateinit var job: kotlinx.coroutines.Deferred<BackupDecoding>
                val cancelled = Stream(bytes, step = 8) { if (it == failing) job.cancel() }
                job = async(start = CoroutineStart.LAZY) { BackupFile().decode { cancelled } }
                assertFailsWith<CancellationException> { job.await() }
                assertEquals(1, cancelled.closes)
            }
        }
    }
}
