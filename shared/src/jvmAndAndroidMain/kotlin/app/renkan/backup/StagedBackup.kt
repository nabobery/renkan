package app.renkan.backup

import app.renkan.activation.Sha256
import app.renkan.backup.PreviewProblem.Incomplete
import app.renkan.library.access.ArchiveStaging
import java.io.InputStream
import java.nio.file.Files
import java.security.MessageDigest
import kotlinx.coroutines.withContext

internal class PreviewRefusal(val problem: PreviewProblem) : Exception()

internal class StagedBackup(val contents: BackupContents, val digest: Sha256, val chosen: AndroidBackupApp?, val usage: RestoreUsage?)

/** Counts physical bytes below both format detection and prefix replay. */
internal class MeasuredInput(private val source: InputStream) : InputStream() {
    private val hash = MessageDigest.getInstance("SHA-256")
    private var bytes = 0L
    private var ended = false

    override fun read(): Int = source.read().also {
        if (it < 0) ended = true else {
            hash.update(it.toByte())
            bytes++
        }
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int = source.read(b, off, len).also {
        if (it < 0) ended = true else {
            hash.update(b, off, it)
            bytes += it
        }
    }

    override fun skip(n: Long): Long = throw UnsupportedOperationException()
    override fun close() = source.close()

    fun finish(size: Long): Sha256 {
        if (!ended || bytes != size) throw PreviewRefusal(Incomplete)
        return Sha256(hash.digest().toHexString())
    }
}

/** The provider's declared length is also the most disk space admitted for this copy. */
private class AdmittedInput(private val input: InputStream, private var remaining: Long) : InputStream() {
    override fun read(): Int = throw UnsupportedOperationException()

    override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
        val request = if (remaining < length) remaining.toInt() + 1 else length
        val read = input.read(bytes, offset, request)
        if (read > remaining) throw PreviewRefusal(Incomplete)
        if (read > 0) remaining -= read
        return read
    }

    override fun close() = input.close()
}

internal suspend fun PickedBackup.stage(
    staging: ArchiveStaging,
    decode: BackupDecode,
    limits: BackupLimits,
    publish: (BackupState) -> Unit,
    namedApp: suspend () -> AndroidBackupApp,
    checkSpace: (suspend (RestoreUsage) -> Unit)? = null,
): StagedBackup = read { stream, size ->
    val admitted = if (checkSpace == null) stream else {
        if (size != null && size < 0) throw PreviewRefusal(Incomplete)
        if (size != null && size > limits.maxCompressedBytes) throw PreviewRefusal(PreviewProblem.TooLarge)
        checkSpace(RestoreUsage(RestorePhase.Stage, size ?: limits.maxCompressedBytes))
        if (size == null) stream else AdmittedInput(stream, size)
    }
    staging.withStagedCopy({ admitted }) { copy ->
        val length = Files.size(copy)
        if (size != null && length != size) throw PreviewRefusal(Incomplete)
        var passNumber = 0
        lateinit var wire: DecodeUsage
        suspend fun pass(app: AndroidBackupApp?): Pair<BackupDecoding, Sha256> {
            publish(BackupState.Working(PreviewStep.Reading))
            var measured: MeasuredInput? = null
            passNumber++
            checkSpace?.invoke(RestoreUsage(RestorePhase.BeforeDecode, length, passNumber))
            wire = DecodeUsage()
            val result = withContext(wire) {
                decode.decode(app) {
                    check(measured == null)
                    MeasuredInput(Files.newInputStream(copy)).also { measured = it }
                }
            }
            when (result) {
                is BackupDecoding.Refused -> throw PreviewRefusal(result.problem.forPreview())
                is BackupDecoding.AidokuDecoded -> throw PreviewRefusal(PreviewProblem.UnsupportedFormat)
                else -> Unit
            }
            if (Files.size(copy) != length) throw PreviewRefusal(Incomplete)
            val hash = measured?.finish(length) ?: throw PreviewRefusal(Incomplete)
            checkSpace?.invoke(RestoreUsage(RestorePhase.Decode, length, passNumber, wire.bytes, wire.records))
            return result to hash
        }
        val (first, digest) = pass(null)
        val chosen = if (first is BackupDecoding.SourceAppNeeded) {
            publish(BackupState.AppNeeded(buildSet { addAll(first.choices) }))
            namedApp().also { if (it !in first.choices) throw PreviewRefusal(PreviewProblem.Unreadable) }
        } else null
        val result = if (chosen == null) first else {
            val (second, actual) = pass(chosen)
            if (actual != digest) throw PreviewRefusal(Incomplete)
            second
        }
        if (result !is BackupDecoding.Decoded) throw PreviewRefusal(PreviewProblem.Unreadable)
        try {
            val usage = if (checkSpace == null) null else result.snapshot.usage(length, passNumber, wire).also { checkSpace(it) }
            val contents = androidContents(result, size != null, limits)
            val ready = usage?.copy(
                phase = RestorePhase.Preview,
                searchWork = contents.searchWork,
                acceptedSearches = contents.searches.count { it is SearchDecision.Accepted },
            )
            StagedBackup(contents, digest, chosen, ready)
        } catch (failure: BackupRejection) {
            throw PreviewRefusal(failure.problem.forPreview())
        }
    }
}
