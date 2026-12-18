package com.astron.app.ui.screens.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.astron.app.core.model.TransferPriority
import com.astron.app.core.util.NetworkUtils
import com.astron.app.data.PreferencesRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject

@HiltViewModel
class SettingsViewModel @Inject constructor(
    private val preferencesRepository: PreferencesRepository
) : ViewModel() {

    private val optimisticSeq = AtomicLong(0L)

    private val deviceNamePending = MutableStateFlow<Pair<Long, String>?>(null)
    private val transferPriorityPending = MutableStateFlow<Pair<Long, TransferPriority>?>(null)
    private val autoAcceptPending = MutableStateFlow<Pair<Long, Boolean>?>(null)
    private val hapticsPending = MutableStateFlow<Pair<Long, Boolean>?>(null)
    private val soundPending = MutableStateFlow<Pair<Long, Boolean>?>(null)
    private val darkModePending = MutableStateFlow<Pair<Long, Boolean>?>(null)
    private val relayHostPending = MutableStateFlow<Pair<Long, String>?>(null)
    private val relayPortPending = MutableStateFlow<Pair<Long, Int>?>(null)
    private val relayUseTlsPending = MutableStateFlow<Pair<Long, Boolean>?>(null)

    private fun <T> Flow<T>.withOptimisticOverride(
        pendingFlow: MutableStateFlow<Pair<Long, T>?>,
        initialValue: T
    ): StateFlow<T> = combine(this, pendingFlow) { persisted, pending ->
        pending?.second ?: persisted
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = initialValue
    )

    private inline fun <T> commitOptimistically(
        pendingFlow: MutableStateFlow<Pair<Long, T>?>,
        newValue: T,
        crossinline persist: suspend () -> Unit
    ) {
        val token = optimisticSeq.incrementAndGet()
        pendingFlow.value = token to newValue
        viewModelScope.launch {
            try {
                persist()
            } finally {
                if (pendingFlow.value?.first == token) {
                    pendingFlow.value = null
                }
            }
        }
    }

    val deviceName: StateFlow<String> = preferencesRepository.deviceNameFlow
        .withOptimisticOverride(deviceNamePending, NetworkUtils.getDefaultDeviceName())

    val transferPriority: StateFlow<TransferPriority> = preferencesRepository.transferPriorityFlow
        .withOptimisticOverride(transferPriorityPending, TransferPriority.BALANCED)

    val autoAcceptTrusted: StateFlow<Boolean> = preferencesRepository.autoAcceptTrustedFlow
        .withOptimisticOverride(autoAcceptPending, false)

    val hapticsEnabled: StateFlow<Boolean> = preferencesRepository.hapticsEnabledFlow
        .withOptimisticOverride(hapticsPending, true)

    val soundEnabled: StateFlow<Boolean> = preferencesRepository.soundEnabledFlow
        .withOptimisticOverride(soundPending, true)

    val darkMode: StateFlow<Boolean> = preferencesRepository.darkModeFlow
        .withOptimisticOverride(darkModePending, false)

    val relayHost: StateFlow<String> = preferencesRepository.relayHostFlow
        .withOptimisticOverride(relayHostPending, "")

    val relayPort: StateFlow<Int> = preferencesRepository.relayPortFlow
        .withOptimisticOverride(relayPortPending, PreferencesRepository.DEFAULT_RELAY_PORT)

    val relayUseTls: StateFlow<Boolean> = preferencesRepository.relayUseTlsFlow
        .withOptimisticOverride(relayUseTlsPending, true)

    private val _localIpAddress = MutableStateFlow<String?>(null)
    val localIpAddress: StateFlow<String?> = _localIpAddress.asStateFlow()

    init {
        refreshLocalIp()
    }

    fun refreshLocalIp() {
        viewModelScope.launch(Dispatchers.IO) {
            _localIpAddress.value = NetworkUtils.getLocalIpAddress()
        }
    }

    fun updateDeviceName(name: String) {
        commitOptimistically(deviceNamePending, name) {
            preferencesRepository.setDeviceName(name)
        }
    }

    fun updateTransferPriority(priority: TransferPriority) {
        commitOptimistically(transferPriorityPending, priority) {
            preferencesRepository.setTransferPriority(priority)
        }
    }

    fun setAutoAcceptTrusted(enabled: Boolean) {
        commitOptimistically(autoAcceptPending, enabled) {
            preferencesRepository.setAutoAcceptTrusted(enabled)
        }
    }

    fun setHapticsEnabled(enabled: Boolean) {
        commitOptimistically(hapticsPending, enabled) {
            preferencesRepository.setHapticsEnabled(enabled)
        }
    }

    fun setSoundEnabled(enabled: Boolean) {
        commitOptimistically(soundPending, enabled) {
            preferencesRepository.setSoundEnabled(enabled)
        }
    }

    fun setDarkMode(enabled: Boolean) {
        commitOptimistically(darkModePending, enabled) {
            preferencesRepository.setDarkMode(enabled)
        }
    }

    fun updateRelayEndpoint(host: String, port: Int, useTls: Boolean = true) {
        val hostToken = optimisticSeq.incrementAndGet()
        val portToken = optimisticSeq.incrementAndGet()
        val tlsToken = optimisticSeq.incrementAndGet()
        relayHostPending.value = hostToken to host
        relayPortPending.value = portToken to port
        relayUseTlsPending.value = tlsToken to useTls
        viewModelScope.launch {
            try {
                preferencesRepository.setRelayEndpoint(host, port, useTls)
            } finally {
                if (relayHostPending.value?.first == hostToken) relayHostPending.value = null
                if (relayPortPending.value?.first == portToken) relayPortPending.value = null
                if (relayUseTlsPending.value?.first == tlsToken) relayUseTlsPending.value = null
            }
        }
    }
}
