package com.astron.app.transport.p2p

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pDeviceList
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import com.astron.app.core.model.PeerDevice
import com.astron.app.core.model.TransportType
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

sealed class WifiDirectState {
    data object Idle : WifiDirectState()
    data object Discovering : WifiDirectState()
    data class GroupCreated(val groupName: String, val passphrase: String, val goIpAddress: String) : WifiDirectState()
    data class Connected(val isGroupOwner: Boolean, val groupOwnerIp: String) : WifiDirectState()
    data class Error(val message: String) : WifiDirectState()
}

/**
 * Native Android Wi-Fi Direct (P2P) Manager.
 * Enables zero-router, autonomous device-to-device high-speed wireless linking.
 */
class WifiDirectManager(private val context: Context) {

    companion object {
        const val TAG = "WifiDirectManager"
        const val DEFAULT_GO_IP = "192.168.49.1"
    }

    private val p2pManager: WifiP2pManager? by lazy {
        context.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
    }

    private var channel: WifiP2pManager.Channel? = null
    private var isReceiverRegistered = false

    private val _state = MutableStateFlow<WifiDirectState>(WifiDirectState.Idle)
    val state: StateFlow<WifiDirectState> = _state.asStateFlow()

    private val _discoveredDevices = MutableStateFlow<List<WifiP2pDevice>>(emptyList())
    val discoveredDevices: StateFlow<List<WifiP2pDevice>> = _discoveredDevices.asStateFlow()

