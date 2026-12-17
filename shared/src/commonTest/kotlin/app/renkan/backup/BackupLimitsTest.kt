package app.renkan.backup

import app.renkan.backup.BackupProblem.*
import app.renkan.catalog.proto
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.launch

class BackupLimitsTest {

    private val sample = proto {
        series(1, "key") {
            text(3, "Title")
            chapter("c") { float(9, 1f); varint(4, 1) }
            message(104) { text(1, "c"); varint(2, 1) }
        }
        source(1, "Source")
    }

    @Test
    fun emptyAndUnrelatedInputIsNotABackup() = decoding {
        assertEquals(NotABackup, problem(byteArrayOf()))
        assertEquals(NotABackup, problem(proto { varint(3, 1); text(700, "x") }))
        assertEquals(Json, problem("{}".encodeToByteArray()))
        assertEquals(Json, problem("{\"version\":2}".encodeToByteArray()))
        assertEquals(Json, problem("{\n}".encodeToByteArray()))
        assertIs<BackupDecoding.Decoded>(decode(proto { category("Only") }))
    }

    @Test
    fun everyCutIsRefusedOrHoldsOnlyWholeRecords() = decoding {
        val series = proto { series(1, "key") { text(3, "Title"); chapter("c") { float(9, 1f); varint(4, 1) }; message(104) { text(1, "c"); varint(2, 1) } } }
        for (length in sample.indices) {
            val result = decode(sample.copyOf(length))
            if (length == series.size) assertIs<BackupDecoding.Decoded>(result) else assertIs<BackupDecoding.Refused>(result, "Prefix of $length bytes")
        }
    }

    @Test
    fun malformedWireDataIsRefused() = decoding {
        assertEquals(InvalidFieldNumber("backup"), problem(byteArrayOf(0)))
        assertEquals(UnsupportedWireType("backup", 1, 3), problem(byteArrayOf(0x0B)))
        assertEquals(UnsupportedWireType("backup", 1, 7), problem(byteArrayOf(0x0F)))
        assertEquals(VarintTooLong("backup"), problem(proto { raw(0x18); repeat(10) { raw(0xFF) }; raw(1) }))
        assertEquals(VarintTooLong("backup"), problem(proto { raw(0x18); repeat(9) { raw(0xFF) }; raw(2) }))
        assertEquals(WrongWireType("backup", 1, 0), problem(proto { varint(1, 1) }))
        assertEquals(Truncated("series"), problem(proto { key(1, 2); rawVarint(100) }))
        assertEquals(Truncated("backup"), problem(proto { key(1, 2); rawVarint(-1) }))
        assertEquals(Truncated("series"), problem(proto { message(1) { key(2, 2); rawVarint(50); raw(1) }; text(2, "x".repeat(90)) }))
        assertEquals(WrongWireType("chapter", 9, 0), problem(proto { series(1, "s") { chapter("c") { varint(9, 1) } } }))
    }

    @Test
    fun requiredRepeatedAndInvalidValuesAreRefused() = decoding {
        assertEquals(MissingField("series", 1), problem(proto { message(1) { text(2, "s") } }))
        assertEquals(MissingField("series", 2), problem(proto { message(1) { varint(1, 1) } }))
        assertEquals(MissingField("chapter", 1), problem(proto { series(1, "s") { message(16) { text(2, "n") } } }))
        assertEquals(MissingField("chapter", 2), problem(proto { series(1, "s") { message(16) { text(1, "k") } } }))
        assertEquals(MissingField("history", 2), problem(proto { series(1, "s") { message(104) { text(1, "k") } } }))
        assertEquals(MissingField("category", 1), problem(proto { message(2) { varint(2, 1) } }))
        assertEquals(MissingField("source", 2), problem(proto { message(101) { text(1, "n") } }))
        assertEquals(RepeatedField("series", 1), problem(proto { series(1, "s") { varint(1, 1) } }))
        assertEquals(RepeatedField("series", 2), problem(proto { series(1, "s") { text(2, "s") } }))
        assertEquals(RepeatedField("chapter", 1), problem(proto { series(1, "s") { chapter("c") { text(1, "c") } } }))
        assertEquals(RepeatedField("chapter", 4), problem(proto { series(1, "s") { chapter("c") { varint(4, 1); varint(4, 0) } } }))
        assertEquals(InvalidValue("chapter", 4), problem(proto { series(1, "s") { chapter("c") { varint(4, 2) } } }))
        assertEquals(InvalidValue("series", 8), problem(proto { series(1, "s") { varint(8, 1L shl 32) } }))
    }

