package app.renkan.source

import app.renkan.library.storage.AccountToken

/**
 * A server source's [key] as it is kept, with [token], the account it signs in as. A key kept before accounts had tokens
 * is the key alone, which has no line break. [toString] tells no key.
 */
internal data class ServerKey(val key: String, val token: AccountToken) {
    fun encode(): String = "$FORMAT\n${token.value}\n$key"

    override fun toString() = "ServerKey($token)"

    companion object {
        private const val FORMAT = "renkan key 2"

        /**
         * Reads what [encode] wrote, or a key kept alone as [AccountToken.Legacy]. Returns null for any other text, and for a
         * key the person could not have entered, which is one of the characters `!` to `~`, or an account no key has.
         */
        fun decode(secret: String): ServerKey? {
            if ('\n' !in secret) return secret.takeIf(::isKey)?.let { ServerKey(it, AccountToken.Legacy) }
            val (format, token, key) = secret.split('\n', limit = 3).takeIf { it.size == 3 } ?: return null
            if (format != FORMAT || !isKey(key)) return null
            return AccountToken.parseOrNull(token)?.takeIf { it != AccountToken.Unknown && it != AccountToken.None }?.let { ServerKey(key, it) }
        }

        private fun isKey(text: String) = text.isNotEmpty() && text.all { it in '!'..'~' }
    }
}
