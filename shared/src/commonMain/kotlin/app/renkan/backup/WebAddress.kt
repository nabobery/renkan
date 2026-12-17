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
    if (SourceServer.parse(withoutPortPadding(text.substring(0, authorityEnd), hostStart = scheme + 3)) == null) return false
    return (authorityEnd until text.length).none { index ->
        val character = text[index]
        character == ' ' || character.isISOControl() || character == '%' && !(isHexDigit(text.getOrNull(index + 1)) && isHexDigit(text.getOrNull(index + 2)))
    }
}

/** Zeros before a decimal port don't change it, but [SourceServer] refuses a port of more than five digits. */
private fun withoutPortPadding(server: String, hostStart: Int): String {
    val colon = server.indexOf(':', startIndex = maxOf(hostStart, server.lastIndexOf(']')))
    val port = server.substring(colon + 1)
    if (colon == -1 || port.isEmpty() || port.any { it !in '0'..'9' }) return server
    return server.substring(0, colon + 1) + port.trimStart('0').ifEmpty { "0" }
}

private fun isHexDigit(character: Char?) = character != null && (character in '0'..'9' || character in 'a'..'f' || character in 'A'..'F')
