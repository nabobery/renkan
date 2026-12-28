package app.renkan.catalog

import java.io.File
import java.security.MessageDigest
import kotlin.test.fail

internal enum class CatalogPin(
    val sha256: String,
    val packages: Int,
    val multiSourcePackages: Int,
    val sources: Int,
    val aboveSafeInteger: Int,
    val changedByDouble: Int,
) {
    December13(
        "3bdc03ab1ae9fa7129d060285ed2db328bb9efdb26c82843c404e8e778e0a64e",
        packages = 1_732, multiSourcePackages = 125, sources = 2_849, aboveSafeInteger = 2_842, changedByDouble = 2_827,
    ),
    December27(
        "12695056819376c8cf0530dc17171c0967ae5d3e01485f721a52ce5b1451a102",
        packages = 1_834, multiSourcePackages = 131, sources = 2_949, aboveSafeInteger = 2_941, changedByDouble = 2_925,
    ),
}

/** The published index [PinnedCatalogTest] describes, and its source IDs as decimal text in index order. */
internal data class PinnedCatalog(val compressed: ByteArray, val sourceIds: List<String>, val pin: CatalogPin) {
    companion object {
        /** The inputs the build was given, checked, or null when it was given none. */
        fun supplied(): PinnedCatalog? {
            val indexPath = System.getProperty("renkan.catalogIndex")
            val idsPath = System.getProperty("renkan.catalogSourceIds")
            if (indexPath == null && idsPath == null) {
                println("Pinned catalog replay skipped: no index supplied")
                return null
            }
            if (indexPath == null || idsPath == null) fail("Supply both renkan.catalogIndex and renkan.catalogSourceIds")
            val index = File(indexPath)
            val ids = File(idsPath)
            if (!index.isFile) fail("renkan.catalogIndex points to a missing file")
            if (!ids.isFile) fail("renkan.catalogSourceIds points to a missing file")
            val compressed = index.readBytes()
            val digest = MessageDigest.getInstance("SHA-256").digest(compressed).toHexString()
            val pin = CatalogPin.entries.singleOrNull { it.sha256 == digest } ?: fail("Unknown catalog SHA-256: $digest")
            return PinnedCatalog(compressed, decimalStrings(ids.readText()), pin)
        }

        /** Reads a JSON array of strings holding only `-` and digits, as the extraction writes it. */
        private fun decimalStrings(json: String): List<String> {
            val text = json.trim()
            if (!text.startsWith("[") || !text.endsWith("]")) fail("Expected a JSON array")
            val body = text.substring(1, text.length - 1).trim()
            if (body.isEmpty()) return emptyList()
            return body.split(',').map { item ->
                val quoted = item.trim()
                if (quoted.length < 3 || !quoted.startsWith('"') || !quoted.endsWith('"')) fail("Expected a string: $quoted")
                quoted.substring(1, quoted.length - 1).also { value -> if (!value.all { it == '-' || it in '0'..'9' }) fail("Unexpected ID text: $value") }
            }
        }
    }
}
