package app.renkan.catalog

/** Writes Protobuf wire format field by field, including forms a well-behaved encoder never writes. */
class ProtoWriter {
    private val bytes = ArrayList<Byte>()

    fun raw(vararg values: Int) {
        values.forEach { bytes.add(it.toByte()) }
    }

    fun raw(values: ByteArray) {
        values.forEach { bytes.add(it) }
    }

    fun rawVarint(value: Long) {
        var rest = value
        while (rest and 0x7FL.inv() != 0L) {
            bytes.add(((rest and 0x7F) or 0x80).toByte())
            rest = rest ushr 7
        }
        bytes.add(rest.toByte())
    }

    fun key(field: Int, wireType: Int) = rawVarint((field.toLong() shl 3) or wireType.toLong())

    fun varint(field: Int, value: Long) {
        key(field, 0)
        rawVarint(value)
    }

    fun bytes(field: Int, value: ByteArray) {
        key(field, 2)
        rawVarint(value.size.toLong())
        raw(value)
    }

    fun text(field: Int, value: String) = bytes(field, value.encodeToByteArray())

    fun message(field: Int, body: ProtoWriter.() -> Unit) = bytes(field, proto(body))

    fun toByteArray(): ByteArray = bytes.toByteArray()
}

fun proto(body: ProtoWriter.() -> Unit): ByteArray = ProtoWriter().apply(body).toByteArray()

/** Field numbers to leave out of a record, and fields to append after the usual ones. */
class Tweak(val omit: Set<Int> = emptySet(), val extra: ProtoWriter.() -> Unit = {})

/**
 * Builds index records in field order. Every scalar is written, even at its default, unless [Tweak.omit]
 * leaves it out the way a proto3 encoder does.
 */
object CatalogFixtures {

    fun source(
        id: Long,
        name: String = "Source $id",
        language: String = "en",
        homeUrl: String = "https://example.org/$id",
        mirrors: List<String> = emptyList(),
        message: String? = null,
        tweak: Tweak = Tweak(),
    ): ProtoWriter.() -> Unit = {
        if (1 !in tweak.omit) varint(1, id)
        if (2 !in tweak.omit) text(2, name)
        if (3 !in tweak.omit) text(3, language)
        if (4 !in tweak.omit) text(4, homeUrl)
        mirrors.forEach { text(5, it) }
        message?.let { text(7, it) }
        tweak.extra(this)
    }

    fun resources(
        apkUrl: String,
        iconUrl: String,
        jarUrl: String?,
        tweak: Tweak = Tweak(),
    ): ProtoWriter.() -> Unit = {
        if (1 !in tweak.omit) text(1, apkUrl)
        if (2 !in tweak.omit) text(2, iconUrl)
        jarUrl?.let { text(501, it) }
        tweak.extra(this)
    }

    fun extension(
        packageName: String,
        sources: List<ProtoWriter.() -> Unit>,
        name: String = "Name of $packageName",
        library: String = "1.6",
        apkUrl: String = "https://example.org/$packageName.apk",
        jarUrl: String? = "https://example.org/$packageName.jar",
        versionCode: Long = 106_001,
        versionName: String = "1.6.1",
        contentWarning: Long = 1,
        resources: ProtoWriter.() -> Unit = resources(apkUrl, "https://example.org/$packageName.png", jarUrl),
        tweak: Tweak = Tweak(),
    ): ProtoWriter.() -> Unit = {
        if (1 !in tweak.omit) text(1, name)
        if (2 !in tweak.omit) text(2, packageName)
        if (3 !in tweak.omit) message(3, resources)
        if (4 !in tweak.omit) text(4, library)
        if (5 !in tweak.omit) varint(5, versionCode)
        if (6 !in tweak.omit) text(6, versionName)
        if (7 !in tweak.omit) varint(7, contentWarning)
        sources.forEach { message(8, it) }
        tweak.extra(this)
    }

    fun contact(website: String = "https://example.org", discord: String? = "https://chat.example.org", tweak: Tweak = Tweak()): ProtoWriter.() -> Unit = {
        if (1 !in tweak.omit) text(1, website)
        discord?.let { text(2, it) }
        tweak.extra(this)
    }

    fun store(
        extensions: List<ProtoWriter.() -> Unit>?,
        separateListUrl: String? = null,
        contact: ProtoWriter.() -> Unit = contact(),
        listExtra: ProtoWriter.() -> Unit = {},
        name: String = "Example",
        badgeLabel: String = "EX",
        signingKey: String = "ab".repeat(32),
        tweak: Tweak = Tweak(),
    ): ByteArray = proto {
        if (1 !in tweak.omit) text(1, name)
        if (2 !in tweak.omit) text(2, badgeLabel)
        if (3 !in tweak.omit) text(3, signingKey)
        if (4 !in tweak.omit) message(4, contact)
        extensions?.let { list ->
            message(101) {
                list.forEach { message(1, it) }
                listExtra(this)
            }
        }
        separateListUrl?.let { text(102, it) }
        tweak.extra(this)
    }

    /** Two packages, one with two sources, one mirror and a notice. */
    val sample: ByteArray = store(
        listOf(
            extension("app.example.one", listOf(source(11, mirrors = listOf("https://mirror.example.org")), source(12, message = "Moved"))),
            extension("app.example.two", listOf(source(-21, language = "ja"))),
        ),
    )
}

/** Reads lowercase hexadecimal, two digits per byte. */
fun hex(text: String): ByteArray = ByteArray(text.length / 2) { text.substring(2 * it, 2 * it + 2).toInt(16).toByte() }
