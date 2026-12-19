package app.renkan.backup

/** Checks the decoded segments for unsafe characters, but the encoder always uses the original bytes. */
internal fun exportPath(key: String, agreed: Boolean): Boolean {
    if (!agreed || key.length !in 2..2048 || key.first() != '/' || "//" in key) return false
    val decoded = ByteArray(key.length)
    var size = 0
    var index = 0
    while (index < key.length) {
        val c = key[index++]
        if (c == '%') {
            if (index + 2 > key.length) return false
            val high = key[index++].hexDigit() ?: return false
            val low = key[index++].hexDigit() ?: return false
            val byte = high * 16 + low
            if (byte.toChar() in "/\\%?#") return false
            decoded[size++] = byte.toByte()
        } else {
            if (c !in 'A'..'Z' && c !in 'a'..'z' && c !in '0'..'9' && c !in "/-._~!$&'()*+,;=:@") return false
            decoded[size++] = c.code.toByte()
        }
    }
    val path = decoded.decodeToString(endIndex = size)
    if (path.any { it == '\uFFFD' || it.isISOControl() || it.category == CharCategory.FORMAT || it.isSurrogate() }) return false
    return path.split('/').none { it == "." || it == ".." }
}

private fun Char.hexDigit(): Int? = if (code < 128) digitToIntOrNull(16) else null
