package app.renkan.backup

import app.renkan.backup.BackupDecoding.AidokuDecoded
import app.renkan.backup.BackupDecoding.Refused
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Decodes an Aidoku backup, as JSON from versions up to 0.4.3 or as a binary property list from later
 * ones. The bytes decide which. Returns [AidokuDecoded] only after [BackupInput] reported its end.
 *
 * A backup has a date and at least one table Aidoku defines, possibly empty. Its version proves nothing,
 * because renaming an old backup in a later version changes the format and keeps the version.
 *
 * Cancellation and the input's own read failures are thrown, never reported as a refused backup. The
 * caller reserves memory, closes the input and runs this away from the UI thread.
 */
class AidokuBackupDecoder(private val canonical: CanonicalText, private val limits: BackupLimits = BackupLimits()) {
    suspend fun decode(input: BackupInput): BackupDecoding {
        val context = currentCoroutineContext()
        return decode(input) { context.ensureActive() }
    }

    internal fun decode(input: BackupInput, ensureActive: () -> Unit): BackupDecoding {
        val result = try {
            val document = DocumentInput(input, minOf(limits.maxInflatedBytes, Int.MAX_VALUE.toLong()), ensureActive)
            val budget = RecordBudget(limits.maxRecords, ensureActive)
            val losses = LossCounter()
            val cursor = cursor(document, budget)
            val records = AidokuRecords(cursor, budget, losses, limits.maxSeries)
            val snapshot = records.read() ?: reject(if (cursor.container == AidokuContainer.Json) BackupProblem.Json else BackupProblem.NotABackup)
            AidokuDecoded(snapshot, AidokuReview(snapshot, records.keys, losses, canonical, limits.maxInflatedBytes, ensureActive).report())
        } catch (rejection: BackupRejection) {
            Refused(rejection.problem)
        }
        ensureActive()
        return result
    }

    private fun cursor(document: DocumentInput, budget: RecordBudget): DocumentCursor {
        while (document.end < AidokuHeader.BYTES) if (!document.fill()) break
        val start = document.buffer.copyOf(minOf(document.end, AidokuHeader.BYTES))
        val maxDepth = minOf(limits.maxDepth, MAX_DEPTH)
        return when (AidokuHeader.container(start)) {
            AidokuContainer.Json -> JsonCursor(document, budget, maxDepth, limits.maxTextBytes)
            AidokuContainer.BinaryPlist -> {
                if (!AidokuHeader.isSupported(start)) reject(BackupProblem.UnsupportedPropertyListVersion)
                PlistCursor(SegmentedBytes.read(document), budget, maxDepth, limits.maxTextBytes)
            }
            null -> reject(BackupProblem.NotABackup)
        }
    }

    private companion object {
        /** A known backup takes four levels: itself, a table, a record and its list. */
        const val MAX_DEPTH = 6
    }
}

/**
 * Tells Aidoku's formats from the start of a file: `{`, or `bplist` and two digits of a version. An Android
 * backup may start with those six letters, as the key and length of an unknown field, so only all eight
 * bytes count.
 */
internal object AidokuHeader {
    const val BYTES = 8
    private val propertyList = "bplist".encodeToByteArray()

    /** Whether more than the first [size] bytes of [start] are needed to choose a format. */
    fun needsMore(start: ByteArray, size: Int): Boolean = size < BYTES && mayBePropertyList(start, size)

    /** [start] holds the first [BYTES] bytes, or fewer if the file is shorter. */
    fun container(start: ByteArray): AidokuContainer? = when {
        start.firstOrNull() == '{'.code.toByte() -> AidokuContainer.Json
        start.size >= BYTES && mayBePropertyList(start, BYTES) -> AidokuContainer.BinaryPlist
        else -> null
    }

    /** Whether the property list that [start] begins has a version this decoder reads. */
    fun isSupported(start: ByteArray): Boolean = version(start).all { it == '0' }

    private fun mayBePropertyList(start: ByteArray, size: Int): Boolean =
        (0 until size).all { if (it < propertyList.size) start[it] == propertyList[it] else start[it] in '0'.code..'9'.code }

    private fun version(start: ByteArray) = (propertyList.size until BYTES).map { start[it].toInt().toChar() }
}
