package com.example.carplaybridge

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.MacAddress
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiNetworkSpecifier
import android.os.PatternMatcher
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.Closeable
import java.io.IOException
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import javax.net.SocketFactory

data class BoundHeadUnitNetwork(
    val network: Network?,
    val socketFactory: SocketFactory,
    val gatewayIp: String,
    val localIp: String?,
    val interfaceName: String?
)

class HeadUnitWifiBinder(
    private val context: Context
) : Closeable {

    companion object {
        private const val LOG_TAG = "WiFi"
        const val DEFAULT_GATEWAY_IP = "192.168.43.1"
        const val SOFTAP_SUBNET_PREFIX = "192.168.43."
        const val CARPLAY_SSID_PREFIX = "carplaywifi_"

        fun createLoopbackNetwork(): BoundHeadUnitNetwork = BoundHeadUnitNetwork(
            network = null,
            socketFactory = SocketFactory.getDefault(),
            gatewayIp = "127.0.0.1",
            localIp = "127.0.0.1",
            interfaceName = "lo"
        )
    }

    private val connectivityManager: ConnectivityManager =
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    private var activeCallback: ConnectivityManager.NetworkCallback? = null

    @Volatile
    var activeNetwork: Network? = null
        private set

    /**
     * Checks if Android is already associated with the 7090P SoftAP (192.168.43.0/24 on TRANSPORT_WIFI)
     * so we can bind sockets directly to that Network without triggering a WifiNetworkSpecifier prompt
     * or leaking packets onto cellular (ccmni0).
     */
    @Suppress("DEPRECATION")
    fun findExistingSoftApNetwork(): BoundHeadUnitNetwork? {
        val networks = runCatching { connectivityManager.allNetworks }.getOrNull().orEmpty()
        for (net in networks) {
            val caps = connectivityManager.getNetworkCapabilities(net) ?: continue
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) continue
            val linkProps = connectivityManager.getLinkProperties(net) ?: continue

            val ipv4Addrs = linkProps.linkAddresses
                .map { it.address }
                .filterIsInstance<Inet4Address>()
                .mapNotNull { it.hostAddress }

            val gateways = linkProps.routes
                .mapNotNull { it.gateway }
                .filterIsInstance<Inet4Address>()
                .filter { !it.isAnyLocalAddress }
                .mapNotNull { it.hostAddress }

            val localIp = ipv4Addrs.firstOrNull { it.startsWith(SOFTAP_SUBNET_PREFIX) }
            val gatewayIp = gateways.firstOrNull { it.startsWith(SOFTAP_SUBNET_PREFIX) }
                ?: if (localIp != null) DEFAULT_GATEWAY_IP else null

            if (localIp != null || gatewayIp != null) {
                activeNetwork = net
                val resolvedGateway = gatewayIp ?: DEFAULT_GATEWAY_IP
                BridgeLog.i(
                    LOG_TAG,
                    "Reusing already-connected SoftAP Wi-Fi network: netId=$net iface=${linkProps.interfaceName} localIp=$localIp gateway=$resolvedGateway (cellular preserved)"
                )
                return BoundHeadUnitNetwork(
                    network = net,
                    socketFactory = net.socketFactory,
                    gatewayIp = resolvedGateway,
                    localIp = localIp,
                    interfaceName = linkProps.interfaceName
                )
            }
        }
        return null
    }

    /**
     * Binds to an already-connected 7090P SoftAP Wi-Fi network if present, otherwise requests
     * a local-only Wi-Fi connection using WifiNetworkSpecifier.
     * Crucially, this does NOT bind the whole process to Wi-Fi, so cellular mobile data remains
     * active while all sockets created via [BoundHeadUnitNetwork.socketFactory] route strictly
     * over the head unit Wi-Fi interface.
     */
    suspend fun bindToHeadUnitWifi(
        ssid: String?,
        passphrase: String?,
        bssid: String? = null,
        timeoutMs: Long = 30_000L
    ): BoundHeadUnitNetwork = withContext(Dispatchers.IO) {
        release()

        findExistingSoftApNetwork()?.let { existing ->
            return@withContext existing
        }

        val specifierBuilder = WifiNetworkSpecifier.Builder()
        if (!ssid.isNullOrBlank()) {
            specifierBuilder.setSsid(ssid)
            BridgeLog.i(LOG_TAG, "Building WifiNetworkSpecifier for exact SSID='$ssid'")
        } else {
            specifierBuilder.setSsidPattern(
                PatternMatcher(CARPLAY_SSID_PREFIX, PatternMatcher.PATTERN_PREFIX)
            )
            BridgeLog.i(LOG_TAG, "Building WifiNetworkSpecifier for prefix '$CARPLAY_SSID_PREFIX*'")
        }

        if (!passphrase.isNullOrBlank()) {
            specifierBuilder.setWpa2Passphrase(passphrase)
            BridgeLog.i(LOG_TAG, "WPA2-PSK passphrase attached (length=${passphrase.length})")
        } else {
            BridgeLog.i(LOG_TAG, "No WPA2 passphrase supplied (open/cached network match)")
        }

        if (!bssid.isNullOrBlank() && !ssid.isNullOrBlank()) {
            runCatching {
                specifierBuilder.setBssid(MacAddress.fromString(bssid))
                BridgeLog.i(LOG_TAG, "Matching BSSID=$bssid alongside exact SSID")
            }.onFailure {
                BridgeLog.w(LOG_TAG, "Invalid BSSID '$bssid' ignored: ${it.message}")
            }
        } else if (!bssid.isNullOrBlank()) {
            BridgeLog.d(LOG_TAG, "Skipping BSSID pin ($bssid) while using prefix SSID match for Android 16 resilience")
        }

        val networkRequest = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(specifierBuilder.build())
            .build()

        val availableDeferred = CompletableDeferred<Network>()
        var latestLinkProps: LinkProperties? = null

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                activeNetwork = network
                latestLinkProps = connectivityManager.getLinkProperties(network)
                BridgeLog.i(
                    LOG_TAG,
                    "SoftAP network available: netId=$network iface=${latestLinkProps?.interfaceName}"
                )
                if (!availableDeferred.isCompleted) {
                    availableDeferred.complete(network)
                }
            }

            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                latestLinkProps = linkProperties
                val addrs = linkProperties.linkAddresses.joinToString { it.address.hostAddress ?: "?" }
                val routes = linkProperties.routes.mapNotNull { it.gateway?.hostAddress }.distinct().joinToString()
                BridgeLog.d(
                    LOG_TAG,
                    "LinkProperties iface=${linkProperties.interfaceName} addrs=[$addrs] gateways=[$routes]"
                )
            }

            override fun onUnavailable() {
                BridgeLog.w(LOG_TAG, "WifiNetworkSpecifier request unavailable (rejected or SoftAP not found)")
                if (!availableDeferred.isCompleted) {
                    availableDeferred.completeExceptionally(
                        IOException("Head unit Wi-Fi network unavailable or user dismissed specifier prompt")
                    )
                }
            }

            override fun onLost(network: Network) {
                BridgeLog.w(LOG_TAG, "Head unit Wi-Fi network lost: $network")
                if (activeNetwork == network) {
                    activeNetwork = null
                }
            }
        }

        activeCallback = callback
        BridgeLog.i(LOG_TAG, "Requesting SoftAP network via ConnectivityManager (timeout=${timeoutMs}ms)...")
        connectivityManager.requestNetwork(networkRequest, callback, timeoutMs.toInt())

        val boundNetwork = withTimeoutOrNull(timeoutMs + 1_500L) {
            availableDeferred.await()
        } ?: run {
            release()
            throw IOException("Timed out waiting for head unit Wi-Fi SoftAP connection")
        }

        val linkProps = latestLinkProps ?: connectivityManager.getLinkProperties(boundNetwork)
        val localIp = linkProps?.linkAddresses
            ?.map { it.address }
            ?.firstOrNull { it is Inet4Address }
            ?.hostAddress
        val gatewayIp = linkProps?.routes
            ?.mapNotNull { it.gateway }
            ?.firstOrNull { it is Inet4Address && !it.isAnyLocalAddress }
            ?.hostAddress
            ?: DEFAULT_GATEWAY_IP

        BridgeLog.i(
            LOG_TAG,
            "Bound to SoftAP: iface=${linkProps?.interfaceName ?: "wlan"} localIp=$localIp gateway=$gatewayIp (cellular preserved)"
        )

        BoundHeadUnitNetwork(
            network = boundNetwork,
            socketFactory = boundNetwork.socketFactory,
            gatewayIp = gatewayIp,
            localIp = localIp,
            interfaceName = linkProps?.interfaceName
        )
    }

    fun bindDatagramSocket(socket: DatagramSocket) {
        val net = activeNetwork ?: throw IOException("No bound head unit Wi-Fi network")
        net.bindSocket(socket)
    }

    fun resolveHost(host: String): InetAddress {
        val net = activeNetwork ?: return InetAddress.getByName(host)
        return net.getByName(host)
    }

    fun release() {
        activeCallback?.let { cb ->
            runCatching { connectivityManager.unregisterNetworkCallback(cb) }
                .onFailure { BridgeLog.w(LOG_TAG, "Failed to unregister Wi-Fi callback: ${it.message}") }
        }
        activeCallback = null
        activeNetwork = null
        BridgeLog.i(LOG_TAG, "Released head unit Wi-Fi network callback")
    }

    override fun close() {
        release()
    }
}
