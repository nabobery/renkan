package app.renkan.catalog

/**
 * Bounds on what decoding one repository index may read and allocate. The defaults are well above
 * the published index the tests replay, which lists 1,732 packages and 2,849 sources.
 */
data class CatalogLimits(
    val maxCompressedBytes: Int = 4 * 1024 * 1024,
    val maxInflatedBytes: Int = 16 * 1024 * 1024,
    val maxPackages: Int = 20_000,
    /** Encoded bytes of one package, including its sources. */
    val maxPackageBytes: Int = 256 * 1024,
    val maxSourcesPerPackage: Int = 1_000,
    val maxSources: Int = 50_000,
    val maxMirrorsPerSource: Int = 64,
    /** UTF-8 bytes of one text field. */
    val maxTextBytes: Int = 4 * 1024,
) {
    init {
        require(maxCompressedBytes > 0 && maxInflatedBytes > 0 && maxPackageBytes > 0 && maxTextBytes > 0)
        require(maxPackages >= 0 && maxSourcesPerPackage >= 0 && maxSources >= 0 && maxMirrorsPerSource >= 0)
    }
}

sealed interface CatalogDecoding {
    data class Decoded(val catalog: SourceCatalog) : CatalogDecoding

    /** Nothing from a rejected index is usable. */
    data class Rejected(val problem: CatalogProblem) : CatalogDecoding
}

/**
 * Why an index was rejected. [Record] problems name the record as `store`, `contact`, `list`,
 * `package`, `resources` or `source`, and the Protobuf field number where one applies.
 */
sealed interface CatalogProblem {
    data class CompressedTooLarge(val limit: Int) : CatalogProblem
    data object NotGzip : CatalogProblem

    /** A compression method other than deflate, or reserved or malformed header fields. */
    data object UnsupportedGzip : CatalogProblem

    /** The compressed stream ends before its data or trailer does. */
    data object CompressedTruncated : CatalogProblem
    data object CorruptCompressedData : CatalogProblem
    data object ChecksumMismatch : CatalogProblem
    data object SizeMismatch : CatalogProblem

    /** Bytes, including a further gzip member, follow the first member's trailer. */
    data object TrailingData : CatalogProblem
    data class InflatedTooLarge(val limit: Int) : CatalogProblem

    sealed interface Record : CatalogProblem {
        val record: String
    }

    data class Truncated(override val record: String) : Record
    data class VarintTooLong(override val record: String) : Record

    /** Field number 0 or above the Protobuf maximum. */
    data class InvalidFieldNumber(override val record: String) : Record

    /** Groups and wire types 6 and 7. */
    data class UnsupportedWireType(override val record: String, val field: Int, val wireType: Int) : Record
    data class WrongWireType(override val record: String, val field: Int, val wireType: Int) : Record

    /** A field that holds one value appears more than once. */
    data class RepeatedField(override val record: String, val field: Int) : Record
    data class MissingField(override val record: String, val field: Int) : Record
    data class InvalidText(override val record: String, val field: Int) : Record
    data class TextTooLong(override val record: String, val field: Int, val limit: Int) : Record
    data class RecordTooLarge(override val record: String, val limit: Int) : Record

    /** A package name that is empty or only whitespace, whether written or omitted. */
    data object BlankPackageName : CatalogProblem

    /** A signing key statement that is empty or only whitespace, whether written or omitted. */
    data object BlankSigningKey : CatalogProblem

    /** The index holds both an embedded package list (field 101) and a separate list address (field 102). */
    data object ConflictingPackageLists : CatalogProblem

    /** The index holds neither an embedded package list nor a separate list address. */
    data object NoPackageList : CatalogProblem

    /** The separate list address is present but empty or only whitespace. */
    data object BlankPackageListUrl : CatalogProblem

    /** More records of one kind than the limits allow. */
    data class TooMany(val counted: Counted, val limit: Int) : CatalogProblem

    enum class Counted { Packages, SourcesInPackage, Sources, MirrorsInSource }

    /** Two packages share a name, whether or not they agree otherwise. */
    data class DuplicatePackage(val packageName: String) : CatalogProblem

    /** Two sources share an ID, in one package or in two, whether or not they agree otherwise. */
    data class DuplicateSourceId(val id: SourceId) : CatalogProblem
}

