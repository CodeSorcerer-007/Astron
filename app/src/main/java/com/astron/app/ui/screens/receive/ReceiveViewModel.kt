package com.astron.app.ui.screens.receive

import android.graphics.Bitmap
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.astron.app.core.model.SessionState
import com.astron.app.core.model.TransferManifest
import com.astron.app.core.model.TransferSession
import com.astron.app.core.security.CryptoManager
import com.astron.app.core.util.NetworkUtils
import com.astron.app.core.util.PairingUtils
import com.astron.app.core.util.QrCodeGenerator
import com.astron.app.data.PreferencesRepository
import com.astron.app.transfer.TransferEngine
import com.astron.app.transport.hotspot.HotspotConfig
import com.astron.app.transport.p2p.WifiDirectState
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

@HiltViewModel
class ReceiveViewModel @Inject constructor(
    private val transferEngine: TransferEngine,
    private val preferencesRepository: PreferencesRepository
) : ViewModel() {

    val deviceName: StateFlow<String> = preferencesRepository.deviceNameFlow
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = NetworkUtils.getDefaultDeviceName()
        )

    val session: StateFlow<TransferSession?> = transferEngine.currentSession

    private val _pendingManifest = MutableStateFlow<TransferManifest?>(null)
    val pendingManifest: StateFlow<TransferManifest?> = _pendingManifest.asStateFlow()

    private var approvalDeferred: CompletableDeferred<Boolean>? = null

    private val initialIp = runCatching { NetworkUtils.getLocalIpAddress() }.getOrNull()

    val pairingToken: String = CryptoManager.generateSessionToken(12)

    private val _qrBitmap = MutableStateFlow<Bitmap?>(
        try {
            QrCodeGenerator.generateQrBitmap(
                PairingUtils.createPairingQr(
                    name = NetworkUtils.getDefaultDeviceName(),
                    ip = initialIp ?: "127.0.0.1",
                    port = PairingUtils.DEFAULT_PORT,
                    pairingToken = pairingToken
                ),
                size = 320
            )
        } catch (_: Throwable) {
            null
        }
    )
    val qrBitmap: StateFlow<Bitmap?> = _qrBitmap.asStateFlow()

    private val _isHotspotMode = MutableStateFlow(false)
    val isHotspotMode: StateFlow<Boolean> = _isHotspotMode.asStateFlow()

    private val _hotspotError = MutableStateFlow<String?>(null)
    val hotspotError: StateFlow<String?> = _hotspotError.asStateFlow()

    val hotspotConfig: StateFlow<HotspotConfig?> = transferEngine.hotspotManager.hotspotConfig

    private val _wifiDirectGroup = MutableStateFlow<WifiDirectState.GroupCreated?>(null)
    val wifiDirectGroup: StateFlow<WifiDirectState.GroupCreated?> = _wifiDirectGroup.asStateFlow()

    private val _localIp = MutableStateFlow<String?>(initialIp)
    val localIp: StateFlow<String?> = _localIp.asStateFlow()

    private suspend fun resolveCurrentIp(): String? = when {
        _isHotspotMode.value -> hotspotConfig.value?.ipAddress ?: "192.168.43.1"
        _wifiDirectGroup.value != null -> _wifiDirectGroup.value?.goIpAddress ?: "192.168.49.1"
        else -> withContext(Dispatchers.IO) { NetworkUtils.getLocalIpAddress() }
    }

    init {
        generateQr()
        viewModelScope.launch {
            deviceName.collect {
                generateQr()
            }
        }
        viewModelScope.launch {
            hotspotConfig.collect {
                generateQr()
            }
        }
    }

    fun startReceiver() {
        val currentState = session.value?.state
        if (currentState == SessionState.TRANSFERRING || currentState == SessionState.VERIFYING) {
            // Already actively receiving a transfer - do not interrupt or reset session
            return
        }
        transferEngine.onIncomingTransferPrompt = { manifest ->
            val deferred = CompletableDeferred<Boolean>()
            _pendingManifest.value = manifest
            approvalDeferred = deferred
            val approved = deferred.await()
            _pendingManifest.value = null
            approvalDeferred = null
            approved
        }
        transferEngine.startReceiverMode()
        generateQr()
    }

    fun toggleHotspotMode() {
        val next = !_isHotspotMode.value
        _hotspotError.value = null
        _wifiDirectGroup.value = null
        if (next) {
            _isHotspotMode.value = true
            viewModelScope.launch {
                // Release P2P / NAN interfaces first so single-concurrency Wi-Fi chips allow SoftAP
                withContext(Dispatchers.IO) {
                    transferEngine.prepareForDirectHotspot()
                }
                delay(180)
                transferEngine.hotspotManager.startLocalHotspot(
                    onStarted = {
                        _hotspotError.value = null
                        generateQr()
                    },
                    onFailed = { reason ->
                        _isHotspotMode.value = false
                        _hotspotError.value = reason
                        transferEngine.resumeAwareAndDiscoveryAfterHotspot()
                        generateQr()
                    }
                )
            }
        } else {
            _isHotspotMode.value = false
            transferEngine.hotspotManager.stopLocalHotspot()
            transferEngine.resumeAwareAndDiscoveryAfterHotspot()
            generateQr()
        }
    }

    fun activateWifiDirectFallback() {
        _hotspotError.value = null
        _isHotspotMode.value = false
        transferEngine.hotspotManager.stopLocalHotspot()
        transferEngine.wifiAwareTransport.stop()
        transferEngine.wifiDirectManager.createAutonomousGroup(
            onCreated = { created ->
                _wifiDirectGroup.value = created
                generateQr()
            },
            onError = { err ->
                _hotspotError.value = err
                generateQr()
            }
        )
    }

    fun clearHotspotError() {
        _hotspotError.value = null
    }

    fun generateQr() {
        viewModelScope.launch(Dispatchers.IO) {
            val name = deviceName.value.ifBlank { NetworkUtils.getDefaultDeviceName() }
            val resolvedIp = resolveCurrentIp()
            _localIp.value = resolvedIp
            val ip = resolvedIp ?: "127.0.0.1"
            val config = hotspotConfig.value
            val directGroup = _wifiDirectGroup.value

            val payload = when {
                _isHotspotMode.value && config != null -> {
                    PairingUtils.createPairingQr(
                        name = name,
                        ip = config.ipAddress,
                        port = PairingUtils.DEFAULT_PORT,
                        hotspotSsid = config.ssid,
                        hotspotPass = config.passphrase,
                        pairingToken = pairingToken
                    )
                }
                directGroup != null -> {
                    PairingUtils.createPairingQr(
                        name = name,
                        ip = directGroup.goIpAddress,
                        port = PairingUtils.DEFAULT_PORT,
                        hotspotSsid = directGroup.groupName,
                        hotspotPass = directGroup.passphrase,
                        pairingToken = pairingToken
                    )
                }
                else -> {
                    PairingUtils.createPairingQr(
                        name = name,
                        ip = ip,
                        port = PairingUtils.DEFAULT_PORT,
                        pairingToken = pairingToken
                    )
                }
            }
            _qrBitmap.value = try {
                QrCodeGenerator.generateQrBitmap(payload, size = 320)
            } catch (_: Throwable) {
                null
            }
        }
    }

    fun acceptIncomingTransfer() {
        approvalDeferred?.complete(true)
    }

    fun rejectIncomingTransfer() {
        approvalDeferred?.complete(false)
    }

    fun stopReceiver(force: Boolean = false) {
        val currentState = session.value?.state
        if (!force && (currentState == SessionState.TRANSFERRING || currentState == SessionState.VERIFYING || currentState == SessionState.COMPLETED)) {
            // Transfer is in progress or completed, do not cancel or teardown
            return
        }
        approvalDeferred?.complete(false)
        approvalDeferred = null
        _pendingManifest.value = null
        transferEngine.onIncomingTransferPrompt = null
        if (currentState != SessionState.COMPLETED && currentState != SessionState.FAILED) {
            transferEngine.cancelTransfer()
        }
        transferEngine.lanTransport.stopAdvertising()
        transferEngine.lanTransport.stopReceiverServer()
        if (_isHotspotMode.value) {
            transferEngine.hotspotManager.stopLocalHotspot()
            _isHotspotMode.value = false
        }
        if (_wifiDirectGroup.value != null) {
            transferEngine.wifiDirectManager.teardown()
            _wifiDirectGroup.value = null
        }
    }

    override fun onCleared() {
        super.onCleared()
        stopReceiver(force = false)
    }
}
