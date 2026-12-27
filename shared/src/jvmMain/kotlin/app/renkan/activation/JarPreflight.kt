package app.renkan.activation

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.text.Normalizer
import java.util.TreeSet
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.ensureActive

/** The desktop package profile uses a single ordinary ZIP directory, in local entry order. */
internal object JarPreflight {
    const val XML = "AndroidManifest.xml"
    const val ANDROID_ASSET = "assets/cronet-runtime.apk"
    const val MANIFEST = "META-INF/MANIFEST.MF"
    const val SIGNATURE = "META-INF/CERT.SF"
    private const val BLOCK = "META-INF/CERT.RSA"
    val machinery = setOf(MANIFEST, SIGNATURE, BLOCK)
    private const val MAX_ENTRIES = 10_000
    private const val MAX_EXPANDED = 32 * 1024 * 1024
    private const val MAX_METADATA = 1024 * 1024
    private const val DESCRIPTOR = 8

    fun directory(bytes: ByteArray): Map<String, Int> {
        val data = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val end = bytes.size - 22
        requireJar(end >= 0 && data.getInt(end) == 0x06054b50 && data.shortAt(end + 20) == 0, JarRefusal.EndRecord)
        val count = data.shortAt(end + 10)
        requireJar(count in 1..MAX_ENTRIES && data.shortAt(end + 8) == count && data.getInt(end + 4) == 0, JarRefusal.EntryCount)
        val start = data.getInt(end + 16)
        require(start in 0..end && data.getInt(end + 12) == end - start)
        var record = start
        var local = 0
        var room = MAX_EXPANDED
        val entries = linkedMapOf<String, Int>()
        val paths = TreeSet<String>()
        repeat(count) {
            requireJar(record <= end - 46, JarRefusal.TruncatedRecord)
            require(data.getInt(record) == 0x02014b50)
            val flags = data.shortAt(record + 8)
            val method = data.shortAt(record + 10)
            val stored = data.getInt(record + 20)
            val size = data.getInt(record + 24)
            val length = data.shortAt(record + 28)
            val extra = data.shortAt(record + 30)
            require(flags and 0x080e == flags && method in setOf(ZipEntry.STORED, ZipEntry.DEFLATED))
            require(method != ZipEntry.STORED || (size == stored && flags and 14 == 0))
            requireJar(stored in 0..start && size in 0..room, JarRefusal.DeclaredSize)
            room -= size
            require(length in 1..1024 && record + 46 + length + extra <= end)
            require(data.getInt(record + 32) == 0 && data.getInt(record + 42) == local)
            val name = bytes.decodeToString(record + 46, record + 46 + length, throwOnInvalidSequence = true)
            checkPath(name, paths)
            if (name == XML || name in machinery) require(size in 1..MAX_METADATA)
            entries[name] = size
            data.checkExtras(record + 46 + length, extra)

            require(local <= start - 30 && data.getInt(local) == 0x04034b50)
            requireJar(data.shortAt(local + 6) == flags && data.shortAt(local + 8) == method, JarRefusal.LocalMethod)
            requireJar(data.shortAt(local + 26) == length && local + 30 + length <= start, JarRefusal.LocalNameLength)
            requireJar((0 until length).all { data[local + 30 + it] == data[record + 46 + it] }, JarRefusal.LocalName)
            val padding = data.shortAt(local + 28)
            val body = local + 30 + length + padding
            require(body + stored <= start)
            data.checkExtras(local + 30 + length, padding)
            val streamed = flags and DESCRIPTOR != 0
            for (offset in 0..8 step 4) {
                val field = data.getInt(local + 14 + offset)
                requireJar((streamed && field == 0) || field == data.getInt(record + 16 + offset), JarRefusal.LocalFields)
            }
            local = body + stored
            if (streamed) {
                require(local <= start - 12)
                if (data.getInt(local) == 0x08074b50) local += 4
                require(local <= start - 12)
                requireJar((0..8 step 4).all { data.getInt(local + it) == data.getInt(record + 16 + it) }, JarRefusal.Descriptor)
                local += 12
            }
            record += 46 + length + extra
        }
        require(record == end && local == start)
        requireJar(entries.keys.containsAll(machinery) && XML in entries, JarRefusal.MissingEntry)
        for (path in paths) {
            val prefix = "$path/"
            requireJar(paths.ceiling(prefix)?.startsWith(prefix) != true, JarRefusal.PathConflict)
        }
        return entries
    }

    private fun ByteBuffer.shortAt(at: Int) = getShort(at).toInt() and 0xffff

    private fun ByteBuffer.checkExtras(start: Int, length: Int) {
        var at = start
        val end = start + length
        while (at < end) {
            if (get(at) == 0.toByte() && (at until end).all { get(it) == 0.toByte() }) return
            require(end - at >= 4)
            val tag = shortAt(at)
            val size = shortAt(at + 2)
            require(tag == 0xcafe || tag == 0xd935 || tag == 0x5455)
            at += 4 + size
            require(at <= end)
        }
    }

    private fun checkPath(name: String, paths: MutableSet<String>) {
        requireJar(Normalizer.isNormalized(name, Normalizer.Form.NFC), JarRefusal.InvalidName)
        requireJar(name.none { it == '\\' || it == ':' || it.isISOControl() }, JarRefusal.InvalidName)
        requireJar(name.split('/').all { it.isNotBlank() && !it.endsWith('.') && !it.endsWith(' ') }, JarRefusal.InvalidName)
        val path = name.lowercase()
        requireJar(paths.add(path), JarRefusal.DuplicateName)
        requireJar(!path.startsWith("meta-inf/versions/"), JarRefusal.VersionedEntry)
        requireJar(path.substringAfterLast('.') !in setOf("jar", "so", "dll", "dylib", "jnilib", "dex"), JarRefusal.ForbiddenType)
        requireJar(!path.endsWith(".apk") || name == ANDROID_ASSET, JarRefusal.ForbiddenType)
        requireJar(!path.endsWith(".class") || name.endsWith(".class"), JarRefusal.ForbiddenType)
    }

    /** JarFile can parse signature files and stop reading entries at their declared size. Check actual EOF first. */
    suspend fun checkExpansion(bytes: ByteArray, entries: Map<String, Int>): Sha256 {
        val payload = MessageDigest.getInstance("SHA-256")
        val scratch = ByteArray(32 * 1024)
        val headers = mutableMapOf<String, ByteArray>()
        ZipInputStream(bytes.inputStream()).use { zip ->
            for ((name, size) in entries) {
                require(zip.nextEntry?.name == name)
                val header = if (name == MANIFEST || name == SIGNATURE) ByteArray(size) else null
                val signed = name !in machinery
                var read = 0
                while (true) {
                    coroutineContext.ensureActive()
                    val count = zip.read(scratch, 0, minOf(scratch.size, size - read + 1))
                    if (count < 0) break
                    requireJar(count <= size - read, JarRefusal.ExpandedSize)
                    if (header != null) scratch.copyInto(header, read, 0, count)
                    if (signed) payload.update(scratch, 0, count)
                    read += count
                }
                requireJar(read == size, JarRefusal.ExpandedSize)
                if (header != null) headers[name] = header
            }
            require(zip.nextEntry == null)
        }
        checkJarHeaders(headers.getValue(MANIFEST), headers.getValue(SIGNATURE), entries.keys - machinery)
        return payload.result()
    }
}