    @Test
    fun invalidTextIsNeverReplaced() = decoding {
        val broken = listOf(byteArrayOf(0xC3.toByte()), byteArrayOf(0xC0.toByte(), 0x80.toByte()), byteArrayOf(0xED.toByte(), 0xA0.toByte(), 0x80.toByte()), byteArrayOf(0xFF.toByte()))
        broken.forEach { bytes ->
            assertEquals(InvalidText("series", 2), problem(proto { message(1) { varint(1, 1); bytes(2, bytes) } }))
            assertEquals(InvalidText("chapter", 2), problem(proto { series(1, "s") { message(16) { text(1, "k"); bytes(2, bytes) } } }))
        }
    }

    @Test
    fun eachLimitAdmitsItsBoundAndRefusesOneMore() = decoding {
        assertIs<BackupDecoding.Decoded>(decode(sample, limits = BackupLimits(maxInflatedBytes = sample.size.toLong())))
        assertEquals(InflatedTooLarge(sample.size - 1L), problem(sample, limits = BackupLimits(maxInflatedBytes = sample.size - 1L)))
        assertIs<BackupDecoding.Decoded>(decode(sample, limits = BackupLimits(maxTextBytes = 6)))
        assertEquals(TextTooLong("source", 1, 5), problem(sample, limits = BackupLimits(maxTextBytes = 5)))
        assertIs<BackupDecoding.Decoded>(decode(sample, limits = BackupLimits(maxRecords = 4)))
        assertEquals(TooManyRecords(3), problem(sample, limits = BackupLimits(maxRecords = 3)))
        assertIs<BackupDecoding.Decoded>(decode(sample, limits = BackupLimits(maxDepth = 3)))
        assertEquals(TooDeep("chapter", 2), problem(sample, limits = BackupLimits(maxDepth = 2)))
        val two = proto { series(1, "a"); series(1, "b") }
        assertIs<BackupDecoding.Decoded>(decode(two, limits = BackupLimits(maxSeries = 2)))
        assertEquals(TooManySeries(1), problem(two, limits = BackupLimits(maxSeries = 1)))
        val seriesBytes = sample[1].toInt()
        assertIs<BackupDecoding.Decoded>(decode(sample, limits = BackupLimits(maxSeriesBytes = seriesBytes)))
        assertEquals(TooLarge("series", seriesBytes - 1), problem(sample, limits = BackupLimits(maxSeriesBytes = seriesBytes - 1)))
    }

    @Test
    fun repeatedValuesCountAsRecords() = decoding {
        val limits = BackupLimits(maxRecords = 3)
        assertIs<BackupDecoding.Decoded>(decode(proto { series(1, "s") { text(7, ""); text(7, "") } }, limits = limits))
        assertEquals(TooManyRecords(3), problem(proto { series(1, "s") { repeat(3) { text(7, "") } } }, limits = limits))
        assertEquals(TooManyRecords(3), problem(proto { series(1, "s") { bytes(17, ByteArray(3)) } }, limits = limits))
        assertEquals(TooManyRecords(3), problem(proto { series(1, "s") { repeat(3) { varint(200 + it, 1) } } }, limits = limits))
    }

    @Test
    fun theLargestByteLimitReads() = decoding {
        assertIs<BackupDecoding.Decoded>(decode(sample, limits = BackupLimits(maxInflatedBytes = Long.MAX_VALUE)))
    }

    /** A declared length is refused before the bytes it promises are asked for. */
    @Test
    fun aDeclaredLengthIsCheckedBeforeItsBytesAreRead() = decoding {
        val input = ByteInput(proto { key(1, 2); rawVarint(40); key(2, 2); rawVarint(30); raw(ByteArray(200)) }, step = 1)
        val result = AndroidBackupDecoder(BackupLimits(maxTextBytes = 20)).decode(input)
        assertEquals(BackupDecoding.Refused(TextTooLong("series", 2, 20)), result)
        assertEquals(4, input.position)
    }

