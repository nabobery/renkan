package app.renkan.backup

import app.renkan.catalog.proto
import java.io.File
import java.io.OutputStream
import java.lang.management.ManagementFactory
import java.lang.management.MemoryType
import java.util.zip.GZIPOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.measureTimedValue

private val heapPools = ManagementFactory.getMemoryPoolMXBeans().filter { it.type == MemoryType.HEAP }

private fun liveHeap(): Long {
    repeat(3) { System.gc() }
    return Runtime.getRuntime().run { totalMemory() - freeMemory() }
}

/** Writes a file, decodes it and prints what that cost. Fails if the result holds [maxHeld] bytes or more. */
internal suspend fun decodeMeasured(name: String, maxHeld: Long, write: (OutputStream) -> Unit, decode: suspend (File) -> BackupDecoding): BackupDecoding {
    val file = File.createTempFile("large", ".backup")
    try {
        file.outputStream().buffered().use(write)
        val before = liveHeap()
        heapPools.forEach { it.resetPeakUsage() }
        val (result, elapsed) = measureTimedValue { decode(file) }
        val peak = heapPools.sumOf { it.peakUsage.used } - before
        val held = liveHeap() - before
        println("Large backup, $name: ${file.length()} bytes, $elapsed, $held bytes held, at most $peak in use with garbage")
        assertTrue(held < maxHeld, "$held bytes held")
        return result
    } finally {
        file.delete()
    }
}

/** Decodes generated files close to the default limits and prints what they cost. Times are never asserted. */
class LargeBackupTest {

    private val limits = BackupLimits()

    private suspend fun measured(name: String, maxHeld: Long, write: (OutputStream) -> Unit): ImportSnapshot {
        val result = decodeMeasured(name, maxHeld, { out -> GZIPOutputStream(out).use(write) }) { file -> CompressedBackup().decode { file.inputStream() } }
        val snapshot = assertIs<BackupDecoding.Decoded>(result).snapshot
        println("$name: ${snapshot.series.size} series, ${snapshot.series.sumOf { it.chapters.size }} chapters")
        return snapshot
    }

    @Test
    fun aLibraryCloseToTheRecordLimitDecodes() = decoding {
        val chaptersPerSeries = 99
        val seriesCount = limits.maxRecords / (chaptersPerSeries + 1)
        val snapshot = measured("most records", maxHeld = 400L * limits.maxRecords) { out ->
            repeat(seriesCount) { one ->
                out.write(
                    proto {
                        series(1L + one % 7, "/series/$one") {
                            text(3, "Series number $one")
                            text(6, "Description $one ".repeat(30))
                            varint(113, 1_700_000_000_000)
                            repeat(chaptersPerSeries) { number ->
                                chapter("/series/$one/chapter/$number/${(one * 31 + number).toString(16)}", "Vol. 1 Ch. $number - Chapter title $number") {
                                    text(3, "Group ${number % 5}")
                                    varint(4, (number % 2).toLong())
                                    varint(7, 1_700_000_000_000 + number)
                                    varint(8, 1_600_000_000_000 + number)
                                    float(9, number + 0.1f)
                                    varint(10, number.toLong())
                                    text(13, "{}")
                                }
                            }
                        }
                    },
                )
            }
        }
        assertEquals(seriesCount, snapshot.series.size)
        assertEquals(seriesCount * chaptersPerSeries, snapshot.series.sumOf { it.chapters.size })
        assertEquals(98.1f, snapshot.series.last().chapters.last().number.value)
    }

    @Test
    fun textCloseToTheInflatedLimitDecodes() = decoding {
        val description = "a".repeat(limits.maxTextBytes)
        val count = (limits.maxInflatedBytes / (limits.maxTextBytes + 64)).toInt()
        val snapshot = measured("most text", maxHeld = limits.maxInflatedBytes * 5 / 4) { out ->
            val body = proto { text(6, description) }
            repeat(count) { one ->
                val start = proto { varint(1, 1); text(2, "$one") }
                out.write(proto { key(1, 2); rawVarint((start.size + body.size).toLong()) })
                out.write(start)
                out.write(body)
            }
        }
        assertEquals(count, snapshot.series.size)
    }
}
