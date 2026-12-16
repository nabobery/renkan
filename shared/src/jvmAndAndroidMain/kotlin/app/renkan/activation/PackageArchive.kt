package app.renkan.activation

import java.io.EOFException
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipException
import java.util.zip.ZipFile

/** Decides from an untrusted package's bytes whether Android's parser may read it. */
internal object PackageArchive {

    private const val END_RECORD = 0x06054b50
    private const val END_RECORD_SIZE = 22
    private const val ZIP64_LOCATOR = 0x07064b50
    private const val ZIP64_LOCATOR_SIZE = 20
    private const val SCHEME_2 = 0x7109871a
    private val SIGNING_BLOCK_MAGIC = "APK Sig Block 42".encodeToByteArray()
    private const val MAX_CONTENT_BYTES = 32 * 1024 * 1024

    /** Android's names for a package's code files: `classes.dex`, `classes2.dex` and so on. */
    val CODE_FILE = Regex("""classes(\d{0,3})\.dex""")

    /**
     * Whether [file] has a signature of scheme 2 and expands to at most [maxContentBytes].
     *
     * Every Android version Renkan supports checks that signature, or one of a later scheme, over the
     * whole file. Without it, Android falls back to scheme 1, which covers only the entries Android
     * finds, so another reader of the same file could find unsigned code. Whether the signature holds
     * is left to Android, which expands entries before it knows who signed them, hence the limit.
     *
     * @throws IOException when [file] cannot be read now, which says nothing about its bytes.
     */
    fun mayBeParsed(file: Path, maxContentBytes: Int = MAX_CONTENT_BYTES): Boolean = try {
        hasScheme2Signature(ByteBuffer.wrap(Files.readAllBytes(file)).order(ByteOrder.LITTLE_ENDIAN)) && expandsWithin(file, maxContentBytes)
    } catch (_: ZipException) {
        false
    } catch (_: EOFException) {
        false
    } catch (_: IllegalArgumentException) {
        // Some versions report malformed entry names this way.
        false
    }

    /**
     * Whether the code of [file] contains [text], which must be ASCII. [file] must have passed
     * [mayBeParsed], which limits what this reads. Code that builds the text as it runs is not found.
     */
    fun codeContains(file: Path, text: String): Boolean = ZipFile(file.toFile()).use { zip ->
        val sought = text.encodeToByteArray()
        zip.entries().asSequence().filter { CODE_FILE.matches(it.name) }.any { entry ->
            val code = zip.getInputStream(entry).use { it.readBytes() }
            (0..code.size - sought.size).any { start -> sought.indices.all { code[start + it] == sought[it] } }
        }
    }

    /**
     * Looks where Android looks: in the block between the entries and the central directory. Anything
     * Android might read differently, such as a ZIP comment, counts as no signature.
     */
    private fun hasScheme2Signature(bytes: ByteBuffer): Boolean {
        val end = bytes.limit() - END_RECORD_SIZE
        if (end < ZIP64_LOCATOR_SIZE || bytes.getInt(end) != END_RECORD || bytes.getShort(end + 20) != 0.toShort()) return false
        if (bytes.getInt(end - ZIP64_LOCATOR_SIZE) == ZIP64_LOCATOR) return false
        val directorySize = bytes.getInt(end + 12)
        val directory = bytes.getInt(end + 16)
        if (directorySize < 0 || directory < 32 || directory.toLong() + directorySize != end.toLong()) return false

        val magic = directory - SIGNING_BLOCK_MAGIC.size
        if (SIGNING_BLOCK_MAGIC.indices.any { bytes.get(magic + it) != SIGNING_BLOCK_MAGIC[it] }) return false
        val sizeAfter = magic - 8
        val size = bytes.getLong(sizeAfter)
        if (size !in 24..directory - 8L) return false
        val start = directory - 8 - size.toInt()
        if (bytes.getLong(start) != size) return false

        var position = start + 8
        while (sizeAfter - position >= 12) {
            val length = bytes.getLong(position)
            if (length !in 4..sizeAfter - position - 8L) return false
            if (bytes.getInt(position + 8) == SCHEME_2) return true
            position += 8 + length.toInt()
        }
        return false
    }

    private fun expandsWithin(file: Path, maxBytes: Int): Boolean = ZipFile(file.toFile()).use { zip ->
        val chunk = ByteArray(64 * 1024)
        var room = maxBytes.toLong()
        for (entry in zip.entries()) {
            // Android reserves what the directory declares, so the declared size counts as well.
            if (entry.size > room) return false
            zip.getInputStream(entry).use { content ->
                while (true) {
                    val count = content.read(chunk)
                    if (count == -1) break
                    room -= count
                    if (room < 0) return false
                }
            }
        }
        true
    }
}