    /** The text would take more bytes than the input may still hold, whether or not some were already read. */
    @Test
    fun textIsCheckedAgainstTheRemainingInflatedBytesBeforeItIsRead() = decoding {
        val limits = BackupLimits(maxInflatedBytes = 16)
        val exact = proto { series(1, "a".repeat(10)) }
        assertEquals(16, exact.size)
        for (step in 1..17) assertIs<BackupDecoding.Decoded>(decode(exact, limits = limits, step = step), "Reads of $step bytes")

        val longer = proto { key(1, 2); rawVarint(40); varint(1, 1); key(2, 2); rawVarint(11); raw(ByteArray(50)) }
        for ((step, taken) in listOf(1 to 6, 8 to 8)) {
            val input = ByteInput(longer, step)
            assertEquals(BackupDecoding.Refused(InflatedTooLarge(16)), AndroidBackupDecoder(limits).decode(input))
            assertEquals(taken, input.position)
        }
    }

    @Test
    fun aPackedNumberEndsWithinItsField() = decoding {
        val exact = proto { series(1, "s") { key(17, 2); rawVarint(3); raw(5, 0x80, 1); text(3, "Title") } }
        val series = assertIs<BackupDecoding.Decoded>(decode(exact, step = 1)).snapshot.series.single()
        assertEquals(listOf(5L, 128L), series.categoryOrders)
        assertEquals("Title", series.title.value)

        val start = proto { varint(1, 1); text(2, "s"); key(17, 2); rawVarint(2); raw(5, 0x80) }
        val input = ByteInput(proto { message(1) { raw(start); text(3, "Title") } }, step = 1)
        assertEquals(BackupDecoding.Refused(Truncated("series")), AndroidBackupDecoder().decode(input))
        assertEquals(2 + start.size, input.position)
    }

    @Test
    fun deepUnknownDataIsSkippedWithoutBeingEntered() = decoding {
        var nested = byteArrayOf()
        repeat(2_000) { nested = proto { bytes(1, nested) } }
        val result = decoded { series(1, "s"); bytes(700, nested) }
        assertEquals(listOf(BackupLoss(BackupGroup.Backup, "700", LossReason.Unrecognised, 1)), result.report.losses)
    }

    @Test
    fun manyDifferentUnknownFieldsAreReportedTogetherPastABound() = decoding {
        val losses = decoded { series(1, "s") { repeat(1_000) { varint(1_000 + it, 1) } } }.report.losses
        assertEquals(65, losses.size)
        assertEquals(1_000, losses.sumOf { it.count })
        assertEquals(936, losses.single { it.field == "other" }.count)
    }

    @Test
    fun aFailedReadIsNotARefusedBackup() = decoding {
        class ReadFailure : Exception()
        assertFailsWith<ReadFailure> { AndroidBackupDecoder().decode(ByteInput(sample, step = 4) { if (it == 3) throw ReadFailure() }) }
    }

    /** The input cancels its own decoding on the third read, and is never asked for a fourth. */
    @Test
    fun cancellationStopsBeforeTheNextRead() = decoding {
        lateinit var cancel: () -> Unit
        val input = ByteInput(sample, step = 4) { if (it == 2) cancel() }
        val job = async(start = CoroutineStart.LAZY) { AndroidBackupDecoder().decode(input) }
        cancel = { job.cancel() }
        assertFailsWith<CancellationException> { job.await() }
        assertEquals(3, input.reads)
        assertTrue(input.position < sample.size)
    }

    /** Files that would decode, need their app named or be refused, each cancelled by the read that reports its end. */
    @Test
    fun cancellationDuringTheLastReadReturnsNothing() = decoding {
        val needsApp = proto { series(1, "s") { varint(109, 1) } }
        for (bytes in listOf(sample, needsApp, proto { varint(3, 1) })) {
            lateinit var cancel: () -> Unit
            val input = ByteInput(bytes) { if (it == 1) cancel() }
            var returned: BackupDecoding? = null
            val job = launch(start = CoroutineStart.LAZY) { returned = AndroidBackupDecoder().decode(input) }
            cancel = { job.cancel() }
            job.join()
            assertEquals(2, input.reads)
            assertNull(returned)
        }
    }
}
