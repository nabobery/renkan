package app.renkan.library.index

import app.renkan.library.storage.PublicationDate

/**
 * Reads the publication date from a `ComicInfo.xml` document.
 *
 * Only UTF-8 documents without a document type declaration are read, so no entity or external
 * reference is ever resolved. Character references and the five predefined entities are decoded.
 * The date is the `Year`, `Month` and `Day` children of the `ComicInfo` root, each given once as
 * ASCII digits, forming a calendar date. Anything else yields no date.
 */
internal object ComicInfoXml {

    private const val MAX_DEPTH = 64
    private val dateFields = setOf("Year", "Month", "Day")

    fun publicationDate(document: ByteArray): PublicationDate? {
        val text = try {
            document.decodeToString(throwOnInvalidSequence = true).removePrefix("\uFEFF")
        } catch (_: CharacterCodingException) {
            return null
        }
        val fields = try {
            Parser(text).dateFields()
        } catch (_: MalformedDocument) {
            return null
        }
        val year = fields.number("Year", maxDigits = 4) ?: return null
        val month = fields.number("Month", maxDigits = 2) ?: return null
        val day = fields.number("Day", maxDigits = 2) ?: return null
        return PublicationDate.ofOrNull(year, month, day)
    }

    private fun Map<String, String?>.number(name: String, maxDigits: Int): Int? {
        val digits = this[name]?.trim { it.isXmlSpace() } ?: return null
        if (digits.length !in 1..maxDigits || !digits.all { it in '0'..'9' }) return null
        return digits.toInt()
    }

    private fun Char.isXmlSpace() = this == ' ' || this == '\t' || this == '\n' || this == '\r'

    private class MalformedDocument : Exception()

    /** A strict reader for the small subset of XML that `ComicInfo.xml` documents use. */
    private class Parser(private val text: String) {

        private var position = 0
        private val open = ArrayList<String>()
        private var sawRoot = false

        /** Text of each date field directly under the root. Null marks a repeated or mixed field. */
        private val fields = HashMap<String, String?>()
        private var field: StringBuilder? = null

        fun dateFields(): Map<String, String?> {
            while (position < text.length) {
                if (text[position] == '<') markup() else characters()
            }
            if (!sawRoot || open.isNotEmpty()) malformed()
            return fields
        }

        private fun markup() {
            when {
                text.startsWith("<!--", position) -> position = end("-->", position + 4)
                text.startsWith("<![CDATA[", position) -> {
                    val close = indexOf("]]>", position + 9)
                    content(text.substring(position + 9, close))
                    position = close + 3
                }
                text.startsWith("<?", position) -> position = end("?>", position + 2)
                text.startsWith("<!", position) -> malformed()
                text.startsWith("</", position) -> endTag()
                else -> startTag()
            }
        }

        private fun startTag() {
            val close = tagEnd(position + 1)
            val body = text.substring(position + 1, close)
            val selfClosing = body.endsWith('/')
            val name = body.removeSuffix("/").takeWhile { !it.isXmlSpace() }
            if (name.isEmpty()) malformed()
            if (open.isEmpty()) {
                if (sawRoot) malformed()
                sawRoot = true
            }
            if (field != null) markFieldUnusable(open.last())
            val isDateField = open.size == 1 && open[0] == "ComicInfo" && name in dateFields
            if (selfClosing) {
                if (isDateField) record(name, "")
            } else {
                open += name
                if (open.size > MAX_DEPTH) malformed()
                if (isDateField) field = StringBuilder()
            }
            position = close + 1
        }

        private fun endTag() {
            val close = indexOf(">", position + 2)
            val name = text.substring(position + 2, close).trimEnd { it.isXmlSpace() }
            if (open.isEmpty() || open.last() != name) malformed()
            field?.let { record(name, it.toString()) }
            field = null
            open.removeAt(open.lastIndex)
            position = close + 1
        }

        private fun characters() {
            val next = text.indexOf('<', position).let { if (it < 0) text.length else it }
            content(decode(text.substring(position, next)))
            position = next
        }

        private fun content(value: String) {
            if (open.isEmpty()) {
                if (!value.all { it.isXmlSpace() }) malformed()
            } else {
                field?.append(value)
            }
        }

        private fun record(name: String, value: String) {
            if (name in fields) markFieldUnusable(name) else fields[name] = value
        }

        private fun markFieldUnusable(name: String) {
            fields[name] = null
            field = null
        }

        private fun decode(raw: String): String {
            if ('&' !in raw) return raw
            return buildString {
                var index = 0
                while (index < raw.length) {
                    val ampersand = raw.indexOf('&', index)
                    if (ampersand < 0) {
                        append(raw, index, raw.length)
                        break
                    }
                    append(raw, index, ampersand)
                    val semicolon = raw.indexOf(';', ampersand)
                    if (semicolon < 0 || semicolon - ampersand > 10) malformed()
                    appendReference(raw.substring(ampersand + 1, semicolon))
                    index = semicolon + 1
                }
            }
        }

        private fun StringBuilder.appendReference(reference: String) {
            when (reference) {
                "lt" -> append('<')
                "gt" -> append('>')
                "amp" -> append('&')
                "quot" -> append('"')
                "apos" -> append('\'')
                else -> {
                    val codePoint = when {
                        reference.startsWith("#x") -> reference.drop(2).takeIf { it.isNotEmpty() && it.all { c -> c.isHexDigit() } }?.toInt(16)
                        reference.startsWith("#") -> reference.drop(1).takeIf { it.isNotEmpty() && it.all { c -> c in '0'..'9' } }?.toInt()
                        else -> null
                    } ?: malformed()
                    if (codePoint == 0 || codePoint in 0xD800..0xDFFF || codePoint > 0x10FFFF) malformed()
                    if (codePoint < 0x10000) {
                        append(codePoint.toChar())
                    } else {
                        val offset = codePoint - 0x10000
                        append((0xD800 + (offset shr 10)).toChar())
                        append((0xDC00 + (offset and 0x3FF)).toChar())
                    }
                }
            }
        }

        /** The index of the `>` that closes a start tag, skipping quoted attribute values. */
        private fun tagEnd(from: Int): Int {
            var quote: Char? = null
            for (index in from until text.length) {
                val char = text[index]
                when {
                    quote != null -> if (char == quote) quote = null
                    char == '"' || char == '\'' -> quote = char
                    char == '<' -> malformed()
                    char == '>' -> return index
                }
            }
            malformed()
        }

        private fun end(terminator: String, from: Int): Int = indexOf(terminator, from) + terminator.length

        private fun indexOf(terminator: String, from: Int): Int =
            text.indexOf(terminator, from).also { if (it < 0) malformed() }

        private fun malformed(): Nothing = throw MalformedDocument()

        private fun Char.isHexDigit() = this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'
    }
}
