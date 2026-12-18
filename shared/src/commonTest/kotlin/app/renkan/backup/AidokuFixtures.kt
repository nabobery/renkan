package app.renkan.backup

import kotlin.test.fail

/** A date in seconds from 2001, as a binary property list holds it. */
data class PlistDate(val seconds: Double)

const val SECONDS_FROM_1970_TO_2001 = 978_307_200.0

private class Refs(val keys: List<Int>?, val values: List<Int>)

/** Encodes maps, lists, text, numbers, Booleans, dates and bytes as one `bplist00` document. */
fun plist(root: Any): ByteArray {
    val objects = ArrayList<Any>()
    fun add(value: Any): Int {
        val index = objects.size
        objects.add(value)
        when (value) {
            is Map<*, *> -> objects[index] = Refs(value.keys.map { add(it!!) }, value.values.map { add(it!!) })
            is PlistPairs -> objects[index] = Refs(value.pairs.map { add(it.first) }, value.pairs.map { add(it.second) })
            is List<*> -> objects[index] = Refs(null, value.map { add(it!!) })
        }
        return index
    }
    add(root)
    return plistOf(objects.map { value ->
        when (value) {
            is Refs -> container(if (value.keys == null) 0xA0 else 0xD0, value.values.size, value.keys.orEmpty() + value.values)
            else -> scalar(value)
        }
    })
}

/** A dictionary that may repeat a key or use one that is not text. */
class PlistPairs(vararg val pairs: Pair<Any, Any>)

/** Puts encoded [objects] into a document with two-byte references. The rest of the trailer can be wrong on purpose. */
fun plistOf(objects: List<ByteArray>, count: Long = objects.size.toLong(), root: Long = 0, offsetBytes: Int = 4, referenceBytes: Int = 2): ByteArray {
    var document = "bplist00".encodeToByteArray()
    val offsets = objects.map { encoded -> document.size.also { document += encoded } }
    val table = document.size
    offsets.forEach { document += bigEndian(it.toLong(), 4) }
    return document + ByteArray(6) + byteArrayOf(offsetBytes.toByte(), referenceBytes.toByte()) + bigEndian(count, 8) + bigEndian(root, 8) + bigEndian(table.toLong(), 8)
}

fun container(marker: Int, count: Int, references: List<Int>): ByteArray =
    references.fold(head(marker, count)) { encoded, reference -> encoded + bigEndian(reference.toLong(), 2) }

fun scalar(value: Any): ByteArray = when (value) {
    is Boolean -> byteArrayOf(if (value) 9 else 8)
    is Int -> byteArrayOf(0x13) + bigEndian(value.toLong(), 8)
    is Float -> byteArrayOf(0x22) + bigEndian(value.toRawBits().toLong(), 4)
    is Double -> byteArrayOf(0x23) + bigEndian(value.toRawBits(), 8)
    is PlistDate -> byteArrayOf(0x33) + bigEndian(value.seconds.toRawBits(), 8)
    is ByteArray -> head(0x40, value.size) + value
    is String ->
        if (value.all { it.code < 0x80 }) head(0x50, value.length) + value.encodeToByteArray()
        else value.fold(head(0x60, value.length)) { encoded, unit -> encoded + bigEndian(unit.code.toLong(), 2) }
    else -> fail("No encoding for ${value::class}")
}

private fun head(marker: Int, count: Int): ByteArray =
    if (count < 15) byteArrayOf((marker or count).toByte()) else byteArrayOf((marker or 15).toByte(), 0x12) + bigEndian(count.toLong(), 4)

private fun bigEndian(value: Long, bytes: Int) = ByteArray(bytes) { (value ushr (8 * (bytes - 1 - it))).toByte() }

/** The same values as Aidoku's older JSON, with dates moved to 1970. */
fun json(value: Any): String = when (value) {
    is Map<*, *> -> value.entries.joinToString(",", "{", "}") { (key, item) -> json(key!!) + ":" + json(item!!) }
    is List<*> -> value.joinToString(",", "[", "]") { json(it!!) }
    is String -> "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\u0000", "\\u0000") + "\""
    is PlistDate -> (value.seconds + SECONDS_FROM_1970_TO_2001).toString()
    else -> value.toString()
}

const val SOURCE = "fixture.a"
val someDate = PlistDate(780_000_000.125)

fun mangaRow(key: String, source: String = SOURCE, vararg more: Pair<String, Any>) =
    mapOf("id" to key, "sourceId" to source, "title" to "Title of $key", "status" to 1, "nsfw" to 0, "viewer" to 1) + more

