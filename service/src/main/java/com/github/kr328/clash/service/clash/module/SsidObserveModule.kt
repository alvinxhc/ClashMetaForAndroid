package com.github.kr328.clash.service.clash.module

import android.app.Service
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Build
import androidx.core.content.getSystemService
import com.github.kr328.clash.common.constants.Intents
import com.github.kr328.clash.common.log.Log
import com.github.kr328.clash.common.util.normalizeSsid
import com.github.kr328.clash.common.util.resolveWifiSsid
import com.github.kr328.clash.service.store.ServiceStore
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.selects.select
import java.util.concurrent.ConcurrentHashMap

class SsidObserveModule(service: Service) : Module<SsidObserveModule.State>(service) {
    sealed class State {
        data class Paused(val ssid: String) : State()
        object Active : State()
    }

    private val connectivity = service.getSystemService<ConnectivityManager>()!!
    private val store = ServiceStore(service)
    private val refresh = Channel<Boolean>(Channel.CONFLATED)
    private val wifiNetworks = ConcurrentHashMap<Network, String>()

    private val request = NetworkRequest.Builder().apply {
        addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
    }.build()

    private fun createCallback(): ConnectivityManager.NetworkCallback {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            object : ConnectivityManager.NetworkCallback(FLAG_INCLUDE_LOCATION_INFO) {
                override fun onAvailable(network: Network) {
                    updateNetworkSsid(network, null)
                    refresh.trySend(true)
                }

                override fun onCapabilitiesChanged(
                    network: Network,
                    networkCapabilities: NetworkCapabilities
                ) {
                    updateNetworkSsid(network, networkCapabilities)
                    refresh.trySend(true)
                }

                override fun onLost(network: Network) {
                    wifiNetworks.remove(network)
                    refresh.trySend(true)
                }
            }
        } else {
            object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    updateNetworkSsid(network, null)
                    refresh.trySend(true)
                }

                override fun onCapabilitiesChanged(
                    network: Network,
                    networkCapabilities: NetworkCapabilities
                ) {
                    updateNetworkSsid(network, networkCapabilities)
                    refresh.trySend(true)
                }

                override fun onLost(network: Network) {
                    wifiNetworks.remove(network)
                    refresh.trySend(true)
                }
            }
        }
    }

    private val callback = createCallback()

    private fun updateNetworkSsid(network: Network, capabilities: NetworkCapabilities?) {
        val ssid = service.resolveWifiSsid(network, capabilities)
        if (ssid != null) {
            wifiNetworks[network] = ssid
        } else {
            wifiNetworks.remove(network)
        }
    }

    private fun computeDesiredState(): State {
        if (!store.wifiAutoPause) {
            return State.Active
        }

        val targetSsids = store.wifiPauseSsids
            .mapNotNull { it.normalizeSsid() }
            .toSet()
        if (targetSsids.isEmpty()) {
            return State.Active
        }

        for ((network, cachedSsid) in wifiNetworks.entries) {
            val caps = runCatching { connectivity.getNetworkCapabilities(network) }.getOrNull()
            if (caps == null || !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                wifiNetworks.remove(network)
                continue
            }
            val ssid = service.resolveWifiSsid(network, caps) ?: cachedSsid
            if (ssid in targetSsids) {
                return State.Paused(ssid)
            }
        }

        val fallbackSsid = findConnectedWifiSsidFallback()
        if (fallbackSsid != null && fallbackSsid in targetSsids) {
            return State.Paused(fallbackSsid)
        }

        return State.Active
    }

    private fun findConnectedWifiSsidFallback(): String? {
        @Suppress("DEPRECATION")
        val networks = runCatching { connectivity.allNetworks }.getOrNull().orEmpty()
        var hasWifiTransport = false
        for (net in networks) {
            val caps = runCatching { connectivity.getNetworkCapabilities(net) }.getOrNull() ?: continue
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) continue
            hasWifiTransport = true
            val ssid = service.resolveWifiSsid(net, caps)
            if (ssid != null) return ssid
        }
        return if (hasWifiTransport) service.resolveWifiSsid() else null
    }

    override suspend fun run() = coroutineScope {
        val configChanged = receiveBroadcast(requireSelf = true, capacity = Channel.CONFLATED) {
            addAction(Intents.ACTION_WIFI_AUTO_CHANGED)
        }

        val systemEvents = receiveBroadcast(requireSelf = false, capacity = Channel.CONFLATED) {
            addAction(Intent.ACTION_SCREEN_ON)
            @Suppress("DEPRECATION")
            addAction(WifiManager.NETWORK_STATE_CHANGED_ACTION)
        }

        var registered = false
        try {
            connectivity.registerNetworkCallback(request, callback)
            registered = true
        } catch (e: Exception) {
            Log.w("SsidObserve register failed", e)
        }

        var lastEmitted: State? = null
        var pendingJob: Job? = null

        suspend fun evaluateAndEmit() {
            val desired = computeDesiredState()
            if (desired != lastEmitted) {
                Log.i("SsidObserve state: $lastEmitted -> $desired")
                lastEmitted = desired
                enqueueEvent(desired)
            }
        }

        // Initial immediate check on service startup
        evaluateAndEmit()

        try {
            while (isActive) {
                val debounce = select<Boolean> {
                    configChanged.onReceive { false }
                    systemEvents.onReceive { true }
                    refresh.onReceive { it }
                }

                pendingJob?.cancel()
                if (!debounce) {
                    evaluateAndEmit()
                } else {
                    pendingJob = launch {
                        delay(DEBOUNCE_MS)
                        evaluateAndEmit()
                    }
                }
            }
        } finally {
            withContext(NonCancellable) {
                pendingJob?.cancel()
                if (registered) {
                    runCatching { connectivity.unregisterNetworkCallback(callback) }
                }
            }
        }
    }

    companion object {
        private const val DEBOUNCE_MS = 1200L
    }
}
