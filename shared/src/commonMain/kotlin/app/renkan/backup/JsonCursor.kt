package app.renkan.backup

/**
 * Reads strict JSON as a stream. Every rule also applies inside values that are skipped: grammar, text
 * encoding, repeated keys, depth and text limits.
 */
internal class JsonCursor(private val input: DocumentInput, private val budget: RecordBudget, private val maxDepth: Int, private val maxTextBytes: Int) : DocumentCursor {

    override val container get() = AidokuContainer.Json

    private class Frame(val keys: ArrayList<String>?) {
        var isEmpty = true
    }

    private val frames = ArrayList<Frame>()
    private var scratch = ByteArray(256)
    private var scratchSize = 0

    override fun type(): ValueType = when (val byte = peek()) {
        '{'.code -> ValueType.Object
        '['.code -> ValueType.Array
        '"'.code -> ValueType.Text
        't'.code, 'f'.code -> ValueType.Boolean
        'n'.code -> ValueType.Null
        else -> if (byte == '-'.code || isDigit(byte)) numberType() else malformed(DocumentFault.Syntax)
    }

    override fun beginObject() = begin('{', ArrayList())

    override fun beginArray() = begin('[', null)

    private fun begin(bracket: Char, keys: ArrayList<String>?) {
        expect(bracket)
        if (frames.size == maxDepth) malformed(DocumentFault.TooDeep)
        frames.add(Frame(keys))
    }

    override fun nextKey(): String? {
        val frame = frames.last()
        val keys = checkNotNull(frame.keys)
        if (!hasAnother(frame, '}')) {
            if (hasRepeated(keys)) malformed(DocumentFault.RepeatedKey)
            return null
        }
        if (peek() != '"'.code) malformed(DocumentFault.Syntax)
        val key = text(minOf(maxTextBytes, MAX_KEY_BYTES), isKey = true)
        expect(':')
        keys.add(key)
        if (keys.size > RecordBudget.FREE_KEYS) budget.add()
        return key
    }

    override fun hasNext(): Boolean = hasAnother(frames.last(), ']')

    /** Takes the comma before another element, or the closing [bracket]. */
    private fun hasAnother(frame: Frame, bracket: Char): Boolean {
        val byte = peek()
        if (byte == bracket.code) {
            input.position++
            frames.removeAt(frames.lastIndex)
            return false
        }
        if (!frame.isEmpty) {
            expect(',')
            if (peek() == bracket.code) malformed(DocumentFault.Syntax)
        }
        frame.isEmpty = false
        return true
    }

    override fun text(): String = text(maxTextBytes, isKey = false)

    private fun text(maxBytes: Int, isKey: Boolean): String {
        expect('"')
        scratchSize = 0
        while (true) {
            if (!input.hasByte()) malformed(DocumentFault.Truncated)
            val start = input.position
            var index = start
            while (index < input.end && isPlain(input.buffer[index])) index++
            append(input.buffer, start, index, maxBytes, isKey)
            input.position = index
            if (index == input.end) continue
            when (byte()) {
                '"'.code -> break
                '\\'.code -> escape(maxBytes, isKey)
                else -> malformed(DocumentFault.BadText)
            }
        }
        return try {
            scratch.decodeToString(0, scratchSize, throwOnInvalidSequence = true)
        } catch (_: CharacterCodingException) {
            malformed(DocumentFault.BadText)
        }
    }

    private fun isPlain(byte: Byte) = byte != '"'.code.toByte() && byte != '\\'.code.toByte() && (byte >= 0x20 || byte < 0)

    private fun escape(maxBytes: Int, isKey: Boolean) {
        val character = when (byte()) {
            '"'.code -> '"'
            '\\'.code -> '\\'
            '/'.code -> '/'
            'b'.code -> '\b'
            'f'.code -> '\u000C'
            'n'.code -> '\n'
            'r'.code -> '\r'
            't'.code -> '\t'
            'u'.code -> unicode()
            else -> malformed(DocumentFault.BadText)
        }
        val text = when {
            character.isLowSurrogate() -> malformed(DocumentFault.BadText)
            character.isHighSurrogate() -> {
                if (byte() != '\\'.code || byte() != 'u'.code) malformed(DocumentFault.BadText)
                val low = unicode()
                if (!low.isLowSurrogate()) malformed(DocumentFault.BadText)
                charArrayOf(character, low).concatToString()
            }
            else -> character.toString()
        }
        val bytes = text.encodeToByteArray()
        append(bytes, 0, bytes.size, maxBytes, isKey)
    }

