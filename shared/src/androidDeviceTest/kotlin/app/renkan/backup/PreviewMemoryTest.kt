package app.renkan.backup

import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import app.renkan.library.LibraryState
import app.renkan.library.access.ArchiveStaging
import app.renkan.reader.ResourceBudget
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.Deflater
import java.util.zip.GZIPOutputStream
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.measureTime
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Previews the costliest files the limits let through while the rest of the heap is taken, so that only
 * what a preview reserves is free. To measure other sizes, pass `previewCase`, `previewLimitMiB`, for
 * which the limits are chosen, and `previewFreeMiB`.
 */
class PreviewMemoryTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val arguments = InstrumentationRegistry.getArguments()
    private val directory = File(context.noBackupFilesDir, "memory-test").apply { mkdirs() }
    private val failure = CompletableDeferred<Throwable>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, thrown -> failure.complete(thrown) })

    @AfterTest
    fun tearDown() {
        scope.cancel()
        directory.deleteRecursively()
    }

    @Test
    fun theCostliestFilesFitInWhatIsReserved() {
        val case = arguments.getString("previewCase")
        val limits = PreviewLimits.within((arguments.getString("previewLimitMiB")?.toLong() ?: USUAL_MIB) * MIB)
        val free = arguments.getString("previewFreeMiB")?.let { it.toLong() * MIB } ?: limits.reservedBytes
        for ((name, write) in costliest(limits.backup)) if (case == null || case == name) preview(name, limits, free, write)
    }

    private fun preview(name: String, limits: PreviewLimits, free: Long, write: (OutputStream) -> Unit) = runBlocking<Unit> {
        val file = File(directory, "backup")
        FastGzip(file.outputStream().buffered()).buffered().use(write)
        assertTrue(file.length() <= limits.backup.maxCompressedBytes, "$name has ${file.length()} bytes")
        val backups = BackupController(
            { FilePick(file) }, ArchiveStaging(File(directory, "copies").toPath(), limits.backup.maxCompressedBytes),
            MutableStateFlow(LibraryState(loaded = true, categoriesCurrent = true)), ResourceBudget(limits.reservedBytes), limits.reservedBytes,
            scope, previewDecode(limits.backup), limits.backup,
        )
        var taken: List<ByteArray>? = takeAllBut(free)
        val before = used()
        lateinit var result: Any
        val elapsed = measureTime {
            backups.choose()
            val shown = scope.launchAwait {
                // Chapters with sync fields name no app, so these files are decoded twice.
                if (backups.state.first { it !is BackupState.Working } is BackupState.AppNeeded) backups.readAs(AndroidBackupApp.Komikku)
                backups.state.first { it is BackupState.Shown || it is BackupState.Idle }
            }
            // Close to the end of the heap the collector can run on and on without failing.
            result = withTimeoutOrNull(60_000) { select { shown.onAwait { it }; failure.onAwait { it } } } ?: "timed out"
        }
        val count = taken!!.size
        if (result !is BackupState) taken = null
        val held = used() - before
        val outcome = (result as? BackupState.Idle)?.problem ?: result::class.simpleName
        Log.i("PreviewMemory", "$name: $outcome in $elapsed with ${free / MIB} MiB free, ${held / MIB} MiB held, ${file.length()} bytes, ${limits.backup}, heap ${Runtime.getRuntime().maxMemory() / MIB} MiB, $count MiB taken")
        assertIs<BackupState.Shown>(result, name)
        backups.end()
    }

    private fun used(): Long {
        repeat(3) { Runtime.getRuntime().gc() }
        return Runtime.getRuntime().run { totalMemory() - freeMemory() }
    }

    private fun takeAllBut(free: Long): List<ByteArray> {
        val blocks = ArrayList<ByteArray>()
        val spare = Runtime.getRuntime().maxMemory() - used() - free
        check(spare >= 0) { "The heap has less than $free bytes free" }
        repeat((spare / MIB).toInt()) { blocks.add(ByteArray(MIB.toInt())) }
        return blocks
    }

    private fun <T> CoroutineScope.launchAwait(block: suspend () -> T): CompletableDeferred<T> =
        CompletableDeferred<T>().also { done -> launch { done.complete(block()) } }

    private class FilePick(private val file: File) : PickedBackup {
        override suspend fun <T> read(block: suspend (stream: InputStream, size: Long?) -> T): T = file.inputStream().use { block(it, file.length()) }
    }

    private class FastGzip(out: OutputStream) : GZIPOutputStream(out, 64 * 1024) {
        init {
            def.setLevel(Deflater.BEST_SPEED)
        }
    }

    /** Each close to every limit that it can reach. Text with one wide character takes two bytes for each letter. */
    private fun costliest(limits: BackupLimits): Map<String, (OutputStream) -> Unit> {
        val wide = "あ" + "a".repeat(limits.maxTextBytes - 3)
        val perSeries = (limits.maxRecords - 10) / limits.maxSeries - 1
        fun chapter(key: String, pad: String = "") = record {
            text(1, key + pad); text(2, "Chapter $key$pad"); text(3, "Group $key"); varint(4, 1); varint(5, 1); varint(6, 7)
            varint(7, 1_700_000_000_000); varint(8, 1_700_000_000_001); varint(10, 5); varint(11, 1_700_000_000_002); varint(12, 3)
        }
        fun series(one: Int, pad: String = "", body: Record.() -> Unit) = record {
            varint(1, one % 7L + 1); text(2, "/series/$one$pad"); text(3, "Title $one$pad"); varint(13, 1_700_000_000_000); body()
        }
        return mapOf(
            "text" to { out -> repeat(((limits.maxInflatedBytes - 1_000) / (limits.maxTextBytes + 64)).toInt()) { out.message(1, series(it) { text(6, wide) }) } },
            "records" to { out -> repeat(limits.maxSeries) { one -> out.message(1, series(one) { repeat(perSeries) { message(16, chapter("$one/$it")) } }) } },
            "everything" to { out ->
                val room = limits.maxInflatedBytes / limits.maxRecords - 120
                val pad = "あ" + "a".repeat(maxOf(0, room.toInt() / 2 - 12))
                repeat(limits.maxSeries) { one -> out.message(1, series(one) { repeat(perSeries) { message(16, chapter("$one/$it", pad)) } }) }
            },
            "one series" to { out ->
                val body = series(1) {
                    val count = limits.maxRecords - 10
                    val pad = "あ" + "a".repeat(maxOf(0, (limits.maxSeriesBytes / count - 120) / 2))
                    repeat(count) { if (size < limits.maxSeriesBytes - 1_000) message(16, chapter("$it", pad)) }
                }
                out.message(1, body)
            },
            "history" to { out ->
                repeat(limits.maxSeries) { one ->
                    out.message(1, series(one) { repeat(perSeries) { at -> message(104, record { text(1, "$one/$at"); varint(2, 1_700_000_000_000); varint(3, 9) }) } })
                }
            },
            "merges" to { out ->
                val merges = perSeries
                repeat(limits.maxSeries) { one ->
                    out.message(1, series(one) {
                        repeat(merges) { message(600, record { for (field in 1..5) varint(field, 0); text(6, "merged"); text(7, "/series/${(one + it + 1) % limits.maxSeries}"); varint(8, (one + it + 1) % limits.maxSeries % 7L + 1) }) }
                    })
                }
            },
            "one key" to { out -> repeat(limits.maxSeries) { out.message(1, series(7) { repeat(perSeries) { message(16, chapter("same")) } }) } },
            "one key and text" to { out ->
                val texts = ((limits.maxInflatedBytes - limits.maxRecords * 100L) / (limits.maxTextBytes + 64)).toInt()
                repeat(limits.maxSeries) { out.message(1, series(7) { if (it < texts) text(6, wide); repeat(perSeries) { message(16, chapter("same")) } }) }
            },
            "one chapter read" to { out ->
                out.message(1, series(1) { repeat(limits.maxRecords / 2 - 10) { message(16, chapter("same")); message(104, record { text(1, "same"); varint(2, 1_700_000_000_000) }) } })
            },
            "categories" to { out -> repeat(limits.maxRecords - 10) { out.message(2, record { text(1, "Same"); varint(2, 1); varint(900, 1) }) } },
            "category names" to { out ->
                val padded = "あ" + "A".repeat(limits.maxTextBytes - 10)
                repeat(((limits.maxInflatedBytes - 1_000) / (limits.maxTextBytes + 64)).toInt()) { out.message(2, record { text(1, padded + it); varint(2, it.toLong() + 1000) }) }
            },
            "categories and text" to { out ->
                val texts = ((limits.maxInflatedBytes - limits.maxRecords * 20L) / (limits.maxTextBytes + 64)).toInt()
                repeat(texts) { out.message(1, series(it) { text(6, wide) }) }
                repeat(limits.maxRecords - texts - 10) { out.message(2, record { text(1, "Same"); varint(2, 1); varint(900, 1) }) }
            },
            "different categories" to { out -> repeat(limits.maxRecords - 10) { out.message(2, record { text(1, "Category $it"); varint(2, it.toLong() + 1000) }) } },
            "one category" to { out ->
                out.message(2, record { text(1, "Open"); varint(2, 1_000) })
                out.message(1, series(1) { repeat(limits.maxRecords - 10) { varint(17, 1_000) } })
            },
            "trackers" to { out ->
                out.message(1, series(1) {
                    repeat(limits.maxRecords - 10) { message(18, record { for (field in 1..3) varint(field, 70_000L + it); text(4, "Address $it"); text(5, "Title $it"); varint(100, 1) }) }
                })
            },
            "sources" to { out -> repeat(limits.maxRecords - 10) { out.message(101, record { text(1, "Source $it"); varint(2, 1_000_000L + it) }) } },
        )
    }

    private class Record : ByteArrayOutputStream() {
        val size get() = count

        fun varint(field: Int, value: Long) {
            number(field.toLong() shl 3)
            number(value)
        }

        fun text(field: Int, value: String) = message(field, value.encodeToByteArray())
    }

    private fun record(body: Record.() -> Unit): ByteArray = Record().apply(body).toByteArray()

    private companion object {
        const val MIB = 1024L * 1024

        /** What the app has for a preview when its heap may grow to 192 MiB. */
        const val USUAL_MIB = 112L
    }
}

private fun OutputStream.number(value: Long) {
    var rest = value
    while (rest and 0x7FL.inv() != 0L) {
        write(((rest and 0x7F) or 0x80).toInt())
        rest = rest ushr 7
    }
    write(rest.toInt())
}

private fun OutputStream.message(field: Int, body: ByteArray) {
    number((field.toLong() shl 3) or 2)
    number(body.size.toLong())
    write(body)
}
