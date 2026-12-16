package app.renkan.library.storage

import kotlin.jvm.JvmInline

/**
 * One website a source may use: its scheme, host and port, and nothing below or beside it. Equal
 * sites have equal [address]. Being an origin permits no connection until the person approves it.
 */
@JvmInline
value class SiteOrigin private constructor(val address: String) {

    override fun toString(): String = address

    companion object {
        private val loopback = setOf("localhost", "127.0.0.1")

        /** Names that only mean something on this device or its network. */
        private val localNames = setOf("localhost", "local", "internal", "lan", "home", "corp", "intranet")

        /**
         * The origin of any web [address], or null when it is not one of a public website: it must
         * use HTTPS, name a host that can exist in the public name system and carry no user name.
         * With [allowLoopback], `http` addresses of this device count too. What follows the host may
         * hold characters that are encoded only when it is requested.
         */
        fun of(address: String, allowLoopback: Boolean = false): SiteOrigin? {
            if ('\\' in address) return null
            val scheme = address.substringBefore("://", missingDelimiterValue = "")
            val authority = address.drop(scheme.length + 3).takeWhile { it !in "/?#" }
            if ('@' in authority || '[' in authority) return null
            val server = SourceServer.parse("$scheme://$authority")?.address ?: return null
            val host = server.substringAfter("://").substringBefore(':')
            val permitted = if (server.startsWith("https://")) isPublicName(host) else allowLoopback && host in loopback
            return if (permitted) SiteOrigin(server) else null
        }

        internal fun stored(address: String): SiteOrigin = SiteOrigin(address)

        /** Some resolvers read a last label of digits, also in base 16, as the end of an IP address. */
        private fun isPublicName(host: String): Boolean {
            val last = host.substringAfterLast('.', missingDelimiterValue = "")
            return last.isNotEmpty() && last[0] !in '0'..'9' && last !in localNames && !host.endsWith(".home.arpa")
        }
    }
}

/** The most sites one source may use. */
const val MAX_SITES = 64
