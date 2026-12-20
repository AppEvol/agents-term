package com.appevol.agentsterm.connect

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import com.appevol.agentsterm.sync.NetworkConnectivityEvent
import com.appevol.agentsterm.sync.NetworkConnectivityMonitor
import com.appevol.agentsterm.sync.NetworkEventCoalescer
import com.appevol.agentsterm.sync.NetworkStateTracker
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch

private const val DEFAULT_DEBOUNCE_MS = 200L
private const val INITIAL_VPN_SETTLE_MS = 400L

/**
 * Thin Android OS wrapper delegating transition and coalescing logic to [NetworkStateTracker] and
 * [NetworkEventCoalescer].
 *
 * Registers three callbacks:
 * - Default network callback (detects actual default-handle switches; ignores link-property churn).
 * - Non-VPN network callback without `NET_CAPABILITY_INTERNET` / `NET_CAPABILITY_VALIDATED` (keeps
 *   local-only Wi-Fi classified as online).
 * - VPN callback (`TRANSPORT_VPN`, emitting only on add/loss or `linkAddresses` IP changes).
 */
class AndroidNetworkConnectivityMonitor(
    context: Context,
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
    debounceMs: Long = DEFAULT_DEBOUNCE_MS,
) : NetworkConnectivityMonitor {
    private val connectivity =
        context.applicationContext.getSystemService(ConnectivityManager::class.java)
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val closed = AtomicBoolean(false)

    private val _events =
        MutableSharedFlow<NetworkConnectivityEvent>(
            extraBufferCapacity = 16,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )
    override val events: Flow<NetworkConnectivityEvent> = _events.asSharedFlow()

    private val initialNetwork: Network? = runCatching { connectivity?.activeNetwork }.getOrNull()
    private val tracker =
        NetworkStateTracker(
            initialDefaultNetwork = initialNetwork,
            initialAlwaysOnlineFallback = connectivity == null,
        )

    override val isOnline: Boolean
        get() = tracker.isOnline

    private val coalescer =
        NetworkEventCoalescer(
            scope = scope,
            debounceMs = debounceMs,
            initialOnline = tracker.isOnline,
            onEmit = { event -> _events.tryEmit(event) },
        )

    private val defaultCallback =
        object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                tracker.onDefaultNetworkAvailable(network)?.let(coalescer::submit)
            }

            override fun onLost(network: Network) {
                tracker.onDefaultNetworkLost(network)?.let(coalescer::submit)
            }

            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                // Routine link-property churn on the same default network (DNS/IPv6/DHCP renewal)
                // never warrants probing or tearing down live WireGuard/Tailscale sockets.
            }
        }

    private val nonVpnCallback =
        object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                tracker.onNonVpnNetworkAvailable(network)?.let(coalescer::submit)
            }

            override fun onLost(network: Network) {
                tracker.onNonVpnNetworkLost(network)?.let(coalescer::submit)
            }
        }

    private val vpnCallback =
        object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                tracker.onVpnNetworkAvailable(network)?.let(coalescer::submit)
            }

            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                val addresses = linkProperties.linkAddresses.map { it.toString() }
                tracker.onVpnLinkPropertiesChanged(network, addresses)?.let(coalescer::submit)
            }

            override fun onLost(network: Network) {
                tracker.onVpnNetworkLost(network)?.let(coalescer::submit)
            }
        }

    private val registeredDefault: Boolean
    private val registeredNonVpn: Boolean
    private val registeredVpn: Boolean

    init {
        registeredDefault =
            if (connectivity != null) {
                runCatching { connectivity.registerDefaultNetworkCallback(defaultCallback) }
                    .isSuccess
            } else {
                false
            }
        registeredNonVpn =
            if (connectivity != null) {
                val nonVpnRequest =
                    NetworkRequest.Builder()
                        .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                        .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                        .build()
                runCatching { connectivity.registerNetworkCallback(nonVpnRequest, nonVpnCallback) }
                    .isSuccess
            } else {
                false
            }
        if (connectivity != null && !registeredDefault && !registeredNonVpn) {
            tracker.setAlwaysOnlineFallback(true)
        }
        registeredVpn =
            if (connectivity != null) {
                val vpnRequest =
                    NetworkRequest.Builder()
                        .addTransportType(NetworkCapabilities.TRANSPORT_VPN)
                        .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                        .build()
                runCatching { connectivity.registerNetworkCallback(vpnRequest, vpnCallback) }
                    .isSuccess
            } else {
                false
            }
        scope.launch {
            delay(INITIAL_VPN_SETTLE_MS)
            tracker.onVpnSettled()
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        coalescer.cancel()
        if (connectivity != null) {
            if (registeredDefault) {
                runCatching { connectivity.unregisterNetworkCallback(defaultCallback) }
            }
            if (registeredNonVpn) {
                runCatching { connectivity.unregisterNetworkCallback(nonVpnCallback) }
            }
            if (registeredVpn) {
                runCatching { connectivity.unregisterNetworkCallback(vpnCallback) }
            }
        }
        scope.cancel()
    }
}