    private fun unicode(): Char {
        var value = 0
        repeat(4) {
            val digit = when (val byte = byte()) {
                in '0'.code..'9'.code -> byte - '0'.code
                in 'a'.code..'f'.code -> byte - 'a'.code + 10
                in 'A'.code..'F'.code -> byte - 'A'.code + 10
                else -> malformed(DocumentFault.BadText)
            }
            value = value shl 4 or digit
        }
        return value.toChar()
    }

    private fun append(bytes: ByteArray, start: Int, end: Int, maxBytes: Int, isKey: Boolean) {
        val size = scratchSize + (end - start)
        if (size > maxBytes) throw TextLimitExceeded(isKey)
        if (size > scratch.size) scratch = scratch.copyOf(maxOf(size, minOf(scratch.size.toLong() * 2, maxBytes.toLong()).toInt()))
        bytes.copyInto(scratch, scratchSize, start, end)
        scratchSize = size
    }

    /** The number [numberType] looked at and no one took yet. */
    private var number: String? = null
    private var isReal = false

    private fun numberType(): ValueType {
        readNumber()
        return if (isReal) ValueType.Real else ValueType.Integer
    }

    private fun readNumber() {
        if (number != null) return
        val text = StringBuilder()
        fun digits() {
            var count = 0
            while (input.hasByte() && isDigit(input.buffer[input.position].toInt())) {
                take(text)
                count++
            }
            if (count == 0) malformed(if (input.hasByte()) DocumentFault.Syntax else DocumentFault.Truncated)
        }
        isReal = false
        if (at('-')) take(text)
        if (at('0')) take(text) else digits()
        if (at('.')) {
            isReal = true
            take(text)
            digits()
        }
        if (at('e') || at('E')) {
            isReal = true
            take(text)
            if (at('+') || at('-')) take(text)
            digits()
        }
        number = text.toString()
    }

    private fun at(character: Char) = input.hasByte() && input.buffer[input.position].toInt() == character.code

    private fun take(text: StringBuilder) {
        if (text.length == MAX_NUMBER_CHARACTERS) malformed(DocumentFault.BadNumber)
        text.append(byte().toChar())
    }

    private fun takeNumber(): String {
        peek()
        readNumber()
        return checkNotNull(number).also { number = null }
    }

    override fun integerOrNull(): Long? = takeNumber().toLongOrNull()

    override fun float(): Float = takeNumber().toFloat().also { if (!it.isFinite()) malformed(DocumentFault.BadNumber) }

    override fun double(): Double = takeNumber().toDouble().also { if (!it.isFinite()) malformed(DocumentFault.BadNumber) }

    override fun boolean(): Boolean {
        val value = peek() == 't'.code
        literal(if (value) "true" else "false")
        return value
    }

    private fun literal(text: String) {
        text.forEach { if (byte() != it.code) malformed(DocumentFault.Syntax) }
    }

    override fun skip() {
        when (type()) {
            ValueType.Object -> {
                beginObject()
                while (nextKey() != null) skip()
            }
            ValueType.Array -> skipCounting()
            ValueType.Text -> text()
            ValueType.Boolean -> boolean()
            ValueType.Null -> literal("null")
            else -> double()
        }
    }

    override fun skipCounting(): Int {
        if (type() != ValueType.Array) {
            skip()
            return 1
        }
        var count = 0
        beginArray()
        while (hasNext()) {
            skip()
            count++
        }
        return count
    }

    override fun finish() {
        skipSpace()
        if (input.hasByte()) malformed(DocumentFault.TrailingData)
    }

    private fun skipSpace() {
        while (input.hasByte()) {
            when (input.buffer[input.position].toInt()) {
                ' '.code, '\n'.code, '\r'.code, '\t'.code -> input.position++
                else -> return
            }
        }
    }

    /** The next byte that is no space, without taking it. */
    private fun peek(): Int {
        if (number == null) skipSpace()
        if (number != null) return '0'.code
        if (!input.hasByte()) malformed(DocumentFault.Truncated)
        return input.buffer[input.position].toInt()
    }

    private fun expect(character: Char) {
        if (peek() != character.code) malformed(DocumentFault.Syntax)
        input.position++
    }

    private fun byte(): Int {
        if (!input.hasByte()) malformed(DocumentFault.Truncated)
        return input.buffer[input.position++].toInt() and 0xFF
    }

    private fun isDigit(byte: Int) = byte in '0'.code..'9'.code

    private companion object {
        const val MAX_NUMBER_CHARACTERS = 512
    }
}
