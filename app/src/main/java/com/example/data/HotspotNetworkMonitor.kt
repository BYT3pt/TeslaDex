package com.example.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import com.example.model.HotspotNetworkInfo
import java.net.Inet4Address
import java.net.NetworkInterface
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Inspects active Android NetworkInterfaces to detect the Wi-Fi Hotspot (or local LAN) IPv4
 * address dynamically — prioritizing Samsung/Android soft-AP interfaces like swlan0, ap0, wlan1,
 * and standard Hotspot subnets (192.168.43.x / 192.168.x.x).
 */
class HotspotNetworkMonitor(context: Context) {

    private val connectivityManager =
        context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var pollingJob: Job? = null
    private var callbackRegistered = false

    private val _networkInfo = MutableStateFlow(HotspotNetworkInfo())
    val networkInfo: StateFlow<HotspotNetworkInfo> = _networkInfo.asStateFlow()

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = refresh()
        override fun onLost(network: Network) = refresh()
        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) = refresh()
        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) = refresh()
    }

    fun start() {
        if (!callbackRegistered) {
            try {
                val request = NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .build()
                connectivityManager.registerNetworkCallback(request, networkCallback)
                callbackRegistered = true
            } catch (_: Throwable) {
                // Fallback to polling alone if registration fails
            }
        }
        refresh()

        // Android does not always fire ConnectivityManager callbacks when enabling local SoftAP Hotspot,
        // so we also check NetworkInterfaces lightly every 3 seconds while the UI is active.
        pollingJob?.cancel()
        pollingJob = scope.launch {
            while (isActive) {
                delay(3000L)
                updateDetectedAddress()
            }
        }
    }

    fun stop() {
        pollingJob?.cancel()
        pollingJob = null
        if (callbackRegistered) {
            try {
                connectivityManager.unregisterNetworkCallback(networkCallback)
            } catch (_: Throwable) {
                // Ignore
            }
            callbackRegistered = false
        }
        scope.cancel()
    }

    fun refresh() {
        scope.launch {
            updateDetectedAddress()
        }
    }

    private fun updateDetectedAddress() {
        _networkInfo.value = detectBestLocalIpv4()
    }

    companion object {
        private data class Candidate(
            val ip: String,
            val interfaceName: String,
            val isHotspot: Boolean,
            val priority: Int
        )

        fun detectBestLocalIpv4(): HotspotNetworkInfo {
            val candidates = mutableListOf<Candidate>()
            try {
                val interfaces = NetworkInterface.getNetworkInterfaces() ?: return HotspotNetworkInfo()
                while (interfaces.hasMoreElements()) {
                    val nif = interfaces.nextElement()
                    if (!nif.isUp || nif.isLoopback || nif.isVirtual) continue

                    val name = nif.name.lowercase()
                    // Exclude cellular data, VPN tunnels, and dummy interfaces
                    if (name.startsWith("rmnet") ||
                        name.startsWith("ccmni") ||
                        name.startsWith("tun") ||
                        name.startsWith("ppp") ||
                        name.startsWith("dummy") ||
                        name.startsWith("lo")
                    ) {
                        continue
                    }

                    val addresses = nif.inetAddresses
                    while (addresses.hasMoreElements()) {
                        val addr = addresses.nextElement()
                        if (addr !is Inet4Address || addr.isLoopbackAddress || addr.isLinkLocalAddress) {
                            continue
                        }
                        val ip = addr.hostAddress ?: continue
                        if (!isPrivateIpv4(ip)) continue

                        val isExplicitHotspotIface = name.startsWith("swlan") ||
                            name.startsWith("ap") ||
                            name.startsWith("softap") ||
                            name == "wlan1" ||
                            name == "wlan2" ||
                            name.startsWith("rndis") ||
                            name.startsWith("tether")

                        val isClassicHotspotSubnet = ip == "192.168.43.1" ||
                            ip.startsWith("192.168.43.") ||
                            ip.startsWith("192.168.137.") ||
                            ip.endsWith(".1")

                        val priority = when {
                            isExplicitHotspotIface && isClassicHotspotSubnet -> 100
                            isExplicitHotspotIface -> 90
                            ip == "192.168.43.1" -> 85
                            name.startsWith("wlan") && ip.startsWith("192.168.") -> 75
                            name.startsWith("wlan") -> 65
                            ip.startsWith("192.168.") -> 55
                            else -> 40
                        }

                        candidates.add(
                            Candidate(
                                ip = ip,
                                interfaceName = nif.name,
                                isHotspot = isExplicitHotspotIface || ip == "192.168.43.1",
                                priority = priority
                            )
                        )
                    }
                }
            } catch (_: Throwable) {
                return HotspotNetworkInfo()
            }

            val best = candidates.maxByOrNull { it.priority } ?: return HotspotNetworkInfo()
            return HotspotNetworkInfo(
                ipv4Address = best.ip,
                interfaceName = best.interfaceName,
                isHotspotInterface = best.isHotspot
            )
        }

        private fun isPrivateIpv4(ip: String): Boolean {
            return ip.startsWith("192.168.") ||
                ip.startsWith("10.") ||
                (ip.startsWith("172.") && ip.split('.').getOrNull(1)?.toIntOrNull()?.let { it in 16..31 } == true)
        }
    }
}
