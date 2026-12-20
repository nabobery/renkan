package app.renkan.backup

import app.renkan.library.storage.SnapshotLimits
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class RenkanCompatibilityTest {
    private val format = RenkanFormat(CopyLimits(1024, 256, SnapshotLimits(10, 100)), ::JavaDecisionHash)
    private val v1 = (
        "52454e4b414e0d0a00000001000102030405060708090a0b0c0d0e0fffffffffffffffff00" +
            "010000000d000000017300000003e69cac00" +
            "000000009c00000001" + "00000000".repeat(28) + "0000000000000037" +
            "33a801cf752e7c75a2e887c641c7e5c898d3e179f6a3566a17b179e45c3bc533"
        ).hexToByteArray()

    @Test
    fun readsAndReproducesFrozenVersionOne() {
        val expected = RenkanCopy(manual, listOf(seriesRow))
        assertEquals(expected, format.read(ByteInput(v1, step = 1)))
        assertContentEquals(v1, format.bytesOf(expected))
    }

    @Test
    fun validDigestDoesNotExcuseAnUnknownKindOrBadUtf8() {
        for (index in listOf(37, 51)) {
            val bytes = v1.copyOf()
            bytes[index] = -1
            MessageDigest.getInstance("SHA-256").digest(bytes.copyOf(55)).copyInto(bytes, bytes.size - 32)
            assertFailsWith<InvalidCopy> { format.read(ByteInput(bytes)) }
        }
    }

    @Test
    fun rejectsAnInvalidPresenceMarkerWithTheOriginPayloadIntact() {
        val series = seriesRow.copy(values = listOf("s", "本", 7L))
        val copy = RenkanCopy(manual, listOf(series))
        val bytes = format.bytesOf(copy)
        assertEquals(copy, format.read(ByteInput(bytes)))
        val marker = 54
        assertEquals(1, bytes[marker].toInt())
        bytes[marker] = -1
        val end = marker + 1 + Long.SIZE_BYTES
        MessageDigest.getInstance("SHA-256").digest(bytes.copyOf(end)).copyInto(bytes, bytes.size - 32)
        assertFailsWith<InvalidCopy> { format.read(ByteInput(bytes)) }
    }
}
