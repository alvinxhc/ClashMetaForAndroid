package com.github.kr328.clash

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.result.contract.ActivityResultContracts
import com.github.kr328.clash.common.util.*
import com.github.kr328.clash.design.NetworkSettingsDesign
import com.github.kr328.clash.design.R as DesignR
import com.github.kr328.clash.design.ui.ToastDuration
import com.github.kr328.clash.service.store.ServiceStore
import com.github.kr328.clash.service.util.sendWifiAutoChanged
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext

class NetworkSettingsActivity : BaseActivity<NetworkSettingsDesign>() {
    override suspend fun main() {
        val srvStore = ServiceStore(this)
        val design = NetworkSettingsDesign(
            this,
            uiStore,
            srvStore,
            clashRunning,
        )

        setContentDesign(design)
        design.updateBackgroundLocationSummary(hasBackgroundLocationPermission())

        while (isActive) {
            select<Unit> {
                events.onReceive {
                    when (it) {
                        Event.ActivityStart -> {
                            design.updateBackgroundLocationSummary(hasBackgroundLocationPermission())
                        }
                        Event.ClashStart, Event.ClashStop, Event.ServiceRecreated ->
                            recreate()
                        else -> Unit
                    }
                }
                design.requests.onReceive {
                    when (it) {
                        NetworkSettingsDesign.Request.StartAccessControlList ->
                            startActivity(AccessControlActivity::class.intent)
                        NetworkSettingsDesign.Request.WifiAutoPauseToggled -> {
                            val enabled = withContext(Dispatchers.IO) { srvStore.wifiAutoPause }
                            if (enabled) {
                                ensureForegroundLocationPermission(design)
                                sendWifiAutoChanged()
                            }
                        }
                        NetworkSettingsDesign.Request.AddCurrentSsid -> {
                            handleAddCurrentSsid(design, srvStore)
                        }
                        NetworkSettingsDesign.Request.GrantBackgroundLocation -> {
                            handleGrantBackgroundLocation(design)
                        }
                    }
                }
            }
        }
    }

    private suspend fun ensureForegroundLocationPermission(design: NetworkSettingsDesign): Boolean {
        if (hasFineLocationPermission()) {
            if (!isLocationServiceEnabled()) {
                design.showToast(DesignR.string.wifi_location_service_disabled, ToastDuration.Long) {
                    setAction(DesignR.string.settings) {
                        runCatching {
                            startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
                        }
                    }
                }
            }
            return true
        }

        val granted = runCatching {
            startActivityForResult(
                ActivityResultContracts.RequestMultiplePermissions(),
                arrayOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION
                )
            )[Manifest.permission.ACCESS_FINE_LOCATION] == true
        }.getOrDefault(false)

        if (!granted) {
            design.showToast(DesignR.string.wifi_location_permission_denied, ToastDuration.Long) {
                setAction(DesignR.string.settings) {
                    openAppDetailsSettings()
                }
            }
            return false
        }

        if (!isLocationServiceEnabled()) {
            design.showToast(DesignR.string.wifi_location_service_disabled, ToastDuration.Long) {
                setAction(DesignR.string.settings) {
                    runCatching {
                        startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
                    }
                }
            }
        }

        return true
    }

    private suspend fun handleAddCurrentSsid(
        design: NetworkSettingsDesign,
        srvStore: ServiceStore
    ) {
        if (!ensureForegroundLocationPermission(design)) {
            return
        }

        val ssid = withContext(Dispatchers.IO) {
            resolveWifiSsid()
        }

        if (ssid == null) {
            val msgRes = if (!isLocationServiceEnabled()) {
                DesignR.string.wifi_location_service_disabled
            } else {
                DesignR.string.wifi_current_ssid_unavailable
            }
            design.showToast(msgRes, ToastDuration.Long)
            return
        }

        val added = withContext(Dispatchers.IO) {
            val current = srvStore.wifiPauseSsids
            if (ssid in current) {
                false
            } else {
                srvStore.wifiPauseSsids = current + ssid
                true
            }
        }

        if (added) {
            design.refreshSsidList()
            sendWifiAutoChanged()
            design.showToast(
                getString(DesignR.string.format_wifi_ssid_added, ssid),
                ToastDuration.Short
            )
        } else {
            design.showToast(
                getString(DesignR.string.format_wifi_ssid_exists, ssid),
                ToastDuration.Short
            )
        }
    }

    private suspend fun handleGrantBackgroundLocation(design: NetworkSettingsDesign) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return

        if (hasBackgroundLocationPermission()) {
            design.updateBackgroundLocationSummary(true)
            design.showToast(DesignR.string.wifi_background_location_granted, ToastDuration.Short)
            return
        }

        if (!ensureForegroundLocationPermission(design)) {
            return
        }

        val granted = runCatching {
            startActivityForResult(
                ActivityResultContracts.RequestPermission(),
                Manifest.permission.ACCESS_BACKGROUND_LOCATION
            )
        }.getOrDefault(false)

        design.updateBackgroundLocationSummary(hasBackgroundLocationPermission())

        if (granted || hasBackgroundLocationPermission()) {
            sendWifiAutoChanged()
            design.showToast(DesignR.string.wifi_background_location_granted, ToastDuration.Short)
        } else {
            design.showToast(DesignR.string.wifi_background_location_denied, ToastDuration.Long) {
                setAction(DesignR.string.settings) {
                    openAppDetailsSettings()
                }
            }
        }
    }

    private fun openAppDetailsSettings() {
        runCatching {
            startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.fromParts("package", packageName, null)
                }
            )
        }
    }
}
