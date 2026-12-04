package com.astron.app.ui.screens.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.astron.app.core.model.TransferHistoryRecord
import com.astron.app.core.util.AppFileManager
import com.astron.app.core.util.NetworkUtils
import com.astron.app.data.HistoryRepository
import com.astron.app.data.PreferencesRepository
import com.astron.app.data.db.TransferPersistenceManager
import com.astron.app.data.db.TransferSessionEntity
import com.astron.app.transfer.TransferEngine
import com.astron.app.transport.TransportOrchestrator
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject

@HiltViewModel
class HomeViewModel @Inject constructor(
    private val preferencesRepository: PreferencesRepository,
    private val historyRepository: HistoryRepository,
    private val persistenceManager: TransferPersistenceManager,
    private val transportOrchestrator: TransportOrchestrator,
    private val transferEngine: TransferEngine
) : ViewModel() {

    val deviceName: StateFlow<String> = preferencesRepository.deviceNameFlow
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = NetworkUtils.getDefaultDeviceName()
        )

    val recentTransfers: StateFlow<List<TransferHistoryRecord>> = historyRepository.historyFlow
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = emptyList()
        )

    val interruptedSessions: StateFlow<List<TransferSessionEntity>> = persistenceManager.observeInterruptedSessions()
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = emptyList()
        )

    private val _localIpAddress = MutableStateFlow<String?>(null)
    val localIpAddress: StateFlow<String?> = _localIpAddress.asStateFlow()

    private val _storageInfo = MutableStateFlow(0L to 0L)
    val storageInfo: StateFlow<Pair<Long, Long>> = _storageInfo.asStateFlow()

    private val _latestReceivedFile = MutableStateFlow<File?>(null)
    val latestReceivedFile: StateFlow<File?> = _latestReceivedFile.asStateFlow()

    init {
        refreshState()
    }

    fun refreshState() {
        viewModelScope.launch {
            val (ip, storage, latest) = withContext(Dispatchers.IO) {
                Triple(
                    NetworkUtils.getLocalIpAddress(),
                    AppFileManager.getStorageInfo(),
                    AppFileManager.getLatestReceivedFile()
                )
            }
            _localIpAddress.value = ip
            _storageInfo.value = storage
            _latestReceivedFile.value = latest
            transportOrchestrator.evaluate()
        }
    }

    fun dismissInterruptedSession(sessionId: String) {
        viewModelScope.launch {
            persistenceManager.deleteSession(sessionId)
        }
    }

    fun resumeInterruptedSession(sessionId: String, onResult: (Boolean) -> Unit) {
        viewModelScope.launch {
            val resumed = transferEngine.resumeInterruptedSession(sessionId)
            onResult(resumed)
        }
    }
}

