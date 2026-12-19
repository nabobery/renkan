package app.renkan.backup

import app.renkan.library.access.ArchiveStaging
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.GZIPOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** The file stays private and valid only for the duration of [use]. The caller supplies a private staging directory. */
internal suspend fun <T> AndroidExport.withVerifiedFile(directory: Path, limits: BackupLimits, use: suspend (Path) -> T): T =
    withContext(Dispatchers.IO) {
        ArchiveStaging(directory, limits.maxCompressedBytes).newFile().use { staged ->
            val size = Files.newOutputStream(staged.path).use { output ->
                val bounded = LimitedOutput(output, limits.maxCompressedBytes)
                GZIPOutputStream(bounded).use { gzip ->
                    AndroidBackupEncoder(limits).encode(this@withVerifiedFile) { bytes, count -> gzip.write(bytes, 0, count) }
                }
                bounded.size
            }
            val decoded = CompressedBackup(limits.copy(maxCompressedBytes = size)).decode(snapshot.app) { Files.newInputStream(staged.path) }
            check(decoded is BackupDecoding.Decoded && decoded.encoding == BackupEncoding.VerifiedGzip && decoded.snapshot == snapshot)
            ensureActive()
            use(staged.path)
        }
    }

private class LimitedOutput(private val output: OutputStream, private val limit: Long) : OutputStream() {
    var size = 0L
        private set

    override fun write(value: Int) {
        require(size < limit)
        output.write(value)
        size++
    }

    override fun write(bytes: ByteArray, offset: Int, length: Int) {
        require(length <= limit - size)
        output.write(bytes, offset, length)
        size += length
    }
}
