package app.renkan.activation.inventory

import app.renkan.activation.PackageFiles
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.security.MessageDigest
import java.util.zip.ZipInputStream

internal class InventoryRefusal(reason: String) : RuntimeException(reason)

internal fun accept(condition: Boolean, reason: String) {
    if (!condition) throw InventoryRefusal(reason)
}

private inline fun <T> checkedInput(read: () -> T): T = try {
    read()
} catch (_: IOException) {
    throw InventoryRefusal("Unreadable or truncated input")
} catch (_: IllegalArgumentException) {
    throw InventoryRefusal("Malformed input")
}

internal fun verifiedJars(directory: Path): Map<String, ByteArray> = checkedInput {
    val names = mutableSetOf<String>()
    Files.newDirectoryStream(directory).use { files ->
        for (file in files) {
            accept(names.size < 12 && Files.isRegularFile(file, NOFOLLOW_LINKS), "Unexpected directory contents")
            names += file.fileName.toString()
        }
    }
    accept(names.remove("SHA256SUMS"), "Missing SHA256SUMS")
    fun snapshot(name: String, limit: Int): ByteArray =
        Files.newInputStream(directory.resolve(name), NOFOLLOW_LINKS).use {
            it.readNBytes(limit + 1).also { bytes -> accept(bytes.size <= limit, "Input size") }
        }
    val pin = Regex("([0-9a-fA-F]{64}) [ *]([A-Za-z0-9_.-]+[.]jar)")
    val jars = sortedMapOf<String, ByteArray>()
    val sums = snapshot("SHA256SUMS", 16 * 1024).decodeToString(throwOnInvalidSequence = true)
    for (line in sums.removeSuffix("\n").lineSequence()) {
        val (digest, name) = pin.matchEntire(line)?.destructured ?: throw InventoryRefusal("Malformed SHA256SUMS")
        accept(names.remove(name), "Duplicate or missing JAR")
        val bytes = snapshot(name, PackageFiles.MAX_PACKAGE_BYTES)
        accept(MessageDigest.getInstance("SHA-256").digest(bytes).toHexString().equals(digest, true), "SHA-256 mismatch")
        jars[name] = bytes
    }
    accept(names.isEmpty() && jars.isNotEmpty(), "Unexpected directory contents")
    jars
}

internal const val CLASS_LIMIT = 1024 * 1024

internal fun readJar(bytes: ByteArray): Map<String, ClassFile> = checkedInput {
    val end = bytes.size - 22
    accept(end >= 0 && bytes.size <= PackageFiles.MAX_PACKAGE_BYTES, "JAR size")
    val data = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    fun short(at: Int) = data.getShort(at).toInt() and 0xffff
    accept(data.getInt(end) == 0x06054b50 && short(end + 20) == 0 && data.getInt(end + 4) == 0, "End record")
    val count = short(end + 10)
    accept(count in 1..10_000 && short(end + 8) == count, "Entry count")
    var record = data.getInt(end + 16)
    accept(record in 0..end && data.getInt(end + 12) == end - record, "Directory size")
    val classes = mutableMapOf<String, ClassFile>()
    val budget = SymbolBudget()
    val names = mutableSetOf<String>()
    var room = 32 * 1024 * 1024
    ZipInputStream(bytes.inputStream()).use { zip ->
        repeat(count) {
            accept(record <= end - 46 && data.getInt(record) == 0x02014b50, "Directory entry")
            val length = short(record + 28)
            val start = record + 46
            val next = start + length + short(record + 30) + short(record + 32)
            accept(length in 1..1024 && next <= end, "Entry name length")
            val name = bytes.decodeToString(start, start + length, throwOnInvalidSequence = true)
            accept(name.none { it == '\\' || it == ':' || it.isISOControl() }, "Entry path")
            accept(name.removeSuffix("/").split('/').all { it.isNotBlank() && it != "." && it != ".." }, "Entry path")
            accept(names.add(name) && !name.endsWith(".jar", true) && !name.startsWith("META-INF/versions/", true), "Entry name")
            val size = data.getInt(record + 24)
            val isClass = name.endsWith(".class")
            accept(size in 0..room && (!isClass || size <= CLASS_LIMIT), "Entry size")
            room -= size
            val entry = zip.nextEntry ?: throw InventoryRefusal("Missing entry")
            accept(entry.name == name && entry.method == short(record + 10), "Local entry")
            val content = if (isClass) zip.readNBytes(size) else null
            if (!isClass) zip.skipNBytes(size.toLong())
            accept(zip.read() == -1 && entry.size == size.toLong() && entry.crc.toInt() == data.getInt(record + 16), "Expansion")
            if (content != null) {
                val type = readClass(content, budget)
                accept(name == type.name + ".class", "Class name")
                classes[type.name] = type
            }
            record = next
        }
        accept(record == end && zip.nextEntry == null && classes.isNotEmpty(), "Incomplete JAR")
    }
    classes
}
