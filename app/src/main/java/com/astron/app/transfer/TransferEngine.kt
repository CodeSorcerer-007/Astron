package com.astron.app.transfer

import android.content.Context
import android.util.Log
import androidx.core.net.toUri
import com.astron.app.core.model.ItemStatus
import com.astron.app.core.model.ManifestItem
import com.astron.app.core.model.PeerDevice
import com.astron.app.core.model.SessionState
import com.astron.app.core.model.TransferDirection
import com.astron.app.core.model.TransferHistoryRecord
import com.astron.app.core.model.TransferItem
import com.astron.app.core.model.TransferManifest
import com.astron.app.core.model.TransportType
import com.astron.app.core.security.CryptoManager
import com.astron.app.core.storage.DuplicateDetector
import com.astron.app.core.storage.StorageManager
import com.astron.app.core.util.NetworkUtils
import com.astron.app.core.util.SoundFeedbackManager
import com.astron.app.data.HistoryRepository
import com.astron.app.data.PreferencesRepository
import com.astron.app.data.db.TransferPersistenceManager
import com.astron.app.service.AstronNotificationHelper
import com.astron.app.service.TransferForegroundService
import com.astron.app.transport.CapabilityDetector
import com.astron.app.transport.TransportOrchestrator
import com.astron.app.transport.TransportRegistry
import com.astron.app.transport.bluetooth.BluetoothClassicTransport
import com.astron.app.transport.hotspot.HotspotManager
import com.astron.app.transport.internet.InternetRelayTransport
import com.astron.app.transport.lan.LanTransport
import com.astron.app.transport.lightdrop.LightDropManager
import com.astron.app.transport.webdrop.WebDropServer
import com.astron.app.transport.ble.BleBeaconManager
import com.astron.app.transport.upnp.UpnpPortMapper
import com.astron.app.transport.multicast.MulticastGroupManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.Closeable
import java.io.File
import java.util.UUID

