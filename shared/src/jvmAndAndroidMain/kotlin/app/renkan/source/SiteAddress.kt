package app.renkan.source

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress

/**
 * Whether [address] lies in the public internet, and not on this device, its network or its
 * carrier's. Java's own checks miss several of those ranges.
 */
internal fun isPublicAddress(address: InetAddress): Boolean {
    if (address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress || address.isSiteLocalAddress || address.isMulticastAddress) return false
    val bytes = address.address.map { it.toInt() and 0xFF }
    return when (address) {
        is Inet4Address -> !(bytes[0] == 0 || bytes[0] >= 240 || (bytes[0] == 100 && bytes[1] in 64..127))
        is Inet6Address -> when {
            bytes[0] and 0xFE == 0xFC -> false
            // Addresses that lead to an IPv4 one: 6to4, and translation for a network without IPv4.
            bytes[0] == 0x20 && bytes[1] == 0x02 -> false
            bytes.take(4) == TRANSLATED -> bytes.subList(4, 12).all { it == 0 } && isPublicAddress(InetAddress.getByAddress(address.address.copyOfRange(12, 16)))
            else -> bytes.take(12).any { it != 0 }
        }
        else -> false
    }
}

private val TRANSLATED = listOf(0x00, 0x64, 0xFF, 0x9B)
