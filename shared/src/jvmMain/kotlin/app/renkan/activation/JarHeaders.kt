package app.renkan.activation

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
    var previous: String? = null
    for (line in bytes.decodeToString(throwOnInvalidSequence = true).lineSequence()) {
        when {
            line.isEmpty() -> {
                if (fields.isEmpty()) continue
                if (main) {
                    checkMain(fields)
                    main = false
                } else {
                    require(fields.keys.toList() == listOf("Name", "SHA-256-Digest"))
                    require(remaining.remove(fields.getValue("Name")))
                }
                previous = null
                fields.clear()
            }
            line.startsWith(' ') -> {
                val key = requireNotNull(previous)
                val value = fields.getValue(key)
                require(value.length + line.length <= 1025 && line.length > 1)
                fields[key] = value + line.substring(1)
            }
            else -> {
                val colon = line.indexOf(": ")
                require(colon in 1..70 && line.length <= 1100 && fields.size < 3)
                val key = line.substring(0, colon)
                requireJar(fields.put(key, line.substring(colon + 2)) == null, JarRefusal.DuplicateHeader)
                previous = key
            }
        }
    }
    require(!main && fields.isEmpty())
    requireJar(remaining.isEmpty(), missingSection)
}
