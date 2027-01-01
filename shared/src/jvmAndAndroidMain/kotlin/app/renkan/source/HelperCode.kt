package app.renkan.source

import app.renkan.activation.Sha256
import app.renkan.source.SourceWire.each
import app.renkan.source.SourceWire.text
import java.io.DataInputStream
import java.io.DataOutputStream

/**
 * What an open says of the code that follows it in [HelperFrameType.Code] frames: the digest of the
 * approved package, the classes to start, how many entries come and exactly how many bytes carry them.
 */
internal class HelperCodeManifest(val digest: Sha256, val entryClasses: List<String>, val entries: Int, val bytes: Int) {
    internal fun write(output: DataOutputStream) = output.run {
        write(digest.hex.hexToByteArray())
        each(entryClasses) { text(it) }
        writeInt(entries)
        writeInt(bytes)
    }

    internal companion object {
        private const val DIGEST_BYTES = 32

        /** The bytes [write] makes, or null when a name cannot be written. Known before anything is written. */
        fun size(entryClasses: List<String>): Int? {
            var size = DIGEST_BYTES + 3 * Int.SIZE_BYTES
            for (name in entryClasses) size += Int.SIZE_BYTES + (HelperCode.nameBytes(name) ?: return null)
            return size
        }

        fun read(input: DataInputStream): HelperCodeManifest? = input.run {
            val digest = Sha256(ByteArray(DIGEST_BYTES).also(::readFully).toHexString())
            val entryClasses = each(HelperCode.MAX_ENTRIES) { text(HelperCode.MAX_NAME) }
            val entries = readInt()
            val bytes = readInt()
            HelperCodeManifest(digest, entryClasses, entries, bytes).takeIf { it.valid() }
        }
    }

    /** Whether a reader can accept this manifest, whoever wrote it. */
    private fun valid(): Boolean =
        entries in 1..HelperCode.MAX_ENTRIES && bytes in 1..HelperCode.MAX_STREAM_BYTES && entryClasses.isNotEmpty() &&
            entryClasses.size <= entries && entryClasses.distinct().size == entryClasses.size &&
            entryClasses.all { HelperCode.isClassName(it) && HelperCode.nameBytes(HelperCode.classEntry(it)) != null }
}

/** One class or resource of a verified package, by its path in the package. Its [content] is read only when it is sent. */
internal class HelperCodeEntry(val name: String, val size: Int, val content: () -> ByteArray)

/**
 * The code of one verified version, as an open delivers it: the [manifest] that goes in the open, then
 * [frames], the payloads of the [HelperFrameType.Code] frames that follow it. Each entry is its name as
 * [SourceWire] text, then the length of its content and the content. Nothing is a path, and nothing is
 * serialized as a Java object.
 */
internal class HelperCodeStream private constructor(val manifest: HelperCodeManifest, private val entries: List<HelperCodeEntry>) {
    /**
     * The Code payloads in order, each of at most [HelperWire.MAX_DATA] bytes, made one at a time so no
     * more than one entry and one frame are copied at once. Use it once.
     */
    fun frames(): Iterator<ByteArray> = iterator {
        val frame = ByteArray(HelperWire.MAX_DATA)
        var filled = 0
        suspend fun SequenceScope<ByteArray>.put(bytes: ByteArray) {
            var from = 0
            while (from < bytes.size) {
                val count = minOf(bytes.size - from, frame.size - filled)
                bytes.copyInto(frame, filled, from, from + count)
                filled += count
                from += count
                if (filled == frame.size) {
                    yield(frame.copyOf())
                    filled = 0
                }
            }
        }
        var sent = 0L
        for (entry in entries) {
            val content = entry.content()
            check(content.size == entry.size) { "${entry.name} changed size after it was verified." }
            val head = SourceWire.bytes { text(entry.name) }
            put(head)
            put(SourceWire.bytes { writeInt(content.size) })
            put(content)
            sent += head.size + Int.SIZE_BYTES + content.size
        }
        check(sent == manifest.bytes.toLong()) { "The code is not the length its manifest gives." }
        if (filled > 0) yield(frame.copyOf(filled))
    }

    companion object {
        /**
         * The stream for [entries] in their order, or null when a reader would refuse it: more than
         * [HelperCode.MAX_ENTRIES] entries or [HelperCode.MAX_CONTENT] bytes of content, a name that is empty,
         * longer than [HelperCode.MAX_NAME] bytes or given twice, or an entry class without its class file.
         */
        fun of(digest: Sha256, entryClasses: List<String>, entries: List<HelperCodeEntry>): HelperCodeStream? {
            if (entries.isEmpty() || entries.size > HelperCode.MAX_ENTRIES) return null
            var content = 0L
            var stream = 0L
            val names = HashSet<String>()
            for (entry in entries) {
                val name = HelperCode.nameBytes(entry.name) ?: return null
                if (entry.size < 0 || !names.add(entry.name)) return null
                content += entry.size
                stream += Int.SIZE_BYTES + name + Int.SIZE_BYTES + entry.size
            }
            if (content > HelperCode.MAX_CONTENT || stream > HelperCode.MAX_STREAM_BYTES) return null
            if (entryClasses.isEmpty() || entryClasses.distinct().size != entryClasses.size) return null
            if (!entryClasses.all { HelperCode.isClassName(it) && HelperCode.classEntry(it) in names }) return null
            return HelperCodeStream(HelperCodeManifest(digest, entryClasses, entries.size, stream.toInt()), entries)
        }
    }
}

