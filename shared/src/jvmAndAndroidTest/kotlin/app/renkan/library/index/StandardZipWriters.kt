package app.renkan.library.index

import java.io.ByteArrayOutputStream
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.apache.commons.compress.archivers.zip.Zip64Mode
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream
import org.apache.commons.compress.utils.SeekableInMemoryByteChannel

/** Archives written by the JDK. Deflated entries get signed data descriptors with 4-byte sizes. */
object JdkZip {

    fun write(files: List<Pair<String, ByteArray>>, method: Int): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            for ((name, data) in files) {
                val entry = ZipEntry(name)
                entry.method = method
                if (method == ZipEntry.STORED) {
                    entry.size = data.size.toLong()
                    entry.compressedSize = data.size.toLong()
                    entry.crc = CRC32().apply { update(data) }.value
                }
                zip.putNextEntry(entry)
                zip.write(data)
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }
}

/** Archives written by Commons Compress, streamed or into a seekable channel. */
object CommonsZip {

    /** Deflated entries followed by data descriptors, with 8-byte sizes under [Zip64Mode.Always]. */
    fun stream(files: List<Pair<String, ByteArray>>, mode: Zip64Mode): ByteArray {
        val out = ByteArrayOutputStream()
        ZipArchiveOutputStream(out).use { zip -> write(zip, files, mode) }
        return out.toByteArray()
    }

    /** Deflated entries whose local headers are rewritten with their sizes, in ZIP64 fields under [Zip64Mode.Always]. */
    fun seekable(files: List<Pair<String, ByteArray>>, mode: Zip64Mode): ByteArray {
        val channel = SeekableInMemoryByteChannel()
        ZipArchiveOutputStream(channel).use { zip -> write(zip, files, mode) }
        return channel.array().copyOf(channel.size().toInt())
    }

    private fun write(zip: ZipArchiveOutputStream, files: List<Pair<String, ByteArray>>, mode: Zip64Mode) {
        zip.setUseZip64(mode)
        for ((name, data) in files) {
            zip.putArchiveEntry(ZipArchiveEntry(name).apply { method = ZipEntry.DEFLATED })
            zip.write(data)
            zip.closeArchiveEntry()
        }
    }
}
