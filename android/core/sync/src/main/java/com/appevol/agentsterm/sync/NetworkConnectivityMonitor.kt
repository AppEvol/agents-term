package com.appevol.agentsterm.sync

import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch

/** Connectivity transitions relevant to the app's WebSocket and HTTP connection pools. */
sealed interface NetworkConnectivityEvent {
    /** Device transitioned from offline to having a usable network. */
    data object Available : NetworkConnectivityEvent

    /** Device lost all usable non-VPN networks and has no active connectivity. */
    data object Lost : NetworkConnectivityEvent

    /** Default network handle switched (e.g. Wi-Fi <-> cellular). */
    data object Changed : NetworkConnectivityEvent

    /** A VPN interface (such as Tailscale or WireGuard) was added, lost, or changed IP address. */
    data object VpnChanged : NetworkConnectivityEvent
}

/**
 * Observes OS network and VPN transitions so repositories and streams can pause offline retries,
 * evict stale pooled REST sockets, and probe or reconnect promptly across handoffs.
 */
interface NetworkConnectivityMonitor : AutoCloseable {
    val events: Flow<NetworkConnectivityEvent>
    val isOnline: Boolean

    override fun close()
}

/** Default monitor used in tests and standalone callers without an Android `Context`. */
object NoOpNetworkConnectivityMonitor : NetworkConnectivityMonitor {
    override val events: Flow<NetworkConnectivityEvent> = emptyFlow()
    override val isOnline: Boolean = true

    override fun close() = Unit
}

private const val IPV4_OCTET_COUNT = 4
private const val IPV4_MAX_OCTET = 255
private const val IPV4_LOOPBACK_FIRST_OCTET = 127
private const val IPV6_GROUP_COUNT = 8
private const val DEFAULT_COALESCE_DEBOUNCE_MS = 200L

/**
 * Returns true when [rawHost] targets the device's own loopback interface (`localhost`,
 * `127.0.0.0/8`, `::1`, `[::1]`, expanded IPv6 loopback, or `::ffff:127.0.0.0/8`).
 *
 * Purely syntactic — never performs DNS lookups.
 */
fun isLoopbackHost(rawHost: String): Boolean {
    val stripped =
        rawHost
            .trim()
            .removePrefix("http://")
            .removePrefix("https://")
            .removePrefix("ws://")
            .removePrefix("wss://")
            .substringBefore('/')
            .trim()
            .lowercase(Locale.ROOT)
    if (stripped.isEmpty()) return false

    val unbracketed =
        if (stripped.startsWith('[') && stripped.endsWith(']')) {
            stripped.substring(1, stripped.length - 1)
        } else {
            stripped
        }
    val withoutZone = unbracketed.substringBefore('%')
    val dnsHost = withoutZone.trimEnd('.')
    if (dnsHost == "localhost") return true
    if (isLoopbackIpv4(withoutZone)) return true
    return isLoopbackIpv6(withoutZone)
}

private fun isLoopbackIpv4(host: String): Boolean {
    val parts = host.split('.')
    if (parts.size != IPV4_OCTET_COUNT) return false
    var first = -1
    for ((index, part) in parts.withIndex()) {
        if (part.isEmpty() || !part.all { it in '0'..'9' }) return false
        val value = part.toIntOrNull() ?: return false
        if (value !in 0..IPV4_MAX_OCTET) return false
        if (index == 0) first = value
    }
    return first == IPV4_LOOPBACK_FIRST_OCTET
}

private fun isLoopbackIpv6(host: String): Boolean {
    if (host == "::1") return true
    if (host.startsWith("::ffff:")) {
        return isLoopbackIpv4(host.removePrefix("::ffff:"))
    }
    val groups = host.split(':')
    if (groups.size != IPV6_GROUP_COUNT) return false
    for (index in 0 until IPV6_GROUP_COUNT - 1) {
        val group = groups[index]
        if (group.isEmpty() || group.length > 4 || !group.all(::isHexDigit)) return false
        if (group.toInt(16) != 0) return false
    }
    val last = groups.last()
    if (last.isEmpty() || last.length > 4 || !last.all(::isHexDigit)) return false
    return last.toInt(16) == 1
}

private fun isHexDigit(ch: Char): Boolean = ch in '0'..'9' || ch in 'a'..'f'

/**
 * Pure, testable network transition state machine shared by Android OS callbacks and JVM tests.
 *
 * Roaming guarantees:
 * - Same default network handle + `onLinkPropertiesChanged` emits NO event (ignores DNS/IPv6/DHCP
 *   churn).
 * - Only a default network *handle* switch emits [NetworkConnectivityEvent.Changed].
 * - Any available non-VPN network keeps [isOnline] true (so local-only Wi-Fi without
 *   `NET_CAPABILITY_VALIDATED` internet is never misclassified as offline).
 * - VPN callbacks emit [NetworkConnectivityEvent.VpnChanged] only when a VPN network is added,
 *   removed, or its link IP addresses actually change (ignoring DNS and route churn).
 */
