package app.renkan.source

import app.renkan.library.storage.AccountToken
import app.renkan.library.storage.SiteOrigin

/**
 * The cookies a person got by signing in, each for the one site it was read from. Nothing but
 * signing in adds one. [toString] tells none of them.
 */
class SiteCookies private constructor(private val bySite: Map<SiteOrigin, Map<String, String>>) {
    /** Cookies as they are kept, with [token], the account they sign in as. */
    data class Stored(val cookies: SiteCookies, val token: AccountToken)

    val isEmpty: Boolean get() = bySite.isEmpty()

    /** What to send to [site], or null for nothing. */
    fun header(site: SiteOrigin): String? = bySite[site]?.entries?.joinToString("; ") { (name, value) -> "$name=$value" }

    /** Every value, to tell whether something repeats one. */
    internal fun values(): List<String> = bySite.values.flatMap { it.values }

    /**
     * These with [value] for the cookie [name] of [site], or without it when that is null. So are its
     * copies at [others], which are those with the value it had. A cookie that is not here stays away.
     */
    fun changed(site: SiteOrigin, name: String, value: String?, others: Collection<SiteOrigin> = emptyList()): SiteCookies {
        val before = bySite[site]?.get(name) ?: return this
        val copies = others.filterTo(hashSetOf(site)) { bySite[it]?.get(name) == before }
        if (value != null && (!value.isSendable() || size() + copies.size * (value.length - before.length) > MAX_CHARS)) return this
        return SiteCookies(
            bySite.mapValues { (at, cookies) -> if (at !in copies) cookies else if (value == null) cookies - name else cookies + (name to value) }
                .filterValues { it.isNotEmpty() },
        )
    }

    /** As text that [decodeStored] reads, with [token]. */
    fun encode(token: AccountToken): String = buildString {
        append(FORMAT).append('\n').append(token.value).append('\n')
        for ((site, cookies) in bySite) for ((name, value) in cookies) append(site.address).append('\t').append(name).append('\t').append(value).append('\n')
        append(END)
    }

    private fun size(): Int = bySite.values.sumOf { cookies -> cookies.entries.sumOf { it.key.length + it.value.length } }

    override fun equals(other: Any?) = other is SiteCookies && other.bySite == bySite
    override fun hashCode() = bySite.hashCode()
    override fun toString() = "SiteCookies(${bySite.size} sites)"

    companion object {
        /** The most characters of names and values one source may keep. */
        const val MAX_CHARS = 16_384
        private const val FORMAT = "site cookies 2"

        /** What was kept before accounts had tokens: the same without the line of the token. */
        private const val WITHOUT_TOKEN = "site cookies 1"
        private const val END = "end"

        val None = SiteCookies(emptyMap())


        /** The cookies a browser would send to each site, as it writes them in a header. One that could not be sent again is left out. */
        fun signedIn(headers: Map<SiteOrigin, String?>): SiteCookies {
            var room = MAX_CHARS
            return SiteCookies(
                headers.mapValues { (_, header) ->
                    val cookies = LinkedHashMap<String, String>()
                    for (part in header.orEmpty().split(';')) {
                        val name = part.substringBefore('=', missingDelimiterValue = "").trim()
                        val value = part.substringAfter('=').trim()
                        // The first of one name is the one for the most specific path.
                        if (!name.isName() || !value.isSendable() || name in cookies || name.length + value.length > room) continue
                        room -= name.length + value.length
                        cookies[name] = value
                    }
                    cookies
                }.filterValues { it.isNotEmpty() },
            )
        }

        /** The cookies [decodeStored] reads. */
        fun decode(text: String): SiteCookies? = decodeStored(text)?.cookies

        /**
         * Reads what [encode] wrote: the line `site cookies 2`, the account's token alone on the next line, a line of site,
         * name and value apart by tabs for each cookie, and `end`. What was kept before accounts had tokens has the line
         * `site cookies 1` and no token, and is [AccountToken.Legacy]. Returns null for any other text, and for cookies of
         * an account no sign-in has: [AccountToken.Unknown], or [AccountToken.None] while there are cookies.
         */
        fun decodeStored(text: String): Stored? {
            val first = text.substringBefore('\n')
            if (first == WITHOUT_TOKEN) return decodeWithoutToken(text)?.let { Stored(it, AccountToken.Legacy) }
            if (first != FORMAT) return null
            val rest = text.substringAfter('\n', missingDelimiterValue = "")
            val token = AccountToken.parseOrNull(rest.substringBefore('\n'))?.takeIf { it != AccountToken.Unknown } ?: return null
            val cookies = decodeWithoutToken(WITHOUT_TOKEN + "\n" + rest.substringAfter('\n', missingDelimiterValue = "")) ?: return null
            return if (token == AccountToken.None && !cookies.isEmpty) null else Stored(cookies, token)
        }

        private fun decodeWithoutToken(text: String): SiteCookies? {
            val lines = text.split('\n')
            if (lines.size < 2 || lines.first() != WITHOUT_TOKEN || lines.last() != END) return null
            val bySite = LinkedHashMap<SiteOrigin, LinkedHashMap<String, String>>()
            for (line in lines.subList(1, lines.lastIndex)) {
                val (address, name, value) = line.split('\t').takeIf { it.size == 3 } ?: return null
                val site = SiteOrigin.of(address, allowLoopback = true)?.takeIf { it.address == address } ?: return null
                if (!name.isName() || !value.isSendable()) return null
                bySite.getOrPut(site, ::LinkedHashMap)[name] = value
            }
            return SiteCookies(bySite)
        }

        private fun String.isName() = isNotEmpty() && all { it in '!'..'~' && it !in "=;," }
        private fun String.isSendable() = all { it in ' '..'~' && it != ';' }
    }
}