/**
 * Decodes an inflated repository index: the `Index` message of the publisher's proto3 definition,
 * including the desktop JAR address in resource field 501.
 *
 * A proto3 encoder leaves out a scalar field that holds its default, so an omitted string reads as
 * empty, an omitted number as 0 and an omitted content warning as unspecified, exactly as if the
 * default were written. Fields the definition marks `optional` stay null when omitted. The contact
 * and resources records must be present, and the index must hold exactly one of an embedded package
 * list and a separate list address. Package names and the signing key statement must not be blank.
 *
 * Fields the definition does not declare are skipped after their bounds are checked, without decoding
 * their contents. A field that holds one value must appear at most once. Any structural problem
 * rejects the whole index.
 */
internal object CatalogDecoder {
    fun decode(index: ByteArray, limits: CatalogLimits = CatalogLimits()): CatalogDecoding =
        decoding(index, limits) { it.catalog() }

    /**
     * Decodes [list], the `ExtensionList` message published at [index]'s separate list address, under
     * the same rules as an embedded list, and returns [index] with its packages.
     */
    fun decodeSeparateList(list: ByteArray, index: SourceCatalog, limits: CatalogLimits = CatalogLimits()): CatalogDecoding {
        require(index.separateListUrl != null && index.packages.isEmpty())
        return decoding(list, limits) { index.copy(packages = it.separateList()) }
    }

    private fun decoding(bytes: ByteArray, limits: CatalogLimits, decode: (IndexDecoding) -> SourceCatalog): CatalogDecoding {
        if (bytes.size > limits.maxInflatedBytes) return CatalogDecoding.Rejected(CatalogProblem.InflatedTooLarge(limits.maxInflatedBytes))
        return try {
            CatalogDecoding.Decoded(decode(IndexDecoding(bytes, limits)))
        } catch (rejection: CatalogRejection) {
            CatalogDecoding.Rejected(rejection.problem)
        }
    }
}

internal class CatalogRejection(val problem: CatalogProblem) : Exception(problem.toString())

internal fun reject(problem: CatalogProblem): Nothing = throw CatalogRejection(problem)

private class IndexDecoding(private val index: ByteArray, private val limits: CatalogLimits) {

    private val packageNames = HashSet<String>()
    private val sourceIds = HashSet<Long>()
    private var sourceCount = 0

    fun catalog(): SourceCatalog {
        val reader = WireReader(index, 0, index.size, "store", limits)
        val seen = HashSet<Int>()
        var name = ""
        var badgeLabel = ""
        var signingKey = ""
        var contact = Contact("", null)
        var packages = emptyList<CatalogPackage>()
        var separateListUrl: String? = null
        var iconUrl: String? = null
        while (reader.next()) {
            when (reader.field) {
                1 -> name = reader.text(seen)
                2 -> badgeLabel = reader.text(seen)
                3 -> signingKey = reader.text(seen)
                4 -> contact = contact(reader.message(seen, "contact"))
                5 -> iconUrl = reader.text(seen)
                EMBEDDED_LIST -> {
                    if (SEPARATE_LIST in seen) reject(CatalogProblem.ConflictingPackageLists)
                    packages = packages(reader.message(seen, "list"))
                }
                SEPARATE_LIST -> {
                    if (EMBEDDED_LIST in seen) reject(CatalogProblem.ConflictingPackageLists)
                    separateListUrl = reader.text(seen)
                }
                else -> reader.skip()
            }
        }
        reader.require(seen, 4)
        if (EMBEDDED_LIST !in seen && SEPARATE_LIST !in seen) reject(CatalogProblem.NoPackageList)
        if (separateListUrl?.isBlank() == true) reject(CatalogProblem.BlankPackageListUrl)
        if (signingKey.isBlank()) reject(CatalogProblem.BlankSigningKey)
        return SourceCatalog(CatalogRepository(name, badgeLabel, signingKey, contact.website, contact.discord, iconUrl), packages, separateListUrl)
    }

    /** The whole message as a package list of its own. */
    fun separateList(): List<CatalogPackage> = packages(WireReader(index, 0, index.size, "list", limits))

