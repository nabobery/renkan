package app.renkan.activation

import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.Base64

/** Accept only the publisher's headers. JarFile can accept repeated keys and fall back to individual sections. */
internal fun checkJarHeaders(manifest: ByteArray, signature: ByteArray, payload: Set<String>) {
    val digest = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(manifest))
    checkSections(manifest, payload, JarRefusal.MissingManifestSection) { main ->
        requireJar(main == mapOf("Manifest-Version" to "1.0"), JarRefusal.MainAttributes)
    }
    checkSections(signature, payload, JarRefusal.MissingSignatureSection) { main ->
        require(main.keys.all { it == "Signature-Version" || it == "Created-By" || it == "SHA-256-Digest-Manifest" })
        require(main["Signature-Version"] == "1.0")
        requireJar(main["SHA-256-Digest-Manifest"] == digest, JarRefusal.ManifestDigest)
    }
}

private fun checkSections(
    bytes: ByteArray,
    payload: Set<String>,
    missingSection: JarRefusal,
    checkMain: (Map<String, String>) -> Unit,
) {
    var main = true
    val remaining = payload.toMutableSet()
    val fields = linkedMapOf<String, String>()
    var key: String? = null
    val value = ByteArrayOutputStream()
    fun addField() {
        val name = key ?: return
        requireJar(fields.put(name, value.toByteArray().utf8()) == null, JarRefusal.DuplicateHeader)
        key = null
        value.reset()
    }
    for (line in bytes.lines()) {
        when {
            line.isEmpty() -> {
                addField()
                if (fields.isEmpty()) continue
                if (main) {
                    checkMain(fields)
                    main = false
                } else {
                    require(fields.keys.toList() == listOf("Name", "SHA-256-Digest"))
                    require(remaining.remove(fields.getValue("Name")))
                }
                fields.clear()
            }
            line[0] == SPACE -> {
                requireNotNull(key)
                require(value.size() + line.size <= 1025 && line.size > 1)
                value.write(line, 1, line.size - 1)
            }
            else -> {
                addField()
                val colon = (0 until line.size - 1).firstOrNull { line[it] == COLON && line[it + 1] == SPACE } ?: -1
                require(colon in 1..70 && line.size <= 1100 && fields.size < 3)
                key = line.copyOfRange(0, colon).utf8()
                value.write(line, colon + 2, line.size - colon - 2)
            }
        }
    }
    require(!main && fields.isEmpty() && key == null)
    requireJar(remaining.isEmpty(), missingSection)
}

private const val SPACE = ' '.code.toByte()
private const val COLON = ':'.code.toByte()
private const val CR = '\r'.code.toByte()
private const val LF = '\n'.code.toByte()

private fun ByteArray.utf8() = decodeToString(throwOnInvalidSequence = true)

/** Splits like [CharSequence.lineSequence], on CRLF, LF or CR, so a wrapped header can be joined before it is decoded. */
private fun ByteArray.lines(): List<ByteArray> {
    val lines = mutableListOf<ByteArray>()
    var start = 0
    var index = 0
    while (index < size) {
        val byte = this[index]
        if (byte == CR || byte == LF) {
            lines += copyOfRange(start, index)
            index += if (byte == CR && index + 1 < size && this[index + 1] == LF) 2 else 1
            start = index
        } else {
            index++
        }
    }
    lines += copyOfRange(start, size)
    return lines
}