/** The code a helper received whole: each entry's content by its name, in the order it came. */
internal class HelperCode(val digest: Sha256, val entryClasses: List<String>, val entries: Map<String, ByteArray>) {
    companion object {
        /** Entries of a package, as ADR 0039 allows. */
        const val MAX_ENTRIES = 10_000

        /** The UTF-8 bytes of one entry's name. */
        const val MAX_NAME = 1_024

        /** All expanded entries together. */
        const val MAX_CONTENT = 32 * 1024 * 1024

        /** The most Code frames carry for one open: every entry's content, name and two lengths. */
        const val MAX_STREAM_BYTES = MAX_CONTENT + MAX_ENTRIES * (2 * Int.SIZE_BYTES + MAX_NAME)

        /** How many bytes [name] takes, or null when it is empty, too long or not whole UTF-8. */
        fun nameBytes(name: String): Int? {
            if (name.isEmpty()) return null
            val bytes = name.encodeToByteArray()
            if (bytes.size > MAX_NAME || bytes.decodeToString() != name) return null
            return bytes.size
        }

        fun classEntry(className: String): String = className.replace('.', '/') + ".class"

        private val identifier = Regex("[\\p{L}_$][\\p{L}\\p{N}_$]*")

        fun isClassName(name: String): Boolean = name.split('.').all(identifier::matches)
    }
}

/**
 * Receives the code an open declared, on the helper's side, as its Code frames come. It keeps only what
 * the manifest allows: a frame beyond the declared bytes, an entry beyond the declared count, a name or
 * content that breaks the bounds of [HelperCode], a name given twice or code that ends within an entry
 * breaks the protocol. Content is allocated for one entry at a time, once its length was checked against
 * the bytes still to come.
 */
internal class HelperCodeReader(private val manifest: HelperCodeManifest) {
    private val entries = LinkedHashMap<String, ByteArray>()
    private var received = 0
    private var content = 0L

    /** The length field being read, and how much of it. */
    private val field = ByteArray(Int.SIZE_BYTES)
    private var fieldFilled = 0

    /** The name or content being read, and how much of it. */
    private var part: ByteArray? = null
    private var partFilled = 0

    /** The name of the entry whose content comes next, once its name came whole. */
    private var entryName: String? = null

    /** Whether every declared byte came, after which no Code frame may. */
    val complete: Boolean get() = received == manifest.bytes

    fun take(payload: ByteArray) {
        if (payload.isEmpty()) throw HelperProtocolException("A Code frame carries nothing.")
        if (payload.size > manifest.bytes - received) throw HelperProtocolException("The code is longer than its open said.")
        var at = 0
        while (at < payload.size) {
            val count = step(payload, at)
            at += count
            received += count
            part?.let { if (partFilled == it.size) ended(it) }
        }
        if (complete) finish()
    }

    /** The code, once [complete]. */
    fun code(): HelperCode {
        check(complete) { "The code has not all come." }
        return HelperCode(manifest.digest, manifest.entryClasses, entries)
    }

    /** Copies what [payload] has of the part being read, from [at], and returns how many bytes that took. */
    private fun step(payload: ByteArray, at: Int): Int {
        part?.let { bytes ->
            val count = minOf(bytes.size - partFilled, payload.size - at)
            payload.copyInto(bytes, partFilled, at, at + count)
            partFilled += count
            return count
        }
        val count = minOf(field.size - fieldFilled, payload.size - at)
        payload.copyInto(field, fieldFilled, at, at + count)
        fieldFilled += count
        if (fieldFilled == field.size) {
            fieldFilled = 0
            // [received] does not count this step yet.
            length(bigEndian(field), still = manifest.bytes - received - count)
        }
        return count
    }

    private fun length(value: Int, still: Int) {
        val name = entryName
        if (name == null) {
            if (entries.size == manifest.entries) throw HelperProtocolException("The code has more entries than its open said.")
            if (value !in 1..HelperCode.MAX_NAME || value > still) throw HelperProtocolException("An entry name cannot be $value bytes.")
        } else if (value < 0 || value > HelperCode.MAX_CONTENT - content || value > still) {
            throw HelperProtocolException("Entry $name cannot carry $value bytes.")
        }
        val bytes = ByteArray(value)
        if (name != null) content += value
        if (value == 0) ended(bytes) else {
            part = bytes
            partFilled = 0
        }
    }

    /** A name or a content came whole. */
    private fun ended(bytes: ByteArray) {
        part = null
        val name = entryName
        if (name != null) {
            entries[name] = bytes
            entryName = null
            return
        }
        val text = try {
            bytes.decodeToString(throwOnInvalidSequence = true)
        } catch (_: CharacterCodingException) {
            throw HelperProtocolException("An entry has a name that is not whole UTF-8.")
        }
        if (HelperCode.nameBytes(text) != bytes.size) throw HelperProtocolException("An entry has a name that is not whole UTF-8.")
        if (text in entries) throw HelperProtocolException("Entry $text came twice.")
        entryName = text
    }

    private fun finish() {
        if (part != null || entryName != null || fieldFilled != 0) throw HelperProtocolException("The code ends within an entry.")
        if (entries.size != manifest.entries) throw HelperProtocolException("The code has fewer entries than its open said.")
        val missing = manifest.entryClasses.firstOrNull { HelperCode.classEntry(it) !in entries }
        if (missing != null) throw HelperProtocolException("The code has no class for $missing.")
    }

    private fun bigEndian(bytes: ByteArray): Int =
        (bytes[0].toInt() and 0xFF shl 24) or (bytes[1].toInt() and 0xFF shl 16) or (bytes[2].toInt() and 0xFF shl 8) or (bytes[3].toInt() and 0xFF)
}