    private companion object {
        const val EMBEDDED_LIST = 101
        const val SEPARATE_LIST = 102
    }

    private class Contact(val website: String, val discord: String?)

    private fun contact(reader: WireReader): Contact {
        val seen = HashSet<Int>()
        var website = ""
        var discord: String? = null
        while (reader.next()) {
            when (reader.field) {
                1 -> website = reader.text(seen)
                2 -> discord = reader.text(seen)
                else -> reader.skip()
            }
        }
        return Contact(website, discord)
    }

    private fun packages(reader: WireReader): List<CatalogPackage> {
        val packages = ArrayList<CatalogPackage>()
        while (reader.next()) {
            when (reader.field) {
                1 -> {
                    if (packages.size == limits.maxPackages) reject(CatalogProblem.TooMany(CatalogProblem.Counted.Packages, limits.maxPackages))
                    val extension = extension(reader.message(null, "package", limits.maxPackageBytes))
                    if (!packageNames.add(extension.packageName)) reject(CatalogProblem.DuplicatePackage(extension.packageName))
                    extension.sources.forEach { source -> if (!sourceIds.add(source.id.value)) reject(CatalogProblem.DuplicateSourceId(source.id)) }
                    packages.add(extension)
                }
                else -> reader.skip()
            }
        }
        return packages
    }

    private fun extension(reader: WireReader): CatalogPackage {
        val seen = HashSet<Int>()
        var name = ""
        var packageName = ""
        var resources = Resources("", "", "")
        var library = ""
        var versionCode = 0L
        var versionName = ""
        var contentWarning = 0L
        val sources = ArrayList<CatalogSource>()
        while (reader.next()) {
            when (reader.field) {
                1 -> name = reader.text(seen)
                2 -> packageName = reader.text(seen)
                3 -> resources = resources(reader.message(seen, "resources"))
                4 -> library = reader.text(seen)
                5 -> versionCode = reader.int64(seen)
                6 -> versionName = reader.text(seen)
                7 -> contentWarning = reader.int64(seen)
                8 -> {
                    val source = reader.message(null, "source")
                    if (sources.size == limits.maxSourcesPerPackage) reject(CatalogProblem.TooMany(CatalogProblem.Counted.SourcesInPackage, limits.maxSourcesPerPackage))
                    if (sourceCount == limits.maxSources) reject(CatalogProblem.TooMany(CatalogProblem.Counted.Sources, limits.maxSources))
                    sourceCount++
                    sources.add(source(source))
                }
                else -> reader.skip()
            }
        }
        reader.require(seen, 3)
        if (packageName.isBlank()) reject(CatalogProblem.BlankPackageName)
        return CatalogPackage(
            name, packageName, resources.apkUrl, resources.iconUrl, resources.jarUrl, library, versionCode, versionName,
            ContentWarning.of(contentWarning), sources,
        )
    }

    private class Resources(val apkUrl: String, val iconUrl: String, val jarUrl: String)

    private fun resources(reader: WireReader): Resources {
        val seen = HashSet<Int>()
        var apkUrl = ""
        var iconUrl = ""
        var jarUrl = ""
        while (reader.next()) {
            when (reader.field) {
                1 -> apkUrl = reader.text(seen)
                2 -> iconUrl = reader.text(seen)
                501 -> jarUrl = reader.text(seen)
                else -> reader.skip()
            }
        }
        return Resources(apkUrl, iconUrl, jarUrl)
    }

    private fun source(reader: WireReader): CatalogSource {
        val seen = HashSet<Int>()
        var id = 0L
        var name = ""
        var language = ""
        var homeUrl = ""
        val mirrors = ArrayList<String>()
        var message: String? = null
        while (reader.next()) {
            when (reader.field) {
                1 -> id = reader.int64(seen)
                2 -> name = reader.text(seen)
                3 -> language = reader.text(seen)
                4 -> homeUrl = reader.text(seen)
                5 -> {
                    if (mirrors.size == limits.maxMirrorsPerSource) reject(CatalogProblem.TooMany(CatalogProblem.Counted.MirrorsInSource, limits.maxMirrorsPerSource))
                    mirrors.add(reader.text(null))
                }
                7 -> message = reader.text(seen)
                else -> reader.skip()
            }
        }
        return CatalogSource(SourceId(id), name, language, homeUrl, mirrors, message)
    }
}