    private val p2pReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, intent: Intent?) {
            when (intent?.action) {
                WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION -> {
                    val state = intent.getIntExtra(WifiP2pManager.EXTRA_WIFI_STATE, -1)
                    if (state != WifiP2pManager.WIFI_P2P_STATE_ENABLED) {
                        Log.w(TAG, "Wi-Fi Direct is disabled on device")
                    }
                }
                WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION -> {
                    requestPeers()
                }
                WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> {
                    val p2pInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        intent.getParcelableExtra(WifiP2pManager.EXTRA_WIFI_P2P_INFO, WifiP2pInfo::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        intent.getParcelableExtra(WifiP2pManager.EXTRA_WIFI_P2P_INFO)
                    }
                    if (p2pInfo?.groupFormed == true) {
                        val goIp = p2pInfo.groupOwnerAddress?.hostAddress ?: DEFAULT_GO_IP
                        _state.value = WifiDirectState.Connected(
                            isGroupOwner = p2pInfo.isGroupOwner,
                            groupOwnerIp = goIp
                        )
                    } else {
                        requestConnectionInfo()
                    }
                }
            }
        }
    }

    fun initialize() {
        if (channel != null) return
        try {
            channel = p2pManager?.initialize(context, Looper.getMainLooper(), null)
            registerReceiver()
            Log.d(TAG, "Wi-Fi Direct initialized successfully")
        } catch (t: Throwable) {
            Log.e(TAG, "Failed initializing Wi-Fi Direct", t)
        }
    }

    private fun registerReceiver() {
        if (isReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
        }
        try {
            ContextCompat.registerReceiver(
                context,
                p2pReceiver,
                filter,
                ContextCompat.RECEIVER_EXPORTED
            )
            isReceiverRegistered = true
        } catch (t: Throwable) {
            Log.w(TAG, "Could not register P2P receiver: ${t.message}")
        }
    }

    fun hasRequiredPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.NEARBY_WIFI_DEVICES) == PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        }
    }

    fun startDiscovery(onSuccess: () -> Unit = {}, onError: (String) -> Unit = {}) {
        if (!hasRequiredPermission()) {
            onError("Nearby Wi-Fi / Location permission not granted")
            return
        }
        initialize()
        val ch = channel ?: run {
            onError("Channel not initialized")
            return
        }

        try {
            p2pManager?.discoverPeers(ch, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    _state.value = WifiDirectState.Discovering
                    onSuccess()
                }

                override fun onFailure(reason: Int) {
                    val err = "Peer discovery failed with code: $reason"
                    _state.value = WifiDirectState.Error(err)
                    onError(err)
                }
            })
        } catch (se: SecurityException) {
            onError("Discovery permission denied: ${se.message}")
        } catch (t: Throwable) {
            onError("Discovery exception: ${t.message}")
        }
    }

    fun createAutonomousGroup(onCreated: (WifiDirectState.GroupCreated) -> Unit = {}, onError: (String) -> Unit = {}) {
        if (!hasRequiredPermission()) {
            onError("Nearby Wi-Fi / Location permission not granted")
            return
        }
        initialize()
        val ch = channel ?: run {
            onError("Channel not initialized")
            return
        }

        try {
            p2pManager?.createGroup(ch, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    requestGroupInfo(onCreated, onError)
                }

                override fun onFailure(reason: Int) {
                    val err = "Group creation failed with code: $reason"
                    _state.value = WifiDirectState.Error(err)
                    onError(err)
                }
            })
        } catch (se: SecurityException) {
            onError("Group creation permission denied: ${se.message}")
        } catch (t: Throwable) {
            onError("Group creation exception: ${t.message}")
        }
    }

    private fun requestGroupInfo(onCreated: (WifiDirectState.GroupCreated) -> Unit, onError: (String) -> Unit) {
        val ch = channel ?: return
        if (!hasRequiredPermission()) {
            onError("Nearby Wi-Fi / Location permission not granted")
            return
        }
        try {
            p2pManager?.requestGroupInfo(ch) { group: WifiP2pGroup? ->
                if (group != null) {
                    val networkName = group.networkName ?: "DIRECT-Astron"
                    val passphrase = group.passphrase ?: ""
                    val createdState = WifiDirectState.GroupCreated(
                        groupName = networkName,
                        passphrase = passphrase,
                        goIpAddress = DEFAULT_GO_IP
                    )
                    _state.value = createdState
                    onCreated(createdState)
                } else {
                    onError("Group information unavailable")
                }
            }
        } catch (se: SecurityException) {
            onError("Group info permission denied: ${se.message}")
        } catch (t: Throwable) {
            onError("Group info exception: ${t.message}")
        }
    }

    private fun requestPeers() {
        val ch = channel ?: return
        if (!hasRequiredPermission()) return
        try {
            p2pManager?.requestPeers(ch) { peers: WifiP2pDeviceList? ->
                _discoveredDevices.value = peers?.deviceList?.toList() ?: emptyList()
            }
        } catch (_: SecurityException) {
        } catch (_: Throwable) {}
    }

    private fun requestConnectionInfo() {
        val ch = channel ?: return
        try {
            p2pManager?.requestConnectionInfo(ch) { info: WifiP2pInfo? ->
                if (info != null && info.groupFormed) {
                    val goIp = info.groupOwnerAddress?.hostAddress ?: DEFAULT_GO_IP
                    _state.value = WifiDirectState.Connected(
                        isGroupOwner = info.isGroupOwner,
                        groupOwnerIp = goIp
                    )
                }
            }
        } catch (_: Throwable) {}
    }

    fun connect(deviceAddress: String, onSuccess: () -> Unit = {}, onError: (String) -> Unit = {}) {
        if (!hasRequiredPermission()) {
            onError("Nearby Wi-Fi / Location permission not granted")
            return
        }
        initialize()
        val ch = channel ?: run {
            onError("Channel not initialized")
            return
        }
        val config = WifiP2pConfig().apply {
            this.deviceAddress = deviceAddress
        }
        try {
            p2pManager?.connect(ch, config, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    Log.d(TAG, "P2P connection initiated to $deviceAddress")
                    onSuccess()
                }
                override fun onFailure(reason: Int) {
                    val err = "P2P connect failed with code: $reason"
                    Log.w(TAG, err)
                    onError(err)
                }
            })
        } catch (se: SecurityException) {
            onError("P2P connect permission denied: ${se.message}")
        } catch (t: Throwable) {
            onError("P2P connect exception: ${t.message}")
        }
    }

    suspend fun connectAndAwaitIp(deviceAddress: String, timeoutMs: Long = 15_000L): String? {
        val existing = _state.value
        if (existing is WifiDirectState.Connected) {
            return existing.groupOwnerIp
        }
        val initiated = CompletableDeferred<Boolean>()
        connect(
            deviceAddress = deviceAddress,
            onSuccess = { initiated.complete(true) },
            onError = { initiated.complete(false) }
        )
        if (!initiated.await()) return null
        val connected = withTimeoutOrNull(timeoutMs) {
            state.first { it is WifiDirectState.Connected || it is WifiDirectState.Error }
        }
        return (connected as? WifiDirectState.Connected)?.groupOwnerIp
    }

    fun toPeerDevice(device: WifiP2pDevice): PeerDevice = PeerDevice(
        id = device.deviceAddress,
        name = device.deviceName.ifBlank { "Wi-Fi Direct Peer" },
        hostAddress = DEFAULT_GO_IP,
        port = 52737,
        transportType = TransportType.WIFI_DIRECT,
        signalStrength = 85
    )

    fun teardown() {
        try {
            val ch = channel
            if (ch != null) {
                p2pManager?.stopPeerDiscovery(ch, null)
                p2pManager?.cancelConnect(ch, null)
                p2pManager?.removeGroup(ch, null)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                    ch.close()
                }
            }
            channel = null
            if (isReceiverRegistered) {
                context.unregisterReceiver(p2pReceiver)
                isReceiverRegistered = false
            }
        } catch (_: Throwable) {}
        _state.value = WifiDirectState.Idle
        _discoveredDevices.value = emptyList()
    }
}