class TransferEngine(
    private val context: Context,
    val storageManager: StorageManager,
    val preferencesRepository: PreferencesRepository,
    val historyRepository: HistoryRepository,
    val transportRegistry: TransportRegistry,
    val soundFeedbackManager: SoundFeedbackManager = SoundFeedbackManager(),
    val persistenceManager: TransferPersistenceManager? = null,
    val duplicateDetector: DuplicateDetector = DuplicateDetector(storageManager),
    val transferQueue: TransferQueue = TransferQueue()
) : Closeable {

    constructor(
        context: Context,
        storageManager: StorageManager,
        preferencesRepository: PreferencesRepository,
        historyRepository: HistoryRepository,
        lanTransport: LanTransport = LanTransport(context, storageManager),
        webDropServer: WebDropServer = WebDropServer(context, storageManager),
        lightDropManager: LightDropManager = LightDropManager(),
        soundFeedbackManager: SoundFeedbackManager = SoundFeedbackManager(),
        hotspotManager: HotspotManager = HotspotManager(context),
        bluetoothTransport: BluetoothClassicTransport = BluetoothClassicTransport(context),
        internetRelayTransport: InternetRelayTransport = InternetRelayTransport(context, storageManager),
        transportOrchestrator: TransportOrchestrator = TransportOrchestrator(context),
        persistenceManager: TransferPersistenceManager? = null,
        duplicateDetector: DuplicateDetector = DuplicateDetector(storageManager),
        transferQueue: TransferQueue = TransferQueue(),
        bleBeaconManager: BleBeaconManager = BleBeaconManager(context),
        upnpPortMapper: UpnpPortMapper = UpnpPortMapper(context),
        multicastGroupManager: MulticastGroupManager = MulticastGroupManager(context, storageManager),
        wifiAwareTransport: com.astron.app.transport.aware.WifiAwareTransport = com.astron.app.transport.aware.WifiAwareTransport(context),
        wifiDirectManager: com.astron.app.transport.p2p.WifiDirectManager = com.astron.app.transport.p2p.WifiDirectManager(context),
        usbOtgManager: com.astron.app.transport.usb.UsbOtgManager = com.astron.app.transport.usb.UsbOtgManager(context)
    ) : this(
        context = context,
        storageManager = storageManager,
        preferencesRepository = preferencesRepository,
        historyRepository = historyRepository,
        transportRegistry = TransportRegistry(
            lanTransport = lanTransport,
            webDropServer = webDropServer,
            lightDropManager = lightDropManager,
            hotspotManager = hotspotManager,
            bluetoothTransport = bluetoothTransport,
            internetRelayTransport = internetRelayTransport,
            transportOrchestrator = transportOrchestrator,
            bleBeaconManager = bleBeaconManager,
            upnpPortMapper = upnpPortMapper,
            multicastGroupManager = multicastGroupManager,
            wifiAwareTransport = wifiAwareTransport,
            wifiDirectManager = wifiDirectManager,
            usbOtgManager = usbOtgManager
        ),
        soundFeedbackManager = soundFeedbackManager,
        persistenceManager = persistenceManager,
        duplicateDetector = duplicateDetector,
        transferQueue = transferQueue
    )

    // Convenient accessors delegating to transportRegistry
    val lanTransport: LanTransport get() = transportRegistry.lanTransport
    val webDropServer: WebDropServer get() = transportRegistry.webDropServer
    val lightDropManager: LightDropManager get() = transportRegistry.lightDropManager
    val hotspotManager: HotspotManager get() = transportRegistry.hotspotManager
    val bluetoothTransport: BluetoothClassicTransport get() = transportRegistry.bluetoothTransport
    val internetRelayTransport: InternetRelayTransport get() = transportRegistry.internetRelayTransport
    val transportOrchestrator: TransportOrchestrator get() = transportRegistry.transportOrchestrator
    val bleBeaconManager: BleBeaconManager get() = transportRegistry.bleBeaconManager
    val upnpPortMapper: UpnpPortMapper get() = transportRegistry.upnpPortMapper
    val multicastGroupManager: MulticastGroupManager get() = transportRegistry.multicastGroupManager
    val wifiAwareTransport: com.astron.app.transport.aware.WifiAwareTransport get() = transportRegistry.wifiAwareTransport
    val wifiDirectManager: com.astron.app.transport.p2p.WifiDirectManager get() = transportRegistry.wifiDirectManager
    val usbOtgManager: com.astron.app.transport.usb.UsbOtgManager get() = transportRegistry.usbOtgManager

    companion object {
        const val TAG = "TransferEngine"
        private const val SPEED_SMOOTHING_FACTOR = 0.25f // Exponential moving average weight
    }

    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var activeJob: Job? = null
    private var wifiDirectDiscoveryJob: Job? = null
    private var wifiAwareDiscoveryJob: Job? = null
    private var isCancelledFlag = false
    @Volatile
    private var lastTransportFailureReason: String? = null

    override fun close() {
        stopPeerDiscovery()
        activeJob?.cancel()
        soundFeedbackManager.close()
        transportRegistry.close()
        scope.cancel()
    }

    init {
        scope.launch(Dispatchers.IO) {
            try {
                storageManager.cleanupOrphanedPartialFiles()
                persistenceManager?.markStartupInterruptedSessions()
            } catch (e: Exception) {
                Log.w(TAG, "Error cleaning orphaned partial files", e)
            }
        }
    }

    // Pause/Resume state
    private val _isPaused = MutableStateFlow(false)
    val isPaused: StateFlow<Boolean> = _isPaused.asStateFlow()

    fun togglePause() {
        val next = !_isPaused.value
        _isPaused.value = next
        _currentSession.update { current ->
            if (current != null) {
                if (next) current.copy(state = SessionState.PAUSED)
                else current.copy(state = SessionState.TRANSFERRING)
            } else null
        }
    }

    suspend fun awaitUnpause() {
        _isPaused.first { !it }
    }

    // Discovered nearby peers on LAN, Bluetooth, etc.
    private val _discoveredPeers = MutableStateFlow<List<PeerDevice>>(emptyList())
    val discoveredPeers: StateFlow<List<PeerDevice>> = _discoveredPeers.asStateFlow()

    // Active transfer session
    private val _currentSession = MutableStateFlow<com.astron.app.core.model.TransferSession?>(null)
    val currentSession: StateFlow<com.astron.app.core.model.TransferSession?> = _currentSession.asStateFlow()

    // Incoming request approval callback for Receiver flow
    var onIncomingTransferPrompt: (suspend (TransferManifest) -> Boolean)? = null

    // Speed and ETA calculation tracking
    private var lastSpeedCalcTime = 0L
    private var lastSpeedCalcBytes = 0L
    private var smoothedSpeedBps = 0L

    private fun resetSpeedTracking() {
        lastSpeedCalcTime = System.currentTimeMillis()
        lastSpeedCalcBytes = 0L
        smoothedSpeedBps = 0L
    }

    fun startPeerDiscovery() {
        _discoveredPeers.value = emptyList()
        CapabilityDetector.refresh(context)

        // 1. LAN / NSD Discovery
        lanTransport.startDiscovery(
            onPeerFound = { peer ->
                _discoveredPeers.update { current ->
                    val filtered = current.filter { it.id != peer.id }
                    filtered + peer
                }
            },
            onPeerLost = { serviceName ->
                val base = serviceName.removePrefix("Astron-").substringBeforeLast('-')
                _discoveredPeers.update { current ->
                    current.filter { !it.name.equals(base, ignoreCase = true) && !serviceName.contains(it.name) }
                }
            }
        )

        // 2. Bluetooth Classic paired and nearby discovery
        if (bluetoothTransport.isAvailable()) {
            val paired = bluetoothTransport.getPairedDevices()
            paired.forEach { device ->
                val peer = with(bluetoothTransport) { device.toPeerDevice() }
                _discoveredPeers.update { current ->
                    if (current.none { it.hostAddress == peer.hostAddress }) current + peer else current
                }
            }

            bluetoothTransport.startDiscovery { device ->
                val peer = with(bluetoothTransport) { device.toPeerDevice() }
                _discoveredPeers.update { current ->
                    val filtered = current.filter { it.hostAddress != peer.hostAddress }
                    filtered + peer
                }
            }
        }

        // 3. Low-Energy BLE Beacon Scanning for Instant Background Discovery
        if (bleBeaconManager.isBleSupported()) {
            bleBeaconManager.startScanning { peer ->
                _discoveredPeers.update { current ->
                    val filtered = current.filter { it.hostAddress != peer.hostAddress && it.id != peer.id }
                    listOf(peer) + filtered
                }
            }
        }

        // 4. Wi-Fi Direct (P2P) Autonomous Discovery
        try {
            wifiDirectManager.startDiscovery(
                onSuccess = {
                    wifiDirectDiscoveryJob?.cancel()
                    wifiDirectDiscoveryJob = scope.launch {
                        wifiDirectManager.discoveredDevices.collect { p2pDevices ->
                            val peers = p2pDevices.map { dev ->
                                val devName = try { dev.deviceName.ifBlank { "Wi-Fi Direct Peer" } } catch (_: Exception) { "Wi-Fi Direct Peer" }
                                PeerDevice(
                                    id = dev.deviceAddress,
                                    name = devName,
                                    hostAddress = com.astron.app.transport.p2p.WifiDirectManager.DEFAULT_GO_IP,
                                    port = 52737,
                                    transportType = TransportType.WIFI_DIRECT,
                                    signalStrength = 85
                                )
                            }
                            if (peers.isNotEmpty()) {
                                _discoveredPeers.update { current ->
                                    val existingIds = peers.map { it.id }.toSet()
                                    val filtered = current.filter { it.id !in existingIds }
                                    filtered + peers
                                }
                            }
                        }
                    }
                }
            )
        } catch (_: Throwable) {}

        // 5. Wi-Fi Aware (NAN) Discovery
        if (wifiAwareTransport.isAvailable()) {
            wifiAwareTransport.attach(
                onAttached = {
                    wifiAwareTransport.startDiscovery()
                    wifiAwareDiscoveryJob?.cancel()
                    wifiAwareDiscoveryJob = scope.launch {
                        wifiAwareTransport.discoveredPeers.collect { awarePeers ->
                            if (awarePeers.isNotEmpty()) {
                                _discoveredPeers.update { current ->
                                    val existingIds = awarePeers.map { it.id }.toSet()
                                    val filtered = current.filter { it.id !in existingIds }
                                    filtered + awarePeers
                                }
                            }
                        }
                    }
                }
            )
        }

        // 6. USB OTG Storage Volume Discovery
        val otgDrives = usbOtgManager.scanMountedUsbDrives()
        if (otgDrives.isNotEmpty()) {
            val otgPeers = otgDrives.map { usbOtgManager.toPeerDevice(it) }
            _discoveredPeers.update { current ->
                val existingIds = otgPeers.map { it.id }.toSet()
                otgPeers + current.filter { it.id !in existingIds }
            }
        }
    }

    fun stopPeerDiscovery() {
        wifiDirectDiscoveryJob?.cancel()
        wifiDirectDiscoveryJob = null
        wifiAwareDiscoveryJob?.cancel()
        wifiAwareDiscoveryJob = null
        lanTransport.stopDiscovery()
        bluetoothTransport.stopDiscovery()
        bleBeaconManager.stopScanning()
        wifiDirectManager.teardown()
        wifiAwareTransport.stop()
    }

    /**
     * Releases conflicting P2P/NAN radio locks (Wi-Fi Aware and Wi-Fi Direct discovery)
     * before activating Local-Only Hotspot on single-concurrency Wi-Fi chips.
     */
    fun prepareForDirectHotspot() {
        wifiAwareTransport.stop()
        wifiDirectManager.teardown()
    }

    fun resumeAwareAndDiscoveryAfterHotspot() {
        if (wifiAwareTransport.isAvailable()) {
            scope.launch(Dispatchers.IO) {
                val deviceName = preferencesRepository.deviceNameFlow.first()
                wifiAwareTransport.attach(onAttached = {
                    wifiAwareTransport.startAdvertising(deviceName)
                })
            }
        }
    }

    /**
     * Registers a known peer discovered via NFC tap-to-pair, QR scan, or Wi-Fi Direct.
     */
    fun registerDiscoveredPeer(peer: PeerDevice) {
        _discoveredPeers.update { current ->
            val filtered = current.filter { it.id != peer.id && it.hostAddress != peer.hostAddress }
            listOf(peer) + filtered
        }
    }

    /**
     * SENDER: Initiates transfer of selected items to target peer device.
     */
    fun startSendTransfer(peer: PeerDevice, items: List<TransferItem>) {
        if (items.isEmpty()) return
        isCancelledFlag = false
        val totalBytes = items.sumOf { it.size }
        val sessionId = UUID.randomUUID().toString()

        activeJob?.cancel()
        activeJob = scope.launch(Dispatchers.IO) {
            val deviceName = preferencesRepository.deviceNameFlow.first()
            val itemsWithHashes = items.map { item ->
                val computedSha = item.checksumSha256 ?: computeItemSha256(item)
                if (computedSha != null) item.copy(checksumSha256 = computedSha) else item
            }
            val manifestItems = itemsWithHashes.map {
                ManifestItem(
                    id = it.id,
                    name = it.name,
                    size = it.size,
                    mimeType = it.mimeType,
                    relativePath = it.relativePath,
                    checksumSha256 = it.checksumSha256
                )
            }
            val manifest = TransferManifest(
                sessionId = sessionId,
                senderDeviceId = UUID.randomUUID().toString(),
                senderDeviceName = deviceName,
                totalFiles = itemsWithHashes.size,
                totalBytes = totalBytes,
                items = manifestItems
            )

            val session = com.astron.app.core.model.TransferSession(
                sessionId = sessionId,
                direction = TransferDirection.SEND,
                peer = peer,
                transport = peer.transportType,
                manifest = manifest,
                items = itemsWithHashes,
                totalBytes = totalBytes,
                state = SessionState.CONNECTING
            )
            _currentSession.value = session
            TransferForegroundService.start(context, peer.name)

            // Persist session start for crash-safety
            persistenceManager?.saveSessionStart(
                sessionId = sessionId,
                direction = TransferDirection.SEND,
                peer = peer,
                manifest = manifest,
                items = itemsWithHashes
            )

            val priority = preferencesRepository.transferPriorityFlow.first()
            val soundEnabled = preferencesRepository.soundEnabledFlow.first()
            val startTime = System.currentTimeMillis()
            resetSpeedTracking()

            _currentSession.update { it?.copy(state = SessionState.TRANSFERRING) }
            soundFeedbackManager.playTransferStart(soundEnabled)

            // Orchestrated multi-transport dispatch
            lastTransportFailureReason = null
            val success = when (peer.transportType) {
                TransportType.INTERNET_RELAY -> {
                    val relayHost = preferencesRepository.relayHostFlow.first().trim()
                    val relayPort = preferencesRepository.relayPortFlow.first()
                    val relayUseTls = preferencesRepository.relayUseTlsFlow.first()
                    val relayPairingCode = peer.pairingToken?.takeIf { it.isNotBlank() }
                        ?: peer.hostAddress.takeIf { it.isNotBlank() }
                    if (relayHost.isBlank()) {
                        lastTransportFailureReason =
                            "No remote relay host configured. Open Settings > Remote Internet Relay to enter your server host."
                        false
                    } else if (relayPairingCode == null) {
                        lastTransportFailureReason =
                            "Internet Relay requires a pairing code from the receiver."
                        false
                    } else {
                        val ok = internetRelayTransport.sendViaRelay(
                            relayHost = relayHost,
                            relayPort = relayPort,
                            pairingCode = relayPairingCode,
                            manifest = manifest,
                            items = itemsWithHashes,
                            onProgress = { transferred, total, activeFileName ->
                                updateThroughputAndProgress(transferred, total, activeFileName, peer.name)
                            },
                            onFileVerified = { fileId ->
                                markFileVerified(fileId)
                            },
                            isCancelled = { isCancelledFlag },
                            awaitUnpause = { awaitUnpause() },
                            useTls = relayUseTls,
                            onSecurityCodeDerived = { sas ->
                                _currentSession.update { it?.copy(securityCode = sas) }
                            }
                        )
                        if (!ok) {
                            val relayState = internetRelayTransport.connectionState.value
                            if (relayState is com.astron.app.transport.internet.RelayConnectionState.Error) {
                                lastTransportFailureReason = relayState.message
                            }
                        }
                        ok
                    }
                }

                TransportType.BLE_BEACON -> {
                    val isIpv4 = Regex("""^\d{1,3}(\.\d{1,3}){3}$""").matches(peer.hostAddress)
                    if (isIpv4) {
                        lanTransport.sendFiles(
                            peer = peer,
                            manifest = manifest,
                            items = itemsWithHashes,
                            priority = priority,
                            onProgress = { transferred, total, activeFileName ->
                                updateThroughputAndProgress(transferred, total, activeFileName, peer.name)
                            },
                            onFileVerified = { fileId ->
                                markFileVerified(fileId)
                            },
                            isCancelled = { isCancelledFlag },
                            awaitUnpause = { awaitUnpause() },
                            onSecurityCodeDerived = { _, sas ->
                                _currentSession.update { it?.copy(securityCode = sas) }
                            }
                        )
                    } else {
                        val btOk = sendOverBluetoothClassic(peer, itemsWithHashes, sessionId, totalBytes)
                        if (!btOk && lastTransportFailureReason == null) {
                            lastTransportFailureReason =
                                "BLE beacon '${peer.name}' has no reachable Wi-Fi IP or paired Bluetooth Classic socket."
                        }
                        btOk
                    }
                }

                TransportType.BLUETOOTH -> {
                    sendOverBluetoothClassic(peer, itemsWithHashes, sessionId, totalBytes)
                }

                TransportType.MULTICAST_GROUP -> {
                    var groupOk = false
                    multicastGroupManager.startGroupBroadcast(
                        manifest = manifest,
                        items = itemsWithHashes,
                        onProgress = { transferred, total, activeFileName ->
                            updateThroughputAndProgress(transferred, total, activeFileName, "Multicast Group")
                        },
                        onComplete = { ok ->
                            groupOk = ok
                        }
                    )
                    if (groupOk) {
                        itemsWithHashes.forEach { markFileVerified(it.id) }
                    } else {
                        lastTransportFailureReason = multicastGroupManager.status.value.lastError
                            ?: "No receivers joined the Wi-Fi multicast group"
                    }
                    groupOk
                }

                TransportType.USB_OTG -> {
                    val drive = usbOtgManager.attachedDrives.value.find { it.id == peer.id }
                        ?: usbOtgManager.attachedDrives.value.firstOrNull()
                    if (drive != null) {
                        val ok = usbOtgManager.exportFilesToUsb(
                            targetDrive = drive,
                            items = itemsWithHashes,
                            onProgress = { transferred, total, activeFileName ->
                                updateThroughputAndProgress(transferred, total, activeFileName, drive.name)
                            },
                            onFileCompleted = { fileId ->
                                markFileVerified(fileId)
                            },
                            isCancelled = { isCancelledFlag }
                        )
                        if (!ok) {
                            val usbState = usbOtgManager.otgState.value
                            if (usbState is com.astron.app.transport.usb.UsbOtgState.Error) {
                                lastTransportFailureReason = usbState.message
                            }
                        }
                        ok
                    } else {
                        lastTransportFailureReason = "No writable USB OTG drive attached"
                        false
                    }
                }

                TransportType.OPTICAL_LIGHT -> {
                    lastTransportFailureReason =
                        "Optical Light Drop transfers require opening the Light Drop screen to stream QR frames to the receiver camera."
                    false
                }

                TransportType.HOTSPOT -> {
                    val connected = if (!peer.hotspotSsid.isNullOrBlank() && !peer.hotspotPass.isNullOrBlank()) {
                        val connectLatch = CompletableDeferred<Boolean>()
                        hotspotManager.connectToHotspot(
                            ssid = peer.hotspotSsid,
                            passphrase = peer.hotspotPass,
                            onConnected = { connectLatch.complete(true) },
                            onFailed = { connectLatch.complete(false) }
                        )
                        withTimeoutOrNull(18_000L) { connectLatch.await() } ?: false
                    } else {
                        true
                    }
                    if (!connected) {
                        hotspotManager.disconnectFromHotspot()
                        lastTransportFailureReason =
                            "Could not connect to Direct Hotspot '${peer.hotspotSsid}'. Confirm the receiver hotspot is active."
                        false
                    } else {
                        try {
                            lanTransport.sendFiles(
                                peer = peer,
                                manifest = manifest,
                                items = itemsWithHashes,
                                priority = priority,
                                onProgress = { transferred, total, activeFileName ->
                                    updateThroughputAndProgress(transferred, total, activeFileName, peer.name)
                                },
                                onFileVerified = { fileId ->
                                    markFileVerified(fileId)
                                },
                                isCancelled = { isCancelledFlag },
                                awaitUnpause = { awaitUnpause() },
                                onSecurityCodeDerived = { _, sas ->
                                    _currentSession.update { it?.copy(securityCode = sas) }
                                }
                            )
                        } finally {
                            if (!peer.hotspotSsid.isNullOrBlank()) {
                                hotspotManager.disconnectFromHotspot()
                            }
                        }
                    }
                }

                TransportType.WIFI_DIRECT -> {
                    if (!peer.hotspotSsid.isNullOrBlank() && !peer.hotspotPass.isNullOrBlank()) {
                        val connectLatch = CompletableDeferred<Boolean>()
                        hotspotManager.connectToHotspot(
                            ssid = peer.hotspotSsid,
                            passphrase = peer.hotspotPass,
                            onConnected = { connectLatch.complete(true) },
                            onFailed = { connectLatch.complete(false) }
                        )
                        val connected = withTimeoutOrNull(18_000L) { connectLatch.await() } ?: false
                        if (!connected) {
                            hotspotManager.disconnectFromHotspot()
                            lastTransportFailureReason =
                                "Could not join Wi-Fi Direct group '${peer.hotspotSsid}'."
                            false
                        } else {
                            try {
                                lanTransport.sendFiles(
                                    peer = peer,
                                    manifest = manifest,
                                    items = itemsWithHashes,
                                    priority = priority,
                                    onProgress = { transferred, total, activeFileName ->
                                        updateThroughputAndProgress(transferred, total, activeFileName, peer.name)
                                    },
                                    onFileVerified = { fileId -> markFileVerified(fileId) },
                                    isCancelled = { isCancelledFlag },
                                    awaitUnpause = { awaitUnpause() },
                                    onSecurityCodeDerived = { _, sas ->
                                        _currentSession.update { it?.copy(securityCode = sas) }
                                    }
                                )
                            } finally {
                                hotspotManager.disconnectFromHotspot()
                            }
                        }
                    } else {
                        val resolvedGoIp = wifiDirectManager.connectAndAwaitIp(peer.id, timeoutMs = 15_000L)
                        if (resolvedGoIp.isNullOrBlank()) {
                            lastTransportFailureReason =
                                "Wi-Fi Direct peer '${peer.name}' did not establish a P2P group connection."
                            false
                        } else {
                            lanTransport.sendFiles(
                                peer = peer.copy(hostAddress = resolvedGoIp),
                                manifest = manifest,
                                items = itemsWithHashes,
                                priority = priority,
                                onProgress = { transferred, total, activeFileName ->
                                    updateThroughputAndProgress(transferred, total, activeFileName, peer.name)
                                },
                                onFileVerified = { fileId -> markFileVerified(fileId) },
                                isCancelled = { isCancelledFlag },
                                awaitUnpause = { awaitUnpause() },
                                onSecurityCodeDerived = { _, sas ->
                                    _currentSession.update { it?.copy(securityCode = sas) }
                                }
                            )
                        }
                    }
                }

                TransportType.WIFI_AWARE -> {
                    val nanEndpoint = wifiAwareTransport.establishDataPath(peer.id, peer.port)
                    if (nanEndpoint == null) {
                        lastTransportFailureReason =
                            "Wi-Fi Aware NAN data-path could not be established with ${peer.name}."
                        false
                    } else {
                        try {
                            lanTransport.sendFiles(
                                peer = peer.copy(hostAddress = nanEndpoint.first, port = nanEndpoint.second),
                                manifest = manifest,
                                items = itemsWithHashes,
                                priority = priority,
                                onProgress = { transferred, total, activeFileName ->
                                    updateThroughputAndProgress(transferred, total, activeFileName, peer.name)
                                },
                                onFileVerified = { fileId -> markFileVerified(fileId) },
                                isCancelled = { isCancelledFlag },
                                awaitUnpause = { awaitUnpause() },
                                onSecurityCodeDerived = { _, sas ->
                                    _currentSession.update { it?.copy(securityCode = sas) }
                                }
                            )
                        } finally {
                            wifiAwareTransport.releaseDataPath()
                        }
                    }
                }

                else -> {
                    // LOCAL_WIFI, UPNP_DIRECT
                    lanTransport.sendFiles(
                        peer = peer,
                        manifest = manifest,
                        items = itemsWithHashes,
                        priority = priority,
                        onProgress = { transferred, total, activeFileName ->
                            updateThroughputAndProgress(transferred, total, activeFileName, peer.name)
                        },
                        onFileVerified = { fileId ->
                            markFileVerified(fileId)
                        },
                        isCancelled = { isCancelledFlag },
                        awaitUnpause = { awaitUnpause() },
                        onSecurityCodeDerived = { _, sas ->
                            _currentSession.update { it?.copy(securityCode = sas) }
                        }
                    )
                }
            }

            val duration = System.currentTimeMillis() - startTime

            if (success) {
                persistenceManager?.markSessionComplete(sessionId)
                soundFeedbackManager.playTransferComplete(soundEnabled)
                _currentSession.update {
                    it?.copy(
                        state = SessionState.COMPLETED,
                        transferredBytes = totalBytes,
                        speedBytesPerSec = 0L,
                        etaSeconds = 0L
                    )
                }
                historyRepository.addRecord(
                    TransferHistoryRecord(
                        id = sessionId,
                        peerName = peer.name,
                        direction = TransferDirection.SEND,
                        fileCount = items.size,
                        totalBytes = totalBytes,
                        timestamp = System.currentTimeMillis(),
                        durationMs = duration,
                        status = "Completed",
                        transportType = peer.transportType
                    )
                )

                // Check for queued batch - keep foreground service alive across batches
                val nextBatch = transferQueue.dequeue()
                if (nextBatch != null) {
                    startSendTransfer(nextBatch.targetPeer, nextBatch.items)
                } else {
                    TransferForegroundService.stop(context)
                    AstronNotificationHelper.showTransferCompleteNotification(
                        context = context,
                        peerName = peer.name,
                        fileCount = items.size,
                        totalBytes = totalBytes,
                        isSender = true
                    )
                }
            } else {
                TransferForegroundService.stop(context)
                val failureReason = if (isCancelledFlag) {
                    "Transfer cancelled"
                } else {
                    lastTransportFailureReason ?: "Connection lost or transfer interrupted"
                }
                if (!isCancelledFlag) {
                    AstronNotificationHelper.showTransferFailedNotification(
                        context = context,
                        peerName = peer.name,
                        reason = failureReason
                    )
                }
                persistenceManager?.markSessionCancelled(sessionId)
                val finalState = if (isCancelledFlag) SessionState.CANCELLED else SessionState.FAILED
                _currentSession.update { it?.copy(state = finalState, errorMessage = failureReason) }
                historyRepository.addRecord(
                    TransferHistoryRecord(
                        id = sessionId,
                        peerName = peer.name,
                        direction = TransferDirection.SEND,
                        fileCount = items.size,
                        totalBytes = totalBytes,
                        timestamp = System.currentTimeMillis(),
                        durationMs = duration,
                        status = if (isCancelledFlag) "Cancelled" else "Failed",
                        transportType = peer.transportType,
                        failureReason = if (isCancelledFlag) null else failureReason
                    )
                )
            }
        }
    }

    private fun resolveItemNameAtOffset(items: List<TransferItem>, offset: Long): String? {
        var cumulative = 0L
        for (item in items) {
            cumulative += item.size
            if (offset <= cumulative) return item.name
        }
        return items.lastOrNull()?.name
    }

    private suspend fun sendOverBluetoothClassic(
        peer: PeerDevice,
        items: List<TransferItem>,
        @Suppress("UNUSED_PARAMETER") sessionId: String,
        totalBytes: Long
    ): Boolean {
        val targetDevice = bluetoothTransport.getPairedDevices().find { it.address.equals(peer.hostAddress, ignoreCase = true) }
            ?: bluetoothTransport.discoveredDevices.value.find { it.address.equals(peer.hostAddress, ignoreCase = true) }
            ?: bluetoothTransport.getRemoteDevice(peer.hostAddress)
        if (targetDevice == null) {
            lastTransportFailureReason = "Bluetooth device '${peer.name}' is unreachable or not paired."
            return false
        }
        val socket = bluetoothTransport.connectToDevice(targetDevice)
        if (socket == null) {
            lastTransportFailureReason = "Failed to open Bluetooth RFCOMM socket with '${peer.name}'."
            return false
        }

        val entries = items.map { item ->
            Triple<String, Long, () -> java.io.InputStream?>(item.name, item.size) {
                try {
                    val uri = item.uri ?: item.uriString.toUri()
                    storageManager.openInputStreamAtOffset(uri, 0L)
                } catch (_: Exception) {
                    item.realFilePath?.let { File(it).takeIf { f -> f.exists() }?.inputStream() }
                }
            }
        }

        return try {
            val ok = bluetoothTransport.sendBatchPair(
                outRaw = socket.outputStream,
                inRaw = socket.inputStream,
                entries = entries,
                onProgress = { cumulativeSent ->
                    val currentName = resolveItemNameAtOffset(items, cumulativeSent) ?: peer.name
                    updateThroughputAndProgress(cumulativeSent, totalBytes, currentName, peer.name)
                },
                onFileSent = { idx ->
                    items.getOrNull(idx)?.let { item ->
                        markFileVerified(item.id, item.size)
                    }
                },
                isActive = { !isCancelledFlag }
            )
            if (!ok && !isCancelledFlag) {
                lastTransportFailureReason = "Bluetooth RFCOMM batch stream interrupted."
            }
            ok
        } finally {
            try { socket.close() } catch (_: Exception) {}
            bluetoothTransport.disconnect()
        }
    }

    private fun markFileVerified(fileId: String, verifiedBytes: Long = 0L) {
        var resolvedBytes = verifiedBytes
        _currentSession.update { current ->
            if (current == null) return@update null
            val updatedItems = current.items.map { item ->
                if (item.id == fileId) {
                    if (resolvedBytes <= 0L) resolvedBytes = item.size
                    item.copy(status = ItemStatus.COMPLETED, transferredBytes = item.size)
                } else item
            }
            current.copy(
                items = updatedItems,
                verifiedFilesCount = current.verifiedFilesCount + 1
            )
        }
        scope.launch(Dispatchers.IO) {
            persistenceManager?.markFileCompleted(fileId, true, resolvedBytes)
        }
    }

    /**
     * RECEIVER: Starts listening for incoming LAN connections and advertises presence.
     */
    fun startReceiverMode() {
        isCancelledFlag = false
        activeJob?.cancel()
        activeJob = scope.launch(Dispatchers.IO) {
            val deviceName = preferencesRepository.deviceNameFlow.first()
            lanTransport.startAdvertising(deviceName)

            // Broadcast BLE Beacon with current IPv4 so nearby senders discover us even with screen off
            if (bleBeaconManager.isAdvertisingSupported()) {
                bleBeaconManager.startBeacon(
                    deviceName = deviceName,
                    ipv4Address = com.astron.app.core.util.NetworkUtils.getLocalIpAddress()
                )
            }

            // Wi-Fi Aware NAN Advertising (skipped when Direct Hotspot needs exclusive P2P/AP radio)
            if (!hotspotManager.isHotspotRunning.value && wifiAwareTransport.isAvailable()) {
                wifiAwareTransport.attach(onAttached = { wifiAwareTransport.startAdvertising(deviceName) })
            }

            coroutineScope {
                // Attempt direct WAN port mapping via UPnP inside structured child scope
                launch(Dispatchers.IO) {
                    try {
                        upnpPortMapper.openPortMapping()
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Throwable) {}
                }

                // Bluetooth RFCOMM Server listener loop bound to activeJob lifecycle
                if (bluetoothTransport.isAvailable()) {
                    launch(Dispatchers.IO) {
                        while (isActive && !isCancelledFlag) {
                            val socket = bluetoothTransport.startServer(timeoutMs = 120_000L) ?: continue
                            try {
                                var currentFileName = "Bluetooth File"
                                var expectedTotal = 0L
                                val receiveResults = bluetoothTransport.receiveBatchToFilePair(
                                    inRaw = socket.inputStream,
                                    outRaw = socket.outputStream,
                                    storageManager = storageManager,
                                    onFileHeaderReceived = { fname, total ->
                                        currentFileName = fname
                                        expectedTotal = total
                                        updateThroughputAndProgress(0L, total, fname, "Bluetooth Peer")
                                    },
                                    onProgress = { transferred ->
                                        updateThroughputAndProgress(
                                            transferred,
                                            expectedTotal.coerceAtLeast(transferred),
                                            currentFileName,
                                            "Bluetooth Peer"
                                        )
                                    },
                                    isActive = { !isCancelledFlag }
                                )
                                if (receiveResults.isNotEmpty()) {
                                    val soundEnabled = preferencesRepository.soundEnabledFlow.first()
                                    soundFeedbackManager.playTransferComplete(soundEnabled)
                                    receiveResults.forEach { receiveResult ->
                                        historyRepository.addRecord(
                                            TransferHistoryRecord(
                                                id = UUID.randomUUID().toString(),
                                                peerName = "Bluetooth Peer",
                                                direction = TransferDirection.RECEIVE,
                                                fileCount = 1,
                                                totalBytes = receiveResult.bytesReceived,
                                                timestamp = System.currentTimeMillis(),
                                                durationMs = 0L,
                                                status = if (receiveResult.verified) "Completed" else "Unverified",
                                                transportType = TransportType.BLUETOOTH
                                            )
                                        )
                                    }
                                }
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (e: Exception) {
                                Log.w(TAG, "Bluetooth RFCOMM receive error", e)
                            } finally {
                                try { socket.close() } catch (_: Exception) {}
                            }
                        }
                    }
                }

                // Multicast Group Receiver listener loop bound to activeJob lifecycle
                launch(Dispatchers.IO) {
                    multicastGroupManager.startGroupReceiver(
                        onManifestReceived = { manifest ->
                            val mappedItems = manifest.items.map {
                                TransferItem(
                                    id = it.id,
                                    name = it.name,
                                    size = it.size,
                                    mimeType = it.mimeType,
                                    checksumSha256 = it.checksumSha256,
                                    relativePath = it.relativePath
                                )
                            }
                            _currentSession.update { current ->
                                current?.copy(
                                    sessionId = manifest.sessionId,
                                    manifest = manifest,
                                    totalBytes = manifest.totalBytes,
                                    items = mappedItems,
                                    state = SessionState.TRANSFERRING
                                )
                            }
                            scope.launch(Dispatchers.IO) {
                                persistenceManager?.saveSessionStart(
                                    sessionId = manifest.sessionId,
                                    direction = TransferDirection.RECEIVE,
                                    peer = PeerDevice(
                                        id = manifest.senderDeviceId,
                                        name = manifest.senderDeviceName,
                                        hostAddress = "",
                                        port = 52737,
                                        transportType = TransportType.MULTICAST_GROUP
                                    ),
                                    manifest = manifest,
                                    items = mappedItems
                                )
                            }
                        },
                        onProgress = { transferred, total, activeFileName ->
                            updateThroughputAndProgress(transferred, total, activeFileName, "Multicast Broadcaster")
                        },
                        onFileFinished = { fileId, completedFile ->
                            markFileVerified(fileId, completedFile.length())
                        },
                        onComplete = { success ->
                            val s = _currentSession.value
                            if (s != null && s.state == SessionState.TRANSFERRING) {
                                TransferForegroundService.stop(context)
                                _currentSession.update {
                                    it?.copy(
                                        state = if (success) SessionState.COMPLETED else SessionState.FAILED,
                                        transferredBytes = if (success) it.totalBytes else it.transferredBytes,
                                        errorMessage = if (success) null else "Multicast packet checksum or delivery failed",
                                        speedBytesPerSec = 0L,
                                        etaSeconds = 0L
                                    )
                                }
                                if (success) {
                                    scope.launch {
                                        val soundEnabled = preferencesRepository.soundEnabledFlow.first()
                                        soundFeedbackManager.playTransferComplete(soundEnabled)
                                    }
                                    AstronNotificationHelper.showTransferCompleteNotification(
                                        context = context,
                                        peerName = s.manifest?.senderDeviceName ?: "Multicast Group",
                                        fileCount = s.items.size,
                                        totalBytes = s.totalBytes,
                                        isSender = false
                                    )
                                    scope.launch(Dispatchers.IO) {
                                        persistenceManager?.markSessionComplete(s.sessionId)
                                        historyRepository.addRecord(
                                            TransferHistoryRecord(
                                                id = s.sessionId,
                                                peerName = s.manifest?.senderDeviceName ?: "Multicast Group",
                                                direction = TransferDirection.RECEIVE,
                                                fileCount = s.items.size,
                                                totalBytes = s.totalBytes,
                                                timestamp = System.currentTimeMillis(),
                                                durationMs = 0L,
                                                status = "Completed",
                                                transportType = TransportType.MULTICAST_GROUP
                                            )
                                        )
                                    }
                                }
                            }
                        }
                    )
                }

                _currentSession.value = com.astron.app.core.model.TransferSession(
                    sessionId = UUID.randomUUID().toString(),
                    direction = TransferDirection.RECEIVE,
                    state = SessionState.ADVERTISING
                )

                val priority = preferencesRepository.transferPriorityFlow.first()

                lanTransport.startReceiverServer(
                    priority = priority,
                    onIncomingRequest = { manifest ->
                        val mappedItems = manifest.items.map {
                            TransferItem(
                                id = it.id,
                                name = it.name,
                                size = it.size,
                                mimeType = it.mimeType,
                                checksumSha256 = it.checksumSha256,
                                relativePath = it.relativePath
                            )
                        }
                        _currentSession.update { current ->
                            current?.copy(
                                sessionId = manifest.sessionId,
                                manifest = manifest,
                                totalBytes = manifest.totalBytes,
                                transferredBytes = 0L,
                                verifiedFilesCount = 0,
                                speedBytesPerSec = 0L,
                                etaSeconds = 0L,
                                errorMessage = null,
                                items = mappedItems,
                                state = SessionState.WAITING_APPROVAL
                            )
                        }

                        // Check storage space before accepting
                        val available = storageManager.getAvailableStorageBytes()
                        if (manifest.totalBytes > available) {
                            val err = "Insufficient storage (${NetworkUtils.formatBytes(available)} free)"
                            Log.w(TAG, "Not enough storage for incoming transfer: needed ${manifest.totalBytes}, free $available")
                            _currentSession.update { it?.copy(state = SessionState.FAILED, errorMessage = err) }
                            return@startReceiverServer false
                        }

                        val autoAccept = preferencesRepository.autoAcceptTrustedFlow.first()
                        val soundEnabled = preferencesRepository.soundEnabledFlow.first()
                        if (!autoAccept) {
                            soundFeedbackManager.playIncomingAlert(soundEnabled)
                            AstronNotificationHelper.showIncomingTransferNotification(
                                context = context,
                                senderName = manifest.senderDeviceName,
                                fileCount = manifest.totalFiles,
                                totalBytes = manifest.totalBytes
                            )
                        }
                        val approved = if (autoAccept) {
                            true
                        } else {
                            val result = onIncomingTransferPrompt?.invoke(manifest) ?: true
                            AstronNotificationHelper.dismissIncomingTransferNotification(context)
                            result
                        }

                        if (approved) {
                            resetSpeedTracking()
                            persistenceManager?.saveSessionStart(
                                sessionId = manifest.sessionId,
                                direction = TransferDirection.RECEIVE,
                                peer = PeerDevice(
                                    id = manifest.senderDeviceId,
                                    name = manifest.senderDeviceName,
                                    hostAddress = "",
                                    port = 52737,
                                    transportType = TransportType.LOCAL_WIFI
                                ),
                                manifest = manifest,
                                items = mappedItems
                            )
                            _currentSession.update { it?.copy(state = SessionState.TRANSFERRING, errorMessage = null) }
                            TransferForegroundService.start(context, manifest.senderDeviceName)
                            soundFeedbackManager.playTransferStart(soundEnabled)
                        } else {
                            _currentSession.update { it?.copy(state = SessionState.CANCELLED, errorMessage = "Declined by user") }
                        }
                        approved
                    },
                    onProgress = { transferred, total, activeFileName ->
                        val senderName = _currentSession.value?.manifest?.senderDeviceName ?: "Sender"
                        updateThroughputAndProgress(transferred, total, activeFileName, senderName)
                    },
                    onFileCompleted = { fileId, completedFile, isVerified ->
                        _currentSession.update { current ->
                            if (current == null) return@update null
                            val updatedItems = current.items.map { item ->
                                if (item.id == fileId) {
                                    item.copy(
                                        status = if (isVerified) ItemStatus.COMPLETED else ItemStatus.FAILED,
                                        transferredBytes = completedFile.length()
                                    )
                                } else item
                            }
                            val nextCount = current.verifiedFilesCount + (if (isVerified) 1 else 0)
                            if (nextCount == current.items.size && current.items.isNotEmpty()) {
                                scope.launch {
                                    val soundEnabled = preferencesRepository.soundEnabledFlow.first()
                                    soundFeedbackManager.playTransferComplete(soundEnabled)
                                }
                            }
                            current.copy(
                                items = updatedItems,
                                verifiedFilesCount = nextCount
                            )
                        }
                        scope.launch(Dispatchers.IO) {
                            persistenceManager?.markFileCompleted(fileId, isVerified, completedFile.length())
                        }
                    },
                    onTransferCompleted = { sessionId ->
                        TransferForegroundService.stop(context)
                        val s = _currentSession.value
                        AstronNotificationHelper.showTransferCompleteNotification(
                            context = context,
                            peerName = s?.manifest?.senderDeviceName ?: "Sender",
                            fileCount = s?.items?.size ?: 1,
                            totalBytes = s?.totalBytes ?: 0L,
                            isSender = false
                        )
                        _currentSession.update {
                            it?.copy(
                                state = SessionState.COMPLETED,
                                transferredBytes = it.totalBytes,
                                errorMessage = null,
                                speedBytesPerSec = 0L,
                                etaSeconds = 0L
                            )
                        }
                        scope.launch(Dispatchers.IO) {
                            persistenceManager?.markSessionComplete(sessionId)
                            if (s != null) {
                                historyRepository.addRecord(
                                    TransferHistoryRecord(
                                        id = sessionId,
                                        peerName = s.manifest?.senderDeviceName ?: "Sender",
                                        direction = TransferDirection.RECEIVE,
                                        fileCount = s.items.size,
                                        totalBytes = s.totalBytes,
                                        timestamp = System.currentTimeMillis(),
                                        durationMs = 0L,
                                        status = "Completed",
                                        transportType = TransportType.LOCAL_WIFI
                                    )
                                )
                            }
                        }
                    },
                    onTransferFailed = { sessionId, error ->
                        TransferForegroundService.stop(context)
                        val s = _currentSession.value
                        if (!isCancelledFlag) {
                            AstronNotificationHelper.showTransferFailedNotification(
                                context = context,
                                peerName = s?.manifest?.senderDeviceName ?: "Sender",
                                reason = error
                            )
                        }
                        _currentSession.update { it?.copy(state = SessionState.FAILED, errorMessage = error) }
                        scope.launch(Dispatchers.IO) {
                            persistenceManager?.markSessionCancelled(sessionId)
                            if (s != null && !isCancelledFlag) {
                                historyRepository.addRecord(
                                    TransferHistoryRecord(
                                        id = sessionId,
                                        peerName = s.manifest?.senderDeviceName ?: "Sender",
                                        direction = TransferDirection.RECEIVE,
                                        fileCount = s.items.size,
                                        totalBytes = s.totalBytes,
                                        timestamp = System.currentTimeMillis(),
                                        durationMs = 0L,
                                        status = "Failed",
                                        transportType = TransportType.LOCAL_WIFI,
                                        failureReason = error
                                    )
                                )
                            }
                        }
                    },
                    isCancelled = { isCancelledFlag },
                    awaitUnpause = { awaitUnpause() },
                    onSecurityCodeDerived = { _, sas ->
                        _currentSession.update { it?.copy(securityCode = sas) }
                    }
                )
            }
        }
    }

    private fun updateThroughputAndProgress(
        transferred: Long,
        total: Long,
        activeFileName: String,
        peerName: String
    ) {
        val now = System.currentTimeMillis()
        val timeDeltaMs = now - lastSpeedCalcTime

        if (timeDeltaMs >= 400) { // update speed every ~400ms for stable display
            val bytesDelta = transferred - lastSpeedCalcBytes
            val instantSpeed = if (timeDeltaMs > 0) (bytesDelta * 1000L) / timeDeltaMs else 0L

            smoothedSpeedBps = if (smoothedSpeedBps == 0L) {
                instantSpeed
            } else {
                (SPEED_SMOOTHING_FACTOR * instantSpeed + (1f - SPEED_SMOOTHING_FACTOR) * smoothedSpeedBps).toLong()
            }

            lastSpeedCalcTime = now
            lastSpeedCalcBytes = transferred

            val remainingBytes = (total - transferred).coerceAtLeast(0L)
            val etaSec = if (smoothedSpeedBps > 0) remainingBytes / smoothedSpeedBps else 0L

            _currentSession.update {
                it?.copy(
                    transferredBytes = transferred,
                    speedBytesPerSec = smoothedSpeedBps,
                    etaSeconds = etaSec,
                    currentItemName = activeFileName
                )
            }

            TransferForegroundService.updateProgress(
                context,
                peerName,
                transferred,
                total,
                smoothedSpeedBps,
                activeFileName
            )

            // Room Checkpoint matched by byte range first so duplicate filenames don't collide
            scope.launch(Dispatchers.IO) {
                val s = _currentSession.value ?: return@launch
                var runningOffset = 0L
                var matchedItem: TransferItem? = null
                var matchedPreceding = 0L
                for (item in s.items) {
                    val end = runningOffset + item.size
                    if (transferred in runningOffset..end && item.name == activeFileName) {
                        matchedItem = item
                        matchedPreceding = runningOffset
                        break
                    }
                    runningOffset = end
                }
                val resolvedItem = matchedItem ?: s.items.find { it.name == activeFileName }
                if (resolvedItem != null) {
                    val preceding = if (matchedItem != null) {
                        matchedPreceding
                    } else {
                        val idx = s.items.indexOfFirst { it.id == resolvedItem.id }
                        if (idx > 0) s.items.take(idx).sumOf { it.size } else 0L
                    }
                    val fileOffset = (transferred - preceding).coerceIn(0L, resolvedItem.size)
                    persistenceManager?.updateChunkProgress(
                        sessionId = s.sessionId,
                        fileId = resolvedItem.id,
                        fileBytesTransferred = fileOffset,
                        sessionTotalTransferred = transferred,
                        chunkIndex = 0,
                        offset = fileOffset
                    )
                }
            }
        } else {
            _currentSession.update {
                it?.copy(
                    transferredBytes = transferred,
                    currentItemName = activeFileName
                )
            }
        }
    }

    fun cancelTransfer() {
        isCancelledFlag = true
        _isPaused.value = false
        activeJob?.cancel()
        lanTransport.stopAdvertising()
        lanTransport.stopDiscovery()
        lanTransport.stopReceiverServer()
        webDropServer.stopServer()
        bluetoothTransport.disconnect()
        internetRelayTransport.close()
        bleBeaconManager.stopBeacon()
        bleBeaconManager.stopScanning()
        multicastGroupManager.stopGroupTransfer()
        wifiAwareTransport.stop()
        wifiDirectManager.teardown()
        hotspotManager.disconnectFromHotspot()
        try {
            CoroutineScope(Dispatchers.IO).launch { upnpPortMapper.closePortMapping() }
        } catch (_: Throwable) {}
        TransferForegroundService.stop(context)
        _currentSession.update { current ->
            if (current != null && current.state != SessionState.COMPLETED && current.state != SessionState.FAILED) {
                current.copy(state = SessionState.CANCELLED)
            } else current
        }
    }

    fun dismissSession() {
        cancelTransfer()
        _currentSession.value = null
    }

    private fun computeItemSha256(item: TransferItem): String? {
        return try {
            val stream = try {
                val uri = item.uri ?: item.uriString.toUri()
                storageManager.openInputStreamAtOffset(uri, 0L)
            } catch (_: Throwable) {
                item.realFilePath?.let { File(it).takeIf { f -> f.exists() }?.inputStream() }
            }
            stream?.use { CryptoManager.computeSha256(it) }
        } catch (t: Throwable) {
            Log.w(TAG, "Unable to precompute SHA-256 for ${item.name}", t)
            null
        }
    }

    /**
     * Resumes an interrupted transfer session using Room byte-level checkpoints.
     * Skips fully completed files and seeks directly to the last checkpoint offset.
     */
    suspend fun resumeInterruptedSession(sessionId: String): Boolean {
        val persistence = persistenceManager ?: return false
        val interrupted = persistence.getSessionWithFiles(sessionId) ?: return false
        val sessionEntity = interrupted.session
        val fileEntities = interrupted.files

        val remainingFiles = fileEntities.filter { it.status != ItemStatus.COMPLETED }
        if (remainingFiles.isEmpty()) {
            persistence.markSessionComplete(sessionId)
            return true
        }

        val peer = PeerDevice(
            id = sessionEntity.peerId,
            name = sessionEntity.peerName,
            hostAddress = sessionEntity.peerAddress,
            port = sessionEntity.peerPort,
            transportType = sessionEntity.transportType
        )

        val itemsToResume = remainingFiles.map { f ->
            TransferItem(
                id = f.fileId,
                name = f.name,
                size = f.size,
                mimeType = f.mimeType,
                uriString = f.localUri ?: "",
                relativePath = f.relativePath,
                checksumSha256 = f.checksumSha256,
                transferredBytes = f.lastCheckpointOffset
            )
        }

        startSendTransfer(peer, itemsToResume)
        return true
    }
}