/**
 * Reads the fields of one record between [start] and [end] of [bytes]. Nested records are read in
 * place, so no length read from the input sizes an allocation except a text field's, which
 * [CatalogLimits.maxTextBytes] bounds first.
 */
private class WireReader(
    private val bytes: ByteArray,
    start: Int,
    private val end: Int,
    private val record: String,
    private val limits: CatalogLimits,
) {
    private var position = start

    var field = 0
        private set
    private var wireType = 0

    /** Reads the next field's key. False at the end of the record. */
    fun next(): Boolean {
        if (position == end) return false
        val key = varint()
        val number = key ushr 3
        if (number == 0L || number > MAX_FIELD_NUMBER) reject(CatalogProblem.InvalidFieldNumber(record))
        field = number.toInt()
        wireType = (key and 7).toInt()
        if (wireType !in SUPPORTED_WIRE_TYPES) reject(CatalogProblem.UnsupportedWireType(record, field, wireType))
        return true
    }

    fun skip() {
        when (wireType) {
            VARINT -> varint()
            FIXED64 -> advance(8)
            LENGTH_DELIMITED -> advance(length())
            FIXED32 -> advance(4)
        }
    }

    fun int64(seen: MutableSet<Int>): Long {
        claim(VARINT, seen)
        return varint()
    }

    /** A UTF-8 text field. [seen] is null for a repeated field. */
    fun text(seen: MutableSet<Int>?): String {
        claim(LENGTH_DELIMITED, seen)
        val length = length()
        if (length > limits.maxTextBytes) reject(CatalogProblem.TextTooLong(record, field, limits.maxTextBytes))
        val text = try {
            bytes.decodeToString(position, position + length, throwOnInvalidSequence = true)
        } catch (_: CharacterCodingException) {
            reject(CatalogProblem.InvalidText(record, field))
        }
        position += length
        return text
    }

    /** A nested record named [name]. [seen] is null for a repeated field. */
    fun message(seen: MutableSet<Int>?, name: String, maxBytes: Int = Int.MAX_VALUE): WireReader {
        claim(LENGTH_DELIMITED, seen)
        val length = length()
        if (length > maxBytes) reject(CatalogProblem.RecordTooLarge(name, maxBytes))
        val nested = WireReader(bytes, position, position + length, name, limits)
        position += length
        return nested
    }

    fun require(seen: Set<Int>, vararg fields: Int) {
        fields.firstOrNull { it !in seen }?.let { reject(CatalogProblem.MissingField(record, it)) }
    }

    private fun claim(expected: Int, seen: MutableSet<Int>?) {
        if (wireType != expected) reject(CatalogProblem.WrongWireType(record, field, wireType))
        if (seen != null && !seen.add(field)) reject(CatalogProblem.RepeatedField(record, field))
    }

    /** A length that fits within the rest of this record. */
    private fun length(): Int {
        val length = varint()
        if (length < 0 || length > end - position) reject(CatalogProblem.Truncated(record))
        return length.toInt()
    }

    private fun advance(count: Int) {
        if (count > end - position) reject(CatalogProblem.Truncated(record))
        position += count
    }

    private fun varint(): Long {
        var value = 0L
        for (index in 0 until MAX_VARINT_BYTES) {
            if (position == end) reject(CatalogProblem.Truncated(record))
            val byte = bytes[position++].toInt() and 0xFF
            if (index == MAX_VARINT_BYTES - 1 && byte > 1) reject(CatalogProblem.VarintTooLong(record))
            value = value or ((byte and 0x7F).toLong() shl (7 * index))
            if (byte and 0x80 == 0) return value
        }
        reject(CatalogProblem.VarintTooLong(record))
    }

    private companion object {
        const val VARINT = 0
        const val FIXED64 = 1
        const val LENGTH_DELIMITED = 2
        const val FIXED32 = 5
        val SUPPORTED_WIRE_TYPES = setOf(VARINT, FIXED64, LENGTH_DELIMITED, FIXED32)
        const val MAX_VARINT_BYTES = 10
        const val MAX_FIELD_NUMBER = (1L shl 29) - 1
    }
}