class NetworkStateTracker(
    initialDefaultNetwork: Any? = null,
    initialNonVpnNetworks: Set<Any> = emptySet(),
    initialAlwaysOnlineFallback: Boolean = false,
) {
    private val lock = Any()
    private var currentDefaultNetwork: Any? = initialDefaultNetwork
    private var lastDefaultNetwork: Any? = initialDefaultNetwork
    private val nonVpnNetworks = initialNonVpnNetworks.toMutableSet()
    private val vpnLinkAddresses = mutableMapOf<Any, Set<String>?>()
    private var vpnSettled = false
    private var alwaysOnlineFallback = initialAlwaysOnlineFallback

    val isOnline: Boolean
        get() = synchronized(lock) { isOnlineLocked() }

    fun setAlwaysOnlineFallback(enabled: Boolean) {
        synchronized(lock) { alwaysOnlineFallback = enabled }
    }

    fun onVpnSettled() {
        synchronized(lock) { vpnSettled = true }
    }

    fun onDefaultNetworkAvailable(network: Any): NetworkConnectivityEvent? =
        synchronized(lock) {
            val wasOnline = isOnlineLocked()
            val previous = currentDefaultNetwork
            val prevLast = lastDefaultNetwork
            currentDefaultNetwork = network
            lastDefaultNetwork = network
            when {
                previous == network -> null
                previous != null -> NetworkConnectivityEvent.Changed
                !wasOnline -> NetworkConnectivityEvent.Available
                prevLast != null && prevLast != network -> NetworkConnectivityEvent.Changed
                network in nonVpnNetworks -> null
                else -> NetworkConnectivityEvent.Changed
            }
        }

    fun onDefaultNetworkLost(network: Any): NetworkConnectivityEvent? =
        synchronized(lock) {
            if (currentDefaultNetwork != network) return@synchronized null
            currentDefaultNetwork = null
            if (!isOnlineLocked()) {
                lastDefaultNetwork = null
                NetworkConnectivityEvent.Lost
            } else {
                null
            }
        }

    fun onNonVpnNetworkAvailable(network: Any): NetworkConnectivityEvent? =
        synchronized(lock) {
            val wasOnline = isOnlineLocked()
            nonVpnNetworks.add(network)
            if (!wasOnline) NetworkConnectivityEvent.Available else null
        }

    fun onNonVpnNetworkLost(network: Any): NetworkConnectivityEvent? =
        synchronized(lock) {
            val removed = nonVpnNetworks.remove(network)
            if (removed && !isOnlineLocked()) {
                lastDefaultNetwork = null
                NetworkConnectivityEvent.Lost
            } else {
                null
            }
        }

    fun onVpnNetworkAvailable(network: Any): NetworkConnectivityEvent? =
        synchronized(lock) {
            val isNew = !vpnLinkAddresses.containsKey(network)
            if (isNew) {
                vpnLinkAddresses[network] = null
            }
            if (isNew && vpnSettled) NetworkConnectivityEvent.VpnChanged else null
        }

    fun onVpnLinkPropertiesChanged(
        network: Any,
        linkAddresses: Iterable<String>,
    ): NetworkConnectivityEvent? =
        synchronized(lock) {
            val normalized =
                linkAddresses.mapNotNull { it.trim().takeIf(String::isNotEmpty) }.toSet()
            val previous = vpnLinkAddresses.put(network, normalized)
            if (vpnSettled && previous != null && previous != normalized) {
                NetworkConnectivityEvent.VpnChanged
            } else {
                null
            }
        }

    fun onVpnNetworkLost(network: Any): NetworkConnectivityEvent? =
        synchronized(lock) {
            val existed = vpnLinkAddresses.containsKey(network)
            vpnLinkAddresses.remove(network)
            if (existed && vpnSettled) NetworkConnectivityEvent.VpnChanged else null
        }

    private fun isOnlineLocked(): Boolean =
        alwaysOnlineFallback || currentDefaultNetwork != null || nonVpnNetworks.isNotEmpty()
}

/**
 * Coalesces rapid bursts of OS network/VPN callbacks within [debounceMs] so a single handoff (e.g.
 * Wi-Fi -> cellular with VPN update) produces one downstream event.
 */
class NetworkEventCoalescer(
    private val scope: CoroutineScope,
    private val debounceMs: Long = DEFAULT_COALESCE_DEBOUNCE_MS,
    initialOnline: Boolean,
    private val onEmit: (NetworkConnectivityEvent) -> Unit,
) {
    private val lock = Any()
    private var lastEmittedOnline = initialOnline
    private var pendingEvent: NetworkConnectivityEvent? = null
    private var flushJob: Job? = null

    fun submit(event: NetworkConnectivityEvent) {
        synchronized(lock) {
            pendingEvent = mergeEvents(pendingEvent, event, lastEmittedOnline)
            flushJob?.cancel()
            flushJob = scope.launch {
                delay(debounceMs)
                val toEmit =
                    synchronized(lock) {
                        val next = pendingEvent
                        pendingEvent = null
                        flushJob = null
                        if (next != null) {
                            lastEmittedOnline = next != NetworkConnectivityEvent.Lost
                        }
                        next
                    }
                if (toEmit != null) {
                    onEmit(toEmit)
                }
            }
        }
    }

    fun cancel() {
        synchronized(lock) {
            flushJob?.cancel()
            flushJob = null
            pendingEvent = null
        }
    }

    companion object {
        fun mergeEvents(
            current: NetworkConnectivityEvent?,
            incoming: NetworkConnectivityEvent,
            lastEmittedOnline: Boolean,
        ): NetworkConnectivityEvent =
            when {
                current == null -> incoming
                incoming == NetworkConnectivityEvent.Lost -> NetworkConnectivityEvent.Lost
                incoming == NetworkConnectivityEvent.VpnChanged ->
                    NetworkConnectivityEvent.VpnChanged
                current == NetworkConnectivityEvent.VpnChanged ->
                    NetworkConnectivityEvent.VpnChanged
                current == NetworkConnectivityEvent.Lost &&
                    incoming == NetworkConnectivityEvent.Available ->
                    if (lastEmittedOnline) {
                        NetworkConnectivityEvent.Changed
                    } else {
                        NetworkConnectivityEvent.Available
                    }
                else -> incoming
            }
    }
}
