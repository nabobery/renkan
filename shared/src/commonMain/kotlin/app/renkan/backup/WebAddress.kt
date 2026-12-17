package app.renkan.backup

import app.renkan.library.storage.SourceServer

/**
 * Whether [text] is an HTTP or HTTPS address with a valid host and port and no user information. What
 * follows them may hold text in any script and valid percent escapes, but no raw space or control
 * character. This permits no request.
 */
internal fun isWebAddress(text: String): Boolean {
    val scheme = text.indexOf("://")
    if (scheme == -1) return false
    val authorityEnd = text.indexOfAny(charArrayOf('/', '?', '#'), startIndex = scheme + 3).let { if (it == -1) text.length else it }
    if (SourceServer.parse(text.substring(0, authorityEnd)) == null) return false
    return (authorityEnd until text.length).none { index ->
        val character = text[index]
        character == ' ' || character.isISOControl() || character == '%' && !(isHexDigit(text.getOrNull(index + 1)) && isHexDigit(text.getOrNull(index + 2)))
    }
}

private fun isHexDigit(character: Char?) = character != null && (character in '0'..'9' || character in 'a'..'f' || character in 'A'..'F')
