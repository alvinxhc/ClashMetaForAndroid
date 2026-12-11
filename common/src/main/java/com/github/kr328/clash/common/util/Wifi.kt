package com.github.kr328.clash.common.util

import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.core.content.getSystemService
import androidx.core.location.LocationManagerCompat

fun String?.normalizeSsid(): String? {
    val raw = this?.trim() ?: return null
    if (raw.isEmpty() || raw.equals("<unknown ssid>", ignoreCase = true) || raw == "0x") {
        return null
    }
    val unquoted = if (raw.length >= 2 && raw.startsWith("\"") && raw.endsWith("\"")) {
        raw.substring(1, raw.length - 1)
    } else {
        raw
    }
    return unquoted.trim().takeIf {
        it.isNotEmpty() && !it.equals("<unknown ssid>", ignoreCase = true) && it != "0x"
    }
}

fun Context.hasFineLocationPermission(): Boolean {
    return ContextCompat.checkSelfPermission(
        this,
        android.Manifest.permission.ACCESS_FINE_LOCATION
    ) == PackageManager.PERMISSION_GRANTED
}

fun Context.hasBackgroundLocationPermission(): Boolean {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        ContextCompat.checkSelfPermission(
            this,
            android.Manifest.permission.ACCESS_BACKGROUND_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
    } else {
        true
    }
}

fun Context.isLocationServiceEnabled(): Boolean {
    val locationManager = getSystemService<LocationManager>() ?: return true
    return LocationManagerCompat.isLocationEnabled(locationManager)
}

fun Context.resolveWifiSsid(network: Network? = null, capabilities: NetworkCapabilities? = null): String? {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        val caps = capabilities ?: network?.let {
            runCatching { getSystemService<ConnectivityManager>()?.getNetworkCapabilities(it) }.getOrNull()
        }
        val wifiInfo = caps?.transportInfo as? WifiInfo
        val fromCaps = wifiInfo?.ssid.normalizeSsid()
        if (fromCaps != null) {
            return fromCaps
        }
    }

    val cm = getSystemService<ConnectivityManager>()
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && cm != null) {
        @Suppress("DEPRECATION")
        val allNetworks = runCatching { cm.allNetworks }.getOrNull().orEmpty()
        for (net in allNetworks) {
            val caps = runCatching { cm.getNetworkCapabilities(net) }.getOrNull() ?: continue
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) continue
            val ssid = (caps.transportInfo as? WifiInfo)?.ssid.normalizeSsid()
            if (ssid != null) {
                return ssid
            }
        }
    }

    val wifiManager = applicationContext.getSystemService<WifiManager>() ?: return null
    @Suppress("DEPRECATION")
    val legacyInfo = runCatching { wifiManager.connectionInfo }.getOrNull()
    return legacyInfo?.ssid.normalizeSsid()
}
