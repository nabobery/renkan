package app.renkan.library.storage

import kotlin.jvm.JvmInline
import kotlin.uuid.Uuid

/**
 * Which account a source makes its requests as, kept with how it signs in. Signing in or setting a key gets a new one,
 * and renewing what it signed in with keeps it. 32 lowercase hexadecimal characters, or one of the words below.
 */
@JvmInline
value class AccountToken(val value: String) {
    init {
        require(isToken(value)) {
            "An account token is 32 lowercase hexadecimal characters or one of $WORDS."
        }
    }

    override fun toString() = "AccountToken($value)"

    companion object {
        private val WORDS = setOf("legacy", "unknown", "none")

        /** What a source signed in before accounts had tokens is, until it signs in again. */
        val Legacy = AccountToken("legacy")

        /** The account of pages downloaded before accounts had tokens, which no source has. */
        val Unknown = AccountToken("unknown")

        /** No account: nothing is stored to sign in with, or nothing that can be read. */
        val None = AccountToken("none")

        fun random() = AccountToken(Uuid.random().toHexString())

        /** The token [value] names, or null when it names none. */
        fun parseOrNull(value: String): AccountToken? = if (isToken(value)) AccountToken(value) else null

        private fun isToken(value: String) = value in WORDS || (value.length == 32 && value.all { it in '0'..'9' || it in 'a'..'f' })
    }
}
