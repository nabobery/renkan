package app.renkan.activation

import app.renkan.catalog.PackageFormat
import javax.xml.stream.XMLInputFactory
import javax.xml.stream.XMLStreamConstants
import javax.xml.stream.XMLStreamReader

private const val ANDROID = "http://schemas.android.com/apk/res/android"
private const val FEATURE = "tachiyomi.extension"
private const val NAME = "tachiyomix.name"
private const val LIBRARY = "tachiyomix.extensionLib"
private const val WARNING = "tachiyomix.contentWarning"
private const val NSFW = "tachiyomi.extension.nsfw"
private const val CLASSES = "tachiyomi.extension.class"
private val identifier = Regex("[a-zA-Z_$][a-zA-Z0-9_$]*")

/** Only called on the signed XML entry, after every payload has passed verification. */
internal fun extensionManifest(bytes: ByteArray, signer: Sha256, digest: Sha256, paths: Set<String>): InspectedPackage {
    val factory = XMLInputFactory.newDefaultFactory().apply {
        setProperty(XMLInputFactory.SUPPORT_DTD, false)
        setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false)
    }
    val xml = factory.createXMLStreamReader(bytes.decodeToString(throwOnInvalidSequence = true).removePrefix("\uFEFF").reader())
    try {
        require(xml.characterEncodingScheme?.equals("UTF-8", ignoreCase = true) != false)
        val metadata = mutableMapOf<String, Any>()
        var packageName: String? = null
        var versionName: String? = null
        var versionCode: Long? = null
        var feature = false
        var application = false
        var inApplication = false
        var depth = 0
        while (xml.hasNext()) {
            when (xml.next()) {
                XMLStreamConstants.DTD, XMLStreamConstants.ENTITY_REFERENCE -> throw IllegalArgumentException("Unexpected XML declaration")
                XMLStreamConstants.START_ELEMENT -> {
                    depth++
                    require(depth <= 32 && xml.namespaceURI.isNullOrEmpty())
                    when (xml.localName) {
                        "manifest" -> {
                            require(depth == 1 && packageName == null)
                            packageName = requireNotNull(xml.getAttributeValue("", "package"))
                            require(packageName.split('.').all(identifier::matches))
                            versionName = xml.android("versionName")
                            val code = xml.android("versionCode")
                            versionCode = code.toLong()
                            require(versionCode >= 0 && versionCode.toString() == code)
                        }
                        "uses-feature" -> {
                            if (xml.getAttributeValue(ANDROID, "name") == FEATURE) {
                                require(depth == 2 && !feature)
                                feature = true
                            }
                        }
                        "application" -> {
                            require(depth == 2 && !application)
                            application = true
                            inApplication = true
                        }
                        "meta-data" -> {
                            val name = xml.android("name")
                            if (name in setOf(NAME, LIBRARY, WARNING, NSFW, CLASSES)) {
                                require(depth == 3 && inApplication && name !in metadata)
                                require(xml.getAttributeValue(ANDROID, "resource") == null)
                                val value = xml.android("value")
                                metadata[name] = if (name == WARNING || name == NSFW) {
                                    require(value in listOf("0", "1", "2"))
                                    value.toInt()
                                } else value
                            }
                        }
                    }
                }
                XMLStreamConstants.END_ELEMENT -> {
                    if (depth == 2) inApplication = false
                    depth--
                }
            }
        }
        require(feature && application && NAME in metadata && LIBRARY in metadata && WARNING in metadata)
        if (NSFW in metadata) require(metadata[NSFW] == if (metadata[WARNING] == 0) 0 else 1)
        val manifest = PackageManifest(
            requireNotNull(packageName), requireNotNull(versionCode), requireNotNull(versionName), setOf(FEATURE), metadata,
        )
        val facts = requireNotNull(manifest.describe(setOf(signer), digest))
        require(facts.entryClasses.distinct().size == facts.entryClasses.size)
        for (entry in facts.entryClasses) {
            require(entry.split('.').all(identifier::matches))
            requireJar(entry.replace('.', '/') + ".class" in paths, JarRefusal.EntryClass)
        }
        return facts.copy(format = PackageFormat.Jar, versionName = versionName, containsAndroidCode = JarPreflight.ANDROID_ASSET in paths)
    } finally {
        xml.close()
    }
}

private fun XMLStreamReader.android(name: String): String =
    requireNotNull(getAttributeValue(ANDROID, name)).also { require(it.isNotBlank() && it == it.trim()) }
