package com.astron.app.transport.aware

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.aware.AttachCallback
import android.net.wifi.aware.DiscoverySessionCallback
import android.net.wifi.aware.PeerHandle
import android.net.wifi.aware.PublishConfig
import android.net.wifi.aware.PublishDiscoverySession
import android.net.wifi.aware.SubscribeConfig
import android.net.wifi.aware.SubscribeDiscoverySession
import android.net.wifi.aware.WifiAwareManager
import android.net.wifi.aware.WifiAwareNetworkInfo
import android.net.wifi.aware.WifiAwareNetworkSpecifier
import android.net.wifi.aware.WifiAwareSession
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import com.astron.app.core.model.PeerDevice
import com.astron.app.core.model.TransportType
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Wi-Fi Aware (Neighbor Awareness Networking / NAN) Transport for Astron.
 * Enables zero-router, zero-AP peer-to-peer discovery and direct data path links
 * between nearby devices with low latency and high bandwidth.
 */
@Singleton
class WifiAwareTransport @Inject constructor(
    @param:ApplicationContext private val context: Context
) {
    companion object {
        private const val TAG = "WifiAwareTransport"
        const val AWARE_SERVICE_NAME = "com.astron.transfer"
        private const val DEFAULT_NAN_PORT = 52737
    }

    private var wifiAwareSession: WifiAwareSession? = null
    private var publishSession: PublishDiscoverySession? = null
    private var subscribeSession: SubscribeDiscoverySession? = null
    private var publishPort: Int = DEFAULT_NAN_PORT
    private val peerHandles = ConcurrentHashMap<String, PeerHandle>()
    private var activeDataPathCallback: ConnectivityManager.NetworkCallback? = null

    private val connectivityManager: ConnectivityManager? by lazy {
        context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
    }

    private val _isSessionActive = MutableStateFlow(false)
    val isSessionActive: StateFlow<Boolean> = _isSessionActive.asStateFlow()

    private val _discoveredPeers = MutableStateFlow<List<PeerDevice>>(emptyList())
    val discoveredPeers: StateFlow<List<PeerDevice>> = _discoveredPeers.asStateFlow()

    fun isSupported(): Boolean {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                context.packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_AWARE)
    }

    fun isAvailable(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || !isSupported()) return false
        val awareManager = context.getSystemService(Context.WIFI_AWARE_SERVICE) as? WifiAwareManager
        return awareManager?.isAvailable == true
    }

    fun hasRequiredPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.NEARBY_WIFI_DEVICES) == PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        }
    }

    /**
     * Initializes and attaches to the Wi-Fi Aware hardware subsystem.
     */
    fun attach(onAttached: () -> Unit = {}, onError: (String) -> Unit = {}) {
        if (!isAvailable()) {
            onError("Wi-Fi Aware not available on this device")
            return
        }
        if (!hasRequiredPermission()) {
            onError("Nearby / Location permission not granted for Wi-Fi Aware")
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val awareManager = context.getSystemService(Context.WIFI_AWARE_SERVICE) as? WifiAwareManager
                ?: run {
                    onError("Failed to obtain WifiAwareManager")
                    return
                }

            try {
                awareManager.attach(object : AttachCallback() {
                    override fun onAttached(session: WifiAwareSession) {
                        Log.d(TAG, "Wi-Fi Aware attached successfully")
                        wifiAwareSession = session
                        _isSessionActive.value = true
                        try {
                            onAttached()
                        } catch (se: SecurityException) {
                            Log.w(TAG, "SecurityException inside Wi-Fi Aware onAttached callback", se)
                            onError("Wi-Fi Aware permission denied")
                        }
                    }

                    override fun onAttachFailed() {
                        Log.e(TAG, "Wi-Fi Aware attach failed")
                        _isSessionActive.value = false
                        onError("Wi-Fi Aware attach failed")
                    }
                }, null)
            } catch (e: SecurityException) {
                Log.w(TAG, "SecurityException attaching to Wi-Fi Aware", e)
                onError("Wi-Fi Aware permission denied")
            } catch (e: Exception) {
                Log.e(TAG, "Exception attaching to Wi-Fi Aware", e)
                onError(e.message ?: "Attach exception")
            }
        }
    }

    /**
     * Publishes Astron service for nearby peers to discover and negotiates NAN data-path on request.
     */
    fun startAdvertising(deviceName: String, serverPort: Int = DEFAULT_NAN_PORT) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        if (!hasRequiredPermission()) {
            Log.w(TAG, "Skipping Wi-Fi Aware publish: missing Nearby/Location permission")
            return
        }
        val session = wifiAwareSession ?: return
        publishPort = serverPort

        val config = PublishConfig.Builder()
            .setServiceName(AWARE_SERVICE_NAME)
            .setServiceSpecificInfo(deviceName.take(40).toByteArray(Charsets.UTF_8))
            .build()

        try {
            session.publish(config, object : DiscoverySessionCallback() {
                override fun onPublishStarted(session: PublishDiscoverySession) {
                    Log.d(TAG, "Wi-Fi Aware publish started: $deviceName")
                    publishSession = session
                }

                override fun onMessageReceived(peerHandle: PeerHandle, message: ByteArray) {
                    val msg = String(message, Charsets.UTF_8)
                    Log.d(TAG, "Wi-Fi Aware message received from peer: $msg")
                    if (msg.startsWith("ASTRON_NAN:") && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        val pub = publishSession ?: return
                        openResponderDataPath(pub, peerHandle, publishPort)
                    }
                }
            }, null)
        } catch (se: SecurityException) {
            Log.w(TAG, "SecurityException starting Wi-Fi Aware publish", se)
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to start Wi-Fi Aware publish", t)
        }
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.Q)
    private fun openResponderDataPath(
        session: PublishDiscoverySession,
        peerHandle: PeerHandle,
        port: Int
    ) {
        try {
            val specifier = WifiAwareNetworkSpecifier.Builder(session, peerHandle)
                .setPort(port)
                .build()
            val request = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI_AWARE)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .setNetworkSpecifier(specifier)
                .build()
            releaseDataPath()
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    connectivityManager?.bindProcessToNetwork(network)
                    runCatching {
                        session.sendMessage(peerHandle, 2, "ASTRON_NAN_READY:$port".toByteArray(Charsets.UTF_8))
                    }
                }
            }
            activeDataPathCallback = cb
            connectivityManager?.requestNetwork(request, cb, 15_000)
        } catch (t: Throwable) {
            Log.w(TAG, "Failed opening Wi-Fi Aware responder data-path", t)
        }
    }

    /**
     * Negotiates an IPv6 Neighbor Awareness Networking (NAN) data-path socket endpoint for [peerId].
     * Returns `null` if Wi-Fi Aware data-path cannot be negotiated (API < 29 or peer unresponsive).
     */
    suspend fun establishDataPath(
        peerId: String,
        requestedPort: Int = DEFAULT_NAN_PORT,
        timeoutMs: Long = 12_000L
    ): Pair<String, Int>? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        val sub = subscribeSession ?: return null
        val peerHandle = peerHandles[peerId] ?: return null

        return try {
            val ready = CompletableDeferred<Pair<String, Int>?>()
            val specifier = WifiAwareNetworkSpecifier.Builder(sub, peerHandle).build()
            val request = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI_AWARE)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .setNetworkSpecifier(specifier)
                .build()

            releaseDataPath()
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                    val info = caps.transportInfo as? WifiAwareNetworkInfo ?: return
                    val ipv6Host = info.peerIpv6Addr?.hostAddress ?: return
                    val resolvedPort = if (info.port > 0) info.port else requestedPort
                    connectivityManager?.bindProcessToNetwork(network)
                    ready.complete(ipv6Host to resolvedPort)
                }

                override fun onUnavailable() {
                    ready.complete(null)
                }
            }
            activeDataPathCallback = cb
            connectivityManager?.requestNetwork(request, cb, timeoutMs.toInt().coerceAtLeast(5_000))
            sub.sendMessage(peerHandle, 1, "ASTRON_NAN:$requestedPort".toByteArray(Charsets.UTF_8))

            val resolved = withTimeoutOrNull(timeoutMs) { ready.await() }
            if (resolved == null) {
                releaseDataPath()
            }
            resolved
        } catch (t: Throwable) {
            Log.e(TAG, "Wi-Fi Aware data-path setup failed", t)
            releaseDataPath()
            null
        }
    }

    fun releaseDataPath() {
        try {
            activeDataPathCallback?.let { connectivityManager?.unregisterNetworkCallback(it) }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                connectivityManager?.bindProcessToNetwork(null)
            }
        } catch (_: Throwable) {}
        activeDataPathCallback = null
    }

    /**
     * Subscribes to Astron service to discover nearby publishing peers.
     */
    fun startDiscovery() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        if (!hasRequiredPermission()) {
            Log.w(TAG, "Skipping Wi-Fi Aware subscribe: missing Nearby/Location permission")
            return
        }
        val session = wifiAwareSession ?: return

        val config = SubscribeConfig.Builder()
            .setServiceName(AWARE_SERVICE_NAME)
            .build()

        try {
            session.subscribe(config, object : DiscoverySessionCallback() {
                override fun onSubscribeStarted(session: SubscribeDiscoverySession) {
                    Log.d(TAG, "Wi-Fi Aware subscribe started")
                    subscribeSession = session
                }

                override fun onServiceDiscovered(
                    peerHandle: PeerHandle,
                    serviceSpecificInfo: ByteArray,
                    matchFilter: List<ByteArray>
                ) {
                    val peerName = if (serviceSpecificInfo.isNotEmpty()) {
                        String(serviceSpecificInfo, Charsets.UTF_8)
                    } else "Wi-Fi Aware Peer"

                    val peerId = "aware_${peerHandle.hashCode()}"
                    peerHandles[peerId] = peerHandle
                    Log.d(TAG, "Wi-Fi Aware peer discovered: $peerName (handle: $peerHandle)")
                    val peer = PeerDevice(
                        id = peerId,
                        name = peerName,
                        hostAddress = "",
                        port = DEFAULT_NAN_PORT,
                        transportType = TransportType.WIFI_AWARE
                    )

                    val current = _discoveredPeers.value.toMutableList()
                    if (current.none { it.id == peer.id }) {
                        current.add(peer)
                        _discoveredPeers.value = current
                    }
                }
            }, null)
        } catch (se: SecurityException) {
            Log.w(TAG, "SecurityException starting Wi-Fi Aware subscribe", se)
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to start Wi-Fi Aware subscribe", t)
        }
    }

    /**
     * Shuts down all active discovery, publish, and aware sessions.
     */
    fun stop() {
        try {
            releaseDataPath()
            peerHandles.clear()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                publishSession?.close()
                subscribeSession?.close()
                wifiAwareSession?.close()
            }
            publishSession = null
            subscribeSession = null
            wifiAwareSession = null
            _isSessionActive.value = false
            _discoveredPeers.value = emptyList()
            Log.d(TAG, "Wi-Fi Aware stopped cleanly")
        } catch (e: Exception) {
            Log.w(TAG, "Error closing Wi-Fi Aware session", e)
        }
    }
}
