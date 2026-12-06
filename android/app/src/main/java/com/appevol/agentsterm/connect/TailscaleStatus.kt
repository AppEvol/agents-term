package com.appevol.agentsterm.connect

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/** Whether this phone currently has a Tailscale address, as far as the app can see. */
sealed interface TailscaleStatus {
    /** A VPN on this phone holds [address], which is in a Tailscale range. */
    data class Active(val address: String) : TailscaleStatus

    /** No VPN that applies to this app holds a Tailscale address. */
    data object NotDetected : TailscaleStatus
}

private const val IPV4_FIRST_OCTET = 100
private const val IPV4_SECOND_OCTET_MASK = 0xC0
private const val IPV4_SECOND_OCTET_CGNAT = 0x40
private const val BYTE_MASK = 0xFF

/** Tailscale's IPv6 ULA prefix, `fd7a:115c:a1e0::/48`. */
private val TAILSCALE_IPV6_PREFIX = listOf(0xfd, 0x7a, 0x11, 0x5c, 0xa1, 0xe0)

/**
 * How long to wait for the system to report existing VPNs before concluding there is none. A
 * network callback never fires when no network matches, so "not detected" needs a timeout.
 */
private const val INITIAL_SETTLE_MS = 400L

/** True for the CGNAT range `100.64.0.0/10` that Tailscale assigns IPv4 addresses from. */
private fun Inet4Address.isTailscaleRange(): Boolean {
    val bytes = address
    val first = bytes[0].toInt() and BYTE_MASK
    val second = bytes[1].toInt() and BYTE_MASK
    return first == IPV4_FIRST_OCTET &&
        (second and IPV4_SECOND_OCTET_MASK) == IPV4_SECOND_OCTET_CGNAT
}

private fun Inet6Address.isTailscaleRange(): Boolean {
    val bytes = address
    return TAILSCALE_IPV6_PREFIX.indices.all {
        (bytes[it].toInt() and BYTE_MASK) == TAILSCALE_IPV6_PREFIX[it]
    }
}

/**
 * Picks the Tailscale address out of a VPN interface's [addresses], preferring IPv4 because that is
 * what the VM daemon binds to. Returns null when none of them is in a Tailscale range.
 *
 * Only pass addresses of VPN interfaces: mobile carriers hand out the same `100.64.0.0/10` range.
 */
fun findTailscaleAddress(addresses: Iterable<InetAddress>): String? {
    val v4 = addresses.firstOrNull { it is Inet4Address && it.isTailscaleRange() }
    val match = v4 ?: addresses.firstOrNull { it is Inet6Address && it.isTailscaleRange() }
    return match?.hostAddress
}

/**
 * True when [rawHost] unambiguously names a Tailscale target:
 * - IPv4 literal in Tailscale's CGNAT range (`100.64.0.0/10`)
 * - IPv6 literal in Tailscale's ULA prefix (`fd7a:115c:a1e0::/48`)
 * - MagicDNS hostname under `.ts.net` (e.g. `my-vm.tail1234.ts.net`)
 *
 * Purely syntactic — never performs DNS lookups.
 */
fun isTailscaleHost(rawHost: String): Boolean {
    val cleaned = cleanHost(rawHost).trim('[', ']').lowercase(Locale.ROOT)
    if (cleaned.isEmpty()) return false

    val dnsHost = cleaned.trimEnd('.')
    if (isTailscaleMagicDnsHost(dnsHost)) return true

    parseTailscaleIpv4Literal(cleaned)?.let {
        return it
    }
    return isTailscaleIpv6Literal(cleaned)
}

private fun isTailscaleMagicDnsHost(dnsHost: String): Boolean {
    if (!dnsHost.endsWith(TAILSCALE_MAGIC_DNS_SUFFIX)) return false
    val prefix = dnsHost.removeSuffix(TAILSCALE_MAGIC_DNS_SUFFIX)
    if (prefix.isEmpty() || prefix.startsWith('.') || prefix.endsWith('.')) return false
    return prefix.split('.').all(::isValidDnsLabel)
}

private fun isValidDnsLabel(label: String): Boolean {
    if (label.isEmpty() || label.length > MAX_DNS_LABEL_LEN) return false
    if (label.first() == '-' || label.last() == '-') return false
    return label.all { it in 'a'..'z' || it in '0'..'9' || it == '-' }
}

private const val MAX_DNS_LABEL_LEN = 63

/**
 * Silent trust-on-first-use (TOFU) is only allowed inside an active Tailscale tunnel targeting a
 * Tailscale IP or `.ts.net` MagicDNS host.
 */
fun shouldAllowSilentTofu(rawHost: String, isTailscaleVpnActive: Boolean = false): Boolean =
    isTailscaleVpnActive && isTailscaleHost(rawHost)

private const val TAILSCALE_MAGIC_DNS_SUFFIX = ".ts.net"

private fun parseTailscaleIpv4Literal(host: String): Boolean? {
    val parts = host.split('.')
    if (parts.size != 4) return null
    val octets = IntArray(4)
    for (i in parts.indices) {
        val part = parts[i]
        if (part.isEmpty() || part.length > 3 || !part.all { it in '0'..'9' }) return null
        if (part.length > 1 && part[0] == '0') return null
        val value = part.toIntOrNull() ?: return null
        if (value !in 0..BYTE_MASK) return null
        octets[i] = value
    }
    return octets[0] == IPV4_FIRST_OCTET &&
        (octets[1] and IPV4_SECOND_OCTET_MASK) == IPV4_SECOND_OCTET_CGNAT
}

private fun isTailscaleIpv6Literal(host: String): Boolean {
    if (host.count { it == ':' } < 2) return false
    if (!host.all(::isIpv6LiteralChar)) return false
    val addr = runCatching { InetAddress.getByName(host) }.getOrNull() ?: return false
    return when (addr) {
        is Inet6Address -> addr.isTailscaleRange()
        is Inet4Address -> addr.isTailscaleRange()
        else -> false
    }
}

private const val IPV6_LITERAL_CHARS = "0123456789abcdef:."

private fun isIpv6LiteralChar(ch: Char): Boolean = ch in IPV6_LITERAL_CHARS

/**
 * Emits this phone's [TailscaleStatus] and keeps it current as VPNs connect and disconnect. Needs
 * only `ACCESS_NETWORK_STATE`.
 */
fun tailscaleStatusFlow(context: Context): Flow<TailscaleStatus> = callbackFlow {
    val connectivity = context.applicationContext.getSystemService(ConnectivityManager::class.java)
    if (connectivity == null) {
        trySend(TailscaleStatus.NotDetected)
        awaitClose()
        return@callbackFlow
    }
    val vpnAddresses = ConcurrentHashMap<Network, List<InetAddress>>()

    fun publish() {
        val address = vpnAddresses.values.firstNotNullOfOrNull { findTailscaleAddress(it) }
        trySend(
            if (address != null) TailscaleStatus.Active(address) else TailscaleStatus.NotDetected,
        )
    }

    val callback =
        object : ConnectivityManager.NetworkCallback() {
            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                vpnAddresses[network] = linkProperties.linkAddresses.map { it.address }
                publish()
            }

            override fun onLost(network: Network) {
                vpnAddresses.remove(network)
                publish()
            }
        }
    // Default requests exclude VPNs, so ask for the VPN transport explicitly.
    val request =
        NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_VPN)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
    connectivity.registerNetworkCallback(request, callback)
    launch {
        delay(INITIAL_SETTLE_MS)
        publish()
    }
    awaitClose { connectivity.unregisterNetworkCallback(callback) }
}
    .distinctUntilChanged()
