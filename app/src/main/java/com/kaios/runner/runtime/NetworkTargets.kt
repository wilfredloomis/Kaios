package com.kaios.runner.runtime

import java.net.InetAddress
import java.net.URI

/**
 * Decides which remote hosts privileged runtime code may reach.
 *
 * Both the loopback proxy and the download manager fetch URLs chosen by page content, so
 * both can be pointed at the device's own network. Keeping the rule in one place means a
 * range added here covers every caller rather than only the one that prompted it.
 */
object NetworkTargets {

    /** True when [uri] is an HTTPS URL whose every resolved address is publicly routable. */
    fun isAllowedTarget(uri: URI?): Boolean {
        if (uri == null || uri.scheme != "https") return false
        val host = uri.host
        return !host.isNullOrBlank() && isPublicHost(host)
    }

    /**
     * Resolves [host] and requires every answer to be public. All addresses are checked,
     * not just the first: a name that resolves to one public and one private address would
     * otherwise slip through depending on ordering.
     */
    fun isPublicHost(host: String): Boolean = runCatching {
        val addresses = InetAddress.getAllByName(host)
        addresses.isNotEmpty() && addresses.all { isPublicAddress(it) }
    }.getOrDefault(false)

    fun isPublicAddress(address: InetAddress): Boolean =
        !address.isAnyLocalAddress &&
            !address.isLoopbackAddress &&
            !address.isLinkLocalAddress &&
            !address.isSiteLocalAddress &&
            !address.isMulticastAddress &&
            !isCarrierGradeNat(address) &&
            !isUniqueLocalIpv6(address)

    /** 100.64.0.0/10 — shared address space, not covered by isSiteLocalAddress. */
    fun isCarrierGradeNat(address: InetAddress): Boolean {
        val bytes = address.address
        if (bytes.size != 4) return false
        val first = bytes[0].toInt() and 0xFF
        val second = bytes[1].toInt() and 0xFF
        return first == 100 && second in 64..127
    }

    /** fc00::/7 — IPv6 unique local addresses; isSiteLocalAddress only matches fec0::/10. */
    fun isUniqueLocalIpv6(address: InetAddress): Boolean {
        val bytes = address.address
        if (bytes.size != 16) return false
        return (bytes[0].toInt() and 0xFE) == 0xFC
    }
}
