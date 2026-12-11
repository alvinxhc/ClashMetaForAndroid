package com.github.kr328.clash.design

import android.content.Context
import android.os.Build
import android.view.View
import com.github.kr328.clash.common.util.normalizeSsid
import com.github.kr328.clash.design.databinding.DesignSettingsCommonBinding
import com.github.kr328.clash.design.preference.*
import com.github.kr328.clash.design.store.UiStore
import com.github.kr328.clash.design.ui.ToastDuration
import com.github.kr328.clash.design.util.applyFrom
import com.github.kr328.clash.design.util.bindAppBarElevation
import com.github.kr328.clash.design.util.layoutInflater
import com.github.kr328.clash.design.util.root
import com.github.kr328.clash.service.model.AccessControlMode
import com.github.kr328.clash.service.store.ServiceStore
import com.github.kr328.clash.service.util.sendWifiAutoChanged
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class NetworkSettingsDesign(
    context: Context,
    uiStore: UiStore,
    private val srvStore: ServiceStore,
    running: Boolean,
) : Design<NetworkSettingsDesign.Request>(context) {
    enum class Request {
        StartAccessControlList,
        WifiAutoPauseToggled,
        AddCurrentSsid,
        GrantBackgroundLocation,
    }

    private var pauseSsidsHolder: List<String>?
        get() = srvStore.wifiPauseSsids.sorted()
        set(value) {
            srvStore.wifiPauseSsids = value
                ?.mapNotNull { it.normalizeSsid() }
                ?.toSet()
                ?: emptySet()
            context.sendWifiAutoChanged()
        }

    private lateinit var ssidListPref: EditableTextListPreference<String>
    private var bgLocationPref: ClickablePreference? = null

    private val binding = DesignSettingsCommonBinding
        .inflate(context.layoutInflater, context.root, false)

    override val root: View
        get() = binding.root

    suspend fun refreshSsidList() {
        val sorted = withContext(Dispatchers.IO) {
            srvStore.wifiPauseSsids.sorted()
        }
        withContext(Dispatchers.Main) {
            ssidListPref.list = sorted
        }
    }

    suspend fun updateBackgroundLocationSummary(granted: Boolean) {
        withContext(Dispatchers.Main) {
            bgLocationPref?.summary = context.getString(
                if (granted) R.string.wifi_background_location_granted
                else R.string.wifi_background_location_summary
            )
        }
    }

    init {
        binding.surface = surface

        binding.activityBarLayout.applyFrom(context)

        binding.scrollRoot.bindAppBarElevation(binding.activityBarLayout)

        val screen = preferenceScreen(context) {
            val vpnDependencies: MutableList<Preference> = mutableListOf()

            val vpn = switch(
                value = uiStore::enableVpn,
                icon = R.drawable.ic_baseline_vpn_lock,
                title = R.string.route_system_traffic,
                summary = R.string.routing_via_vpn_service
            ) {
                listener = OnChangedListener {
                    vpnDependencies.forEach {
                        it.enabled = uiStore.enableVpn
                    }
                }
            }

            category(R.string.vpn_service_options)

            switch(
                value = srvStore::bypassPrivateNetwork,
                title = R.string.bypass_private_network,
                summary = R.string.bypass_private_network_summary,
                configure = vpnDependencies::add,
            )

            switch(
                value = srvStore::dnsHijacking,
                title = R.string.dns_hijacking,
                summary = R.string.dns_hijacking_summary,
                configure = vpnDependencies::add,
            )

            switch(
                value = srvStore::allowBypass,
                title = R.string.allow_bypass,
                summary = R.string.allow_bypass_summary,
                configure = vpnDependencies::add,
            )

            switch(
                value = srvStore::allowIpv6,
                title = R.string.allow_ipv6,
                summary = R.string.allow_ipv6_summary,
                configure = vpnDependencies::add,
            )

            if (Build.VERSION.SDK_INT >= 29) {
                switch(
                    value = srvStore::systemProxy,
                    title = R.string.system_proxy,
                    summary = R.string.system_proxy_summary,
                    configure = vpnDependencies::add,
                )
            }

            selectableList(
                value = srvStore::tunStackMode,
                values = arrayOf(
                    "system",
                    "gvisor",
                    "mixed",
                    "mips"
                ),
                valuesText = arrayOf(
                    R.string.tun_stack_system,
                    R.string.tun_stack_gvisor,
                    R.string.tun_stack_mixed,
                    R.string.tun_stack_mips
                ),
                title = R.string.tun_stack_mode,
                configure = vpnDependencies::add,
            )

            selectableList(
                value = srvStore::accessControlMode,
                values = AccessControlMode.values(),
                valuesText = arrayOf(
                    R.string.allow_all_apps,
                    R.string.allow_selected_apps,
                    R.string.deny_selected_apps
                ),
                title = R.string.access_control_mode,
                configure = vpnDependencies::add,
            )

            clickable(
                title = R.string.access_control_packages,
                summary = R.string.access_control_packages_summary,
            ) {
                clicked {
                    requests.trySend(Request.StartAccessControlList)
                }
            }

            category(R.string.wifi_auto_pause_category)

            val wifiDependencies: MutableList<Preference> = mutableListOf()

            val wifiSwitch = switch(
                value = srvStore::wifiAutoPause,
                title = R.string.wifi_auto_pause,
                summary = R.string.wifi_auto_pause_summary,
            ) {
                listener = OnChangedListener {
                    val enabled = srvStore.wifiAutoPause
                    wifiDependencies.forEach {
                        it.enabled = enabled
                    }
                    context.sendWifiAutoChanged()
                    requests.trySend(Request.WifiAutoPauseToggled)
                }
            }

            ssidListPref = editableTextList(
                value = ::pauseSsidsHolder,
                adapter = TextAdapter.String,
                title = R.string.wifi_pause_ssids,
                placeholder = R.string.empty,
                configure = wifiDependencies::add,
            )

            clickable(
                title = R.string.wifi_add_current_ssid,
                summary = R.string.wifi_add_current_ssid_summary,
                configure = wifiDependencies::add,
            ) {
                clicked {
                    requests.trySend(Request.AddCurrentSsid)
                }
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                bgLocationPref = clickable(
                    title = R.string.wifi_background_location,
                    summary = R.string.wifi_background_location_summary,
                    configure = wifiDependencies::add,
                ) {
                    clicked {
                        requests.trySend(Request.GrantBackgroundLocation)
                    }
                }
            }

            tips(R.string.tips_wifi_auto_pause)

            launch(Dispatchers.Main) {
                val enabled = withContext(Dispatchers.IO) { srvStore.wifiAutoPause }
                wifiDependencies.forEach {
                    it.enabled = enabled
                }
            }

            if (running) {
                vpn.enabled = false

                vpnDependencies.forEach {
                    it.enabled = false
                }
            } else {
                vpn.listener?.onChanged()
            }
        }

        binding.content.addView(screen.root)

        if (running) {
            launch {
                showToast(R.string.options_unavailable, ToastDuration.Short)
            }
        }
    }
}
