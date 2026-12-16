package app.renkan.catalog

import java.net.InetAddress
import java.net.URI
import java.net.URISyntaxException

/**
 * An address a catalog may be fetched from: HTTPS, with a host and without credentials or a fragment.
 * Equal addresses have equal [text]: the scheme and host are lowercase and the default port is left out.
 */
internal class CatalogAddress private constructor(private val uri: URI) {

    val text: String = uri.toString()
    val host: String = uri.host

    /** Scheme, host and, unless it is the default, port. Addresses of one origin reach one server. */
    val origin: String = "${uri.scheme}://$host${if (uri.port == -1) "" else ":${uri.port}"}"

    /**
     * Whether the host names this device or its local network by itself, without looking it up: an IP
     * address not reachable from the internet, `localhost`, a `.local` name or a name without a dot.
     */
    val isLocal: Boolean
        get() {
            literalAddress(host)?.let { return it.isOnLocalNetwork() }
            return '.' !in host || host.endsWith(".localhost") || host.endsWith(".local")
        }

    override fun toString(): String = text

    companion object {
        const val MAX_LENGTH = 2048

        /**
         * Reads [text], or returns null when it is not such an address. [allowLoopbackHttp] also
         * accepts plain HTTP to this device, which only builds that replay fixtures set.
         */
        fun parse(text: String, allowLoopbackHttp: Boolean): CatalogAddress? = of(uriOrNull(text), allowLoopbackHttp)

        /** Reads [reference] as a link found at [base]. */
        fun resolve(base: CatalogAddress, reference: String, allowLoopbackHttp: Boolean): CatalogAddress? =
            of(uriOrNull(reference)?.takeIf { reference.isNotEmpty() }?.let(base.uri::resolve), allowLoopbackHttp)

        private fun uriOrNull(text: String): URI? {
            if (text.length > MAX_LENGTH) return null
            return try {
                URI(text)
            } catch (_: URISyntaxException) {
                null
            }
        }

        private fun of(uri: URI?, allowLoopbackHttp: Boolean): CatalogAddress? {
            if (uri == null || uri.rawUserInfo != null || uri.rawFragment != null) return null
            val scheme = uri.scheme?.lowercase() ?: return null
            val host = uri.host?.lowercase()?.removeSuffix(".")?.ifEmpty { null } ?: return null
            if (!isUnambiguous(host)) return null
            if (uri.port == 0 || uri.port > 65_535) return null
            if (scheme != "https" && !(scheme == "http" && allowLoopbackHttp && isLoopback(host))) return null
            val port = if (uri.port == (if (scheme == "https") 443 else 80)) "" else if (uri.port == -1) "" else ":${uri.port}"
            val path = uri.rawPath.orEmpty().ifEmpty { "/" }
            val query = uri.rawQuery?.let { "?$it" }.orEmpty()
            return uriOrNull("$scheme://$host$port$path$query")?.normalize()?.takeIf { it.host != null }?.let(::CatalogAddress)
        }

        /** The hosts the fixture build's network security configuration accepts plain HTTP from. */
        private fun isLoopback(host: String): Boolean = host == "localhost" || host == "127.0.0.1"

        /**
         * Refuses hosts such as `2130706433`, `127.1` or `0x7f.0.0.1`, which systems may read as an IP
         * address although they look like a name, and IPv6 addresses with a zone, which names a network
         * interface of one device.
         */
        private fun isUnambiguous(host: String): Boolean =
            if (host.startsWith("[")) '%' !in host else host.substringAfterLast('.').first() !in '0'..'9' || dottedQuad.matches(host)

        private val dottedQuad = Regex("""((25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)(\.(?!$)|$)){4}""")

        /** The address [host] spells out, without a lookup, or null when it is a name. */
        private fun literalAddress(host: String): InetAddress? =
            if (host.startsWith("[") || dottedQuad.matches(host)) InetAddress.getByName(host) else null
    }
}

/** Whether this address is this device, its local network, or otherwise not a server on the internet. */
internal fun InetAddress.isOnLocalNetwork(): Boolean {
    if (isAnyLocalAddress || isLoopbackAddress || isLinkLocalAddress || isSiteLocalAddress || isMulticastAddress) return true
    val bytes = address.map { it.toInt() and 0xFF }
    return when (bytes.size) {
        // Shared address space of carriers, 100.64.0.0/10, and 0.0.0.0/8.
        4 -> bytes[0] == 0 || (bytes[0] == 100 && bytes[1] in 64..127) || bytes[0] >= 240
        // Unique local addresses, fc00::/7, and NAT64 and 6to4 forms, which carry an IPv4 address.
        else -> bytes[0] and 0xFE == 0xFC || embeddedIpv4(bytes)?.isOnLocalNetwork() == true
    }
}

private fun embeddedIpv4(bytes: List<Int>): InetAddress? {
    val from = when {
        bytes.take(12) == listOf(0x00, 0x64, 0xFF, 0x9B, 0, 0, 0, 0, 0, 0, 0, 0) -> 12
        bytes[0] == 0x20 && bytes[1] == 0x02 -> 2
        else -> return null
    }
    return InetAddress.getByAddress(ByteArray(4) { bytes[from + it].toByte() })
}