fun libraryRow(key: String, categories: List<String>? = emptyList(), source: String = SOURCE, vararg more: Pair<String, Any>): Map<String, Any> =
    mapOf("mangaId" to key, "sourceId" to source, "lastOpened" to someDate, "lastUpdated" to someDate, "dateAdded" to someDate) +
        (if (categories == null) emptyMap() else mapOf("categories" to categories)) + more

fun chapterRow(key: String, manga: String = "book", source: String = SOURCE, vararg more: Pair<String, Any>) =
    mapOf("id" to key, "mangaId" to manga, "sourceId" to source, "lang" to "en", "sourceOrder" to 0) + more

fun historyRow(chapter: String, manga: String = "book", source: String = SOURCE, date: Double = someDate.seconds, vararg more: Pair<String, Any>) =
    mapOf("chapterId" to chapter, "mangaId" to manga, "sourceId" to source, "dateRead" to PlistDate(date), "completed" to false) + more

fun trackerRow(id: String, manga: String = "book", source: String = SOURCE) =
    mapOf("id" to id, "trackerId" to "tracker", "mangaId" to manga, "sourceId" to source)

/** A saved filter. Aidoku stores it beside the categories. */
fun filterRow(title: String) = mapOf("title" to title, "sort" to 9, "group" to true, "data" to byteArrayOf(1))

val unlocked: Map<String, Any> =
    mapOf("Library.lockLibrary" to false, "Library.lockedCategories" to emptyList<String>(), "History.lockHistoryTab" to false)

fun locks(library: Any? = false, categories: Any? = listOf("Private"), history: Any? = false): Map<String, Any> = buildMap {
    library?.let { put("Library.lockLibrary", it) }
    categories?.let { put("Library.lockedCategories", it) }
    history?.let { put("History.lockHistoryTab", it) }
}

/** A backup with nothing locked unless [settings] says otherwise. Null leaves the settings out. */
fun backup(vararg groups: Pair<String, Any>, settings: Map<String, Any>? = unlocked): Map<String, Any> =
    mapOf("date" to someDate, "version" to "0.9.1") + groups + (if (settings == null) emptyMap() else mapOf("settings" to settings))

/** The adapter the app uses on this platform, so no test can pass with a stand-in. */
expect fun platformCanonicalText(): CanonicalText

fun aidokuDecoder(limits: BackupLimits = BackupLimits()) = AidokuBackupDecoder(platformCanonicalText(), limits)

suspend fun decodeAidoku(bytes: ByteArray, limits: BackupLimits = BackupLimits(), step: Int = Int.MAX_VALUE): BackupDecoding =
    aidokuDecoder(limits).decode(ByteInput(bytes, step))

suspend fun aidoku(root: Map<String, Any>): BackupDecoding.AidokuDecoded = aidoku(plist(root))

suspend fun aidoku(bytes: ByteArray): BackupDecoding.AidokuDecoded = when (val result = decodeAidoku(bytes)) {
    is BackupDecoding.AidokuDecoded -> result
    else -> fail("Not decoded: $result")
}

suspend fun aidokuProblem(bytes: ByteArray, limits: BackupLimits = BackupLimits()): BackupProblem = when (val result = decodeAidoku(bytes, limits)) {
    is BackupDecoding.Refused -> result.problem
    else -> fail("Not refused: ${result::class}")
}

fun scoped(key: String, source: String = SOURCE) = ImportedSeriesKey(ImportedSourceKey.Scoped(source), key)

/** Why each row of [group] is withheld, in file order. An empty set is an eligible row. */
fun BackupDecoding.AidokuDecoded.excluded(group: BackupGroup): List<Set<BlockReason>> {
    val rows = when (group) {
        BackupGroup.Manga -> snapshot.manga
        BackupGroup.Library -> snapshot.library
        BackupGroup.Chapters -> snapshot.chapters
        BackupGroup.History -> snapshot.history
        BackupGroup.Trackers -> snapshot.trackers
        BackupGroup.Categories -> snapshot.categories
        else -> fail("No rows for $group")
    }
    return rows.orEmpty().indices.map { report.excluded(group, it) }
}

/** The positions of [group] that may be shown and applied. */
fun BackupDecoding.AidokuDecoded.eligible(group: BackupGroup): List<Int> = excluded(group).withIndex().filter { it.value.isEmpty() }.map { it.index }
