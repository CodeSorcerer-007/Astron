package com.astron.app.ui.screens.lightdrop

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.astron.app.core.model.TransferItem
import com.astron.app.core.security.CryptoManager
import com.astron.app.core.storage.StorageManager
import com.astron.app.core.util.AstronLog
import com.astron.app.transport.lightdrop.LightDropManager
import com.astron.app.transport.lightdrop.OpticalDensity
import com.astron.app.transport.lightdrop.OpticalFrame
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject

@HiltViewModel
class LightDropViewModel @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val lightDropManager: LightDropManager,
    private val storageManager: StorageManager
) : ViewModel() {

    private val _selectedTab = MutableStateFlow(0)
    val selectedTab: StateFlow<Int> = _selectedTab.asStateFlow()

    private val _fps = MutableStateFlow(12f)
    val fps: StateFlow<Float> = _fps.asStateFlow()

    private val _density = MutableStateFlow(OpticalDensity.BALANCED)
    val density: StateFlow<OpticalDensity> = _density.asStateFlow()

    private val _frames = MutableStateFlow<List<OpticalFrame>>(emptyList())
    val frames: StateFlow<List<OpticalFrame>> = _frames.asStateFlow()

    private val _currentFrameIndex = MutableStateFlow(0)
    val currentFrameIndex: StateFlow<Int> = _currentFrameIndex.asStateFlow()

    private val _currentFrameBitmap = MutableStateFlow<Bitmap?>(null)
    val currentFrameBitmap: StateFlow<Bitmap?> = _currentFrameBitmap.asStateFlow()

    private val _activeFileName = MutableStateFlow<String?>("Air-Gapped Zero-Radio Demo.txt")
    val activeFileName: StateFlow<String?> = _activeFileName.asStateFlow()

    private val _transmitError = MutableStateFlow<String?>(null)
    val transmitError: StateFlow<String?> = _transmitError.asStateFlow()

    private val _isTransmitting = MutableStateFlow(false)
    val isTransmitting: StateFlow<Boolean> = _isTransmitting.asStateFlow()

    private val _receivedFrames = MutableStateFlow<Map<Int, OpticalFrame>>(emptyMap())
    val receivedFrames: StateFlow<Map<Int, OpticalFrame>> = _receivedFrames.asStateFlow()

    private val _totalFramesExpected = MutableStateFlow(0)
    val totalFramesExpected: StateFlow<Int> = _totalFramesExpected.asStateFlow()

    private val _completedFile = MutableStateFlow<File?>(null)
    val completedFile: StateFlow<File?> = _completedFile.asStateFlow()

    private val _isShaVerified = MutableStateFlow(false)
    val isShaVerified: StateFlow<Boolean> = _isShaVerified.asStateFlow()

    private val _verificationError = MutableStateFlow<String?>(null)
    val verificationError: StateFlow<String?> = _verificationError.asStateFlow()

    private var currentActiveFile: File? = null
    private var currentActiveItem: TransferItem? = null
    private var transmitJob: Job? = null
    private var prepareJob: Job? = null
    private var assembleJob: Job? = null
    private var activeRxSessionId: Int? = null

    init {
        prepareDemoData()
    }

    fun selectTab(tab: Int) {
        _selectedTab.value = tab
    }

    fun setFps(newFps: Float) {
        _fps.value = newFps
    }

    fun setDensity(newDensity: OpticalDensity) {
        _density.value = newDensity
        val item = currentActiveItem
        val file = currentActiveFile
        if (item != null) {
            prepareTransferItem(item)
        } else if (file != null) {
            prepareFile(file)
        } else {
            prepareDemoData()
        }
    }

    fun prepareDemoData() {
        currentActiveFile = null
        currentActiveItem = null
        _transmitError.value = null
        _activeFileName.value = "Air-Gapped Zero-Radio Demo.txt"
        prepareJob?.cancel()
        prepareJob = viewModelScope.launch {
            val (generatedFrames, firstBitmap) = withContext(Dispatchers.Default) {
                val demoPayload = "Astron Optical LightDrop — Ultra-secure air-gapped zero-radio transfer protocol. SHA-256 verified.".toByteArray()
                val generated = lightDropManager.encodeBytesToFrames(demoPayload, density = _density.value, fileName = "demo.txt")
                val bmp = generated.firstOrNull()?.let { lightDropManager.renderFrameBitmap(it) }
                generated to bmp
            }
            _frames.value = generatedFrames
            _currentFrameIndex.value = 0
            _currentFrameBitmap.value = firstBitmap
        }
    }

    fun prepareFile(file: File) {
        currentActiveFile = file
        currentActiveItem = null
        _transmitError.value = null
        _activeFileName.value = file.name
        prepareJob?.cancel()
        prepareJob = viewModelScope.launch {
            try {
                val (generatedFrames, firstBitmap) = withContext(Dispatchers.IO) {
                    val generated = lightDropManager.encodeFileToFrames(file, density = _density.value, fileName = file.name)
                    val bmp = generated.firstOrNull()?.let {
                        withContext(Dispatchers.Default) { lightDropManager.renderFrameBitmap(it) }
                    }
                    generated to bmp
                }
                _frames.value = generatedFrames
                _currentFrameIndex.value = 0
                _currentFrameBitmap.value = firstBitmap
            } catch (t: Throwable) {
                AstronLog.e("LightDropVM", "Error preparing optical file", t)
                _frames.value = emptyList()
                _currentFrameBitmap.value = null
                _transmitError.value = t.message ?: "Unable to prepare file for Light Drop"
            }
        }
    }

    fun prepareTransferItem(item: TransferItem) {
        currentActiveItem = item
        currentActiveFile = item.realFilePath?.let { File(it) }
        _transmitError.value = null
        _activeFileName.value = item.name
        prepareJob?.cancel()

        if (item.size > LightDropManager.MAX_OPTICAL_FILE_SIZE) {
            _frames.value = emptyList()
            _currentFrameBitmap.value = null
            _transmitError.value = "File exceeds the 5 MB Light Drop optical transfer limit"
            return
        }

        prepareJob = viewModelScope.launch {
            try {
                val (generated, firstBitmap) = withContext(Dispatchers.IO) {
                    val stream = when {
                        item.uri != null -> context.contentResolver.openInputStream(item.uri!!)
                        item.realFilePath != null -> File(item.realFilePath!!).takeIf { it.exists() }?.inputStream()
                        else -> null
                    } ?: throw IllegalStateException("Unable to open ${item.name}")

                    val encoded = lightDropManager.encodeStreamToFrames(
                        inputStream = stream,
                        density = _density.value,
                        fileName = item.name
                    )
                    val bmp = encoded.firstOrNull()?.let {
                        withContext(Dispatchers.Default) { lightDropManager.renderFrameBitmap(it) }
                    }
                    encoded to bmp
                }
                _frames.value = generated
                _currentFrameIndex.value = 0
                _currentFrameBitmap.value = firstBitmap
            } catch (t: Throwable) {
                AstronLog.e("LightDropVM", "Error preparing transfer item", t)
                _frames.value = emptyList()
                _currentFrameBitmap.value = null
                _transmitError.value = t.message ?: "Unable to prepare item for Light Drop"
            }
        }
    }

    fun prepareFiles(items: List<TransferItem>) {
        if (items.isNotEmpty()) {
            prepareTransferItem(items.first())
        }
    }

    fun preparePickedUri(uri: Uri) {
        viewModelScope.launch {
            try {
                val item = withContext(Dispatchers.IO) { storageManager.queryTransferItem(uri) }
                prepareTransferItem(item)
            } catch (t: Throwable) {
                AstronLog.e("LightDropVM", "Error preparing picked uri", t)
                _transmitError.value = t.message ?: "Unable to inspect selected file"
            }
        }
    }

    fun startTransmission() {
        if (_frames.value.isEmpty() && _transmitError.value == null) prepareDemoData()
        _isTransmitting.value = true
        transmitJob?.cancel()
        transmitJob = viewModelScope.launch {
            while (isActive && _isTransmitting.value) {
                val currentFrames = _frames.value
                if (currentFrames.isEmpty()) {
                    delay(100L)
                    continue
                }
                val delayMs = (1000f / _fps.value).toLong().coerceIn(10L, 500L)
                delay(delayMs)
                val nextIdx = (_currentFrameIndex.value + 1) % currentFrames.size
                val rendered = withContext(Dispatchers.Default) {
                    lightDropManager.renderFrameBitmap(currentFrames[nextIdx])
                }
                _currentFrameIndex.value = nextIdx
                _currentFrameBitmap.value = rendered
            }
        }
    }

    fun stopTransmission() {
        _isTransmitting.value = false
        transmitJob?.cancel()
    }

    fun onFrameScanned(rawString: String) {
        if (_completedFile.value != null || assembleJob?.isActive == true) return
        val frame = lightDropManager.parseFrame(rawString) ?: return
        if (frame.totalFrames <= 0 || frame.frameIndex !in 0 until frame.totalFrames) return

        val lockedSession = activeRxSessionId
        if (lockedSession == null) {
            activeRxSessionId = frame.sessionId
            _totalFramesExpected.value = frame.totalFrames
        } else if (frame.sessionId != lockedSession || frame.totalFrames != _totalFramesExpected.value) {
            return
        }

        val expectedTotal = _totalFramesExpected.value
        _receivedFrames.update { current ->
            if (current.containsKey(frame.frameIndex)) current
            else current + (frame.frameIndex to frame)
        }

        if (expectedTotal > 0 && _receivedFrames.value.size == expectedTotal && _completedFile.value == null) {
            assembleReceivedFile(expectedTotal)
        }
    }

    fun getMissingFrames(): List<Int> {
        val total = _totalFramesExpected.value
        if (total <= 0) return emptyList()
        val received = _receivedFrames.value.keys
        return (0 until total).filter { !received.contains(it) }
    }

    private fun assembleReceivedFile(expectedTotal: Int) {
        if (assembleJob?.isActive == true) return
        val capturedFrames = _receivedFrames.value
        assembleJob = viewModelScope.launch {
            var stagingFile: File? = null
            try {
                val (verifiedFile, errorMsg) = withContext(Dispatchers.IO) {
                    val sortedFrames = (0 until expectedTotal).map { idx ->
                        capturedFrames[idx] ?: error("Missing frame #$idx")
                    }
                    val detectedName = sortedFrames.firstOrNull { !it.fileName.isNullOrBlank() }?.fileName
                        ?: "lightdrop_${System.currentTimeMillis()}.bin"
                    val expectedSha = sortedFrames.firstOrNull { !it.fileSha256.isNullOrBlank() }?.fileSha256
                    val target = storageManager.createDestinationFile(detectedName)
                    val staging = storageManager.getStagingFile(target)
                    stagingFile = staging
                    staging.parentFile?.mkdirs()
                    if (staging.exists()) staging.delete()

                    staging.outputStream().buffered().use { fos ->
                        for (f in sortedFrames) {
                            fos.write(f.payload)
                        }
                        fos.flush()
                    }

                    if (expectedSha.isNullOrBlank()) {
                        staging.delete()
                        null to "Missing SHA-256 digest in frame 0 — transfer rejected"
                    } else {
                        val actualSha = staging.inputStream().use { CryptoManager.computeSha256(it) }
                        if (CryptoManager.constantTimeEquals(actualSha.lowercase(), expectedSha.lowercase())) {
                            val committed = storageManager.commitStagingFile(staging, target)
                            stagingFile = null
                            committed to null
                        } else {
                            staging.delete()
                            null to "SHA-256 verification failed — corrupted optical frames discarded"
                        }
                    }
                }
                if (verifiedFile != null) {
                    _isShaVerified.value = true
                    _verificationError.value = null
                    _completedFile.value = verifiedFile
                } else {
                    _isShaVerified.value = false
                    _verificationError.value = errorMsg
                }
            } catch (t: Throwable) {
                stagingFile?.delete()
                AstronLog.e("LightDropVM", "Failed assembling optical frames", t)
                _verificationError.value = t.message ?: "Failed assembling optical frames"
            }
        }
    }

    fun resetReceiver() {
        assembleJob?.cancel()
        activeRxSessionId = null
        _receivedFrames.value = emptyMap()
        _totalFramesExpected.value = 0
        _completedFile.value = null
        _isShaVerified.value = false
        _verificationError.value = null
    }

    override fun onCleared() {
        super.onCleared()
        prepareJob?.cancel()
        assembleJob?.cancel()
        stopTransmission()
    }
}
