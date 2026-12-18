package com.astron.app.ui.screens.settings

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import com.astron.app.BuildConfig
import com.astron.app.R
import com.astron.app.core.model.TransferPriority
import com.astron.app.core.nfc.NfcManager
import com.astron.app.core.util.LocalHapticEngine
import com.astron.app.core.util.NetworkUtils
import com.astron.app.data.PreferencesRepository
import com.astron.app.transport.internet.InternetRelayTransport
import com.astron.app.ui.components.AstronBrandMark
import com.astron.app.ui.components.CosmicStarfield
import com.astron.app.ui.theme.BorderLight
import com.astron.app.ui.theme.CanvasLight
import com.astron.app.ui.theme.CosmicAccent
import com.astron.app.ui.theme.CosmicCyan
import com.astron.app.ui.theme.ErrorAccent
import com.astron.app.ui.theme.LocalAstronColors
import com.astron.app.ui.theme.SurfaceLight
import com.astron.app.ui.theme.SurfaceSubtle
import com.astron.app.ui.theme.TextPrimary
import com.astron.app.ui.theme.TextSecondary

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    onNavigateBack: () -> Unit,
    viewModel: SettingsViewModel = hiltViewModel()
) {
    val deviceName by viewModel.deviceName.collectAsStateWithLifecycle()
    val transferPriority by viewModel.transferPriority.collectAsStateWithLifecycle()
    val autoAccept by viewModel.autoAcceptTrusted.collectAsStateWithLifecycle()
    val haptics by viewModel.hapticsEnabled.collectAsStateWithLifecycle()
    val soundEnabled by viewModel.soundEnabled.collectAsStateWithLifecycle()
    val darkMode by viewModel.darkMode.collectAsStateWithLifecycle()
    val relayHost by viewModel.relayHost.collectAsStateWithLifecycle()
    val relayPort by viewModel.relayPort.collectAsStateWithLifecycle()
    val relayUseTls by viewModel.relayUseTls.collectAsStateWithLifecycle()
    val localIp by viewModel.localIpAddress.collectAsStateWithLifecycle()

    val isDark = LocalAstronColors.current.isDark
    val accent = CosmicAccent
    val hapticEngine = LocalHapticEngine.current
    val switchColors = SwitchDefaults.colors(
        checkedThumbColor = Color.White,
        checkedTrackColor = CosmicCyan,
        checkedBorderColor = CosmicCyan,
        uncheckedThumbColor = if (isDark) Color(0xFF93C5FD) else Color(0xFF64748B),
        uncheckedTrackColor = if (isDark) Color(0xFF162036) else Color(0xFFE2E8F0),
        uncheckedBorderColor = if (isDark) accent.copy(alpha = 0.55f) else Color(0xFF94A3B8)
    )

    var showNameDialog by remember { mutableStateOf(false) }
    var editNameText by remember { mutableStateOf(deviceName) }

    var showPriorityDialog by remember { mutableStateOf(false) }
    var showRelayDialog by remember { mutableStateOf(false) }
    var editRelayHost by remember { mutableStateOf(relayHost) }
    var editRelayPort by remember { mutableStateOf(relayPort.toString()) }
    var editRelayUseTls by remember { mutableStateOf(relayUseTls) }
    var showDiagnosticsDialog by remember { mutableStateOf(false) }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(CanvasLight)
    ) {
        CosmicStarfield(starCount = 25)

        Scaffold(
            containerColor = Color.Transparent,
            modifier = Modifier.windowInsetsPadding(WindowInsets.safeDrawing),
            topBar = {
                TopAppBar(
                    title = { Text(stringResource(R.string.nav_settings), color = TextPrimary, fontWeight = FontWeight.Bold) },
                    navigationIcon = {
                        IconButton(onClick = onNavigateBack) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                contentDescription = stringResource(R.string.btn_back),
                                tint = TextPrimary
                            )
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent)
                )
            }
        ) { padding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .padding(horizontal = 20.dp)
                    .verticalScroll(rememberScrollState())
            ) {
                Spacer(modifier = Modifier.height(10.dp))

            // SECTION 1: DEVICE IDENTITY
            Text(
                text = stringResource(R.string.settings_section_identity),
                color = accent,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 1.sp
            )
            Spacer(modifier = Modifier.height(8.dp))

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(SurfaceLight)
                    .border(1.dp, BorderLight, RoundedCornerShape(16.dp))
                    .clickable(role = Role.Button) {
                        editNameText = deviceName
                        showNameDialog = true
                    }
                    .padding(16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(stringResource(R.string.settings_device_name), color = TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        deviceName,
                        color = accent,
                        fontSize = 13.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Spacer(modifier = Modifier.width(8.dp))
                Icon(Icons.Default.Edit, contentDescription = null, tint = TextSecondary, modifier = Modifier.size(18.dp))
            }

            Spacer(modifier = Modifier.height(24.dp))

            // SECTION 2: TRANSFER PREFERENCES
            Text(
                text = stringResource(R.string.settings_section_strategy),
                color = accent,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 1.sp
            )
            Spacer(modifier = Modifier.height(8.dp))

            // Priority mode selector
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(SurfaceLight)
                    .border(1.dp, BorderLight, RoundedCornerShape(16.dp))
                    .clickable(role = Role.Button) { showPriorityDialog = true }
                    .padding(16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(stringResource(R.string.settings_transfer_priority), color = TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        transferPriority.title,
                        color = accent,
                        fontSize = 13.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Spacer(modifier = Modifier.width(8.dp))
                Icon(Icons.Default.Speed, contentDescription = null, tint = TextSecondary, modifier = Modifier.size(18.dp))
            }

            Spacer(modifier = Modifier.height(10.dp))

            // Auto-accept toggle
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(SurfaceLight)
                    .border(1.dp, BorderLight, RoundedCornerShape(16.dp))
                    .toggleable(
                        value = autoAccept,
                        role = Role.Switch,
                        onValueChange = {
                            hapticEngine?.click()
                            viewModel.setAutoAcceptTrusted(it)
                        }
                    )
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                    Text(stringResource(R.string.settings_auto_accept), color = TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                    Text(stringResource(R.string.settings_auto_accept_sub), color = TextSecondary, fontSize = 12.sp)
                }
                Switch(
                    checked = autoAccept,
                    onCheckedChange = null,
                    colors = switchColors
                )
            }

            Spacer(modifier = Modifier.height(24.dp))

            // SECTION 3: REMOTE INTERNET RELAY
            Text(
                text = stringResource(R.string.settings_section_relay),
                color = accent,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 1.sp
            )
            Spacer(modifier = Modifier.height(8.dp))

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(SurfaceLight)
                    .border(1.dp, BorderLight, RoundedCornerShape(16.dp))
                    .clickable(role = Role.Button) {
                        editRelayHost = relayHost
                        editRelayPort = relayPort.toString()
                        editRelayUseTls = relayUseTls
                        showRelayDialog = true
                    }
                    .padding(16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                    Text(stringResource(R.string.settings_relay_endpoint), color = TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = if (relayHost.isNotBlank()) {
                            "${if (relayUseTls) "wss" else "ws"}://$relayHost:$relayPort"
                        } else {
                            stringResource(R.string.settings_relay_unset)
                        },
                        color = if (relayHost.isNotBlank()) accent else TextSecondary,
                        fontSize = 12.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Icon(Icons.Default.Cloud, contentDescription = null, tint = TextSecondary, modifier = Modifier.size(18.dp))
            }

            Spacer(modifier = Modifier.height(24.dp))

            // SECTION 4: SYSTEM & FEEDBACK
            Text(
                text = stringResource(R.string.settings_section_interaction),
                color = accent,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 1.sp
            )
            Spacer(modifier = Modifier.height(8.dp))

            // Dark Mode toggle
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(SurfaceLight)
                    .border(1.dp, BorderLight, RoundedCornerShape(16.dp))
                    .toggleable(
                        value = darkMode,
                        role = Role.Switch,
                        onValueChange = {
                            hapticEngine?.click()
                            viewModel.setDarkMode(it)
                        }
                    )
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                    Text(stringResource(R.string.settings_dark_theme), color = TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                    Text(stringResource(R.string.settings_dark_theme_sub), color = TextSecondary, fontSize = 12.sp)
                }
                Switch(
                    checked = darkMode,
                    onCheckedChange = null,
                    colors = switchColors
                )
            }

            Spacer(modifier = Modifier.height(10.dp))

            // Haptics toggle
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(SurfaceLight)
                    .border(1.dp, BorderLight, RoundedCornerShape(16.dp))
                    .toggleable(
                        value = haptics,
                        role = Role.Switch,
                        onValueChange = {
                            hapticEngine?.click()
                            viewModel.setHapticsEnabled(it)
                        }
                    )
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                    Text(stringResource(R.string.settings_haptic_feedback), color = TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                    Text(stringResource(R.string.settings_haptic_feedback_sub), color = TextSecondary, fontSize = 12.sp)
                }
                Switch(
                    checked = haptics,
                    onCheckedChange = null,
                    colors = switchColors
                )
            }

            Spacer(modifier = Modifier.height(10.dp))

            // Sound feedback toggle
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(SurfaceLight)
                    .border(1.dp, BorderLight, RoundedCornerShape(16.dp))
                    .toggleable(
                        value = soundEnabled,
                        role = Role.Switch,
                        onValueChange = {
                            hapticEngine?.click()
                            viewModel.setSoundEnabled(it)
                        }
                    )
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                    Text(stringResource(R.string.settings_acoustic_chimes), color = TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                    Text(stringResource(R.string.settings_acoustic_chimes_sub), color = TextSecondary, fontSize = 12.sp)
                }
                Switch(
                    checked = soundEnabled,
                    onCheckedChange = null,
                    colors = switchColors
                )
            }

            Spacer(modifier = Modifier.height(24.dp))

            // SECTION 5: ADVANCED DIAGNOSTICS
            Text(
                text = stringResource(R.string.settings_section_advanced),
                color = accent,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 1.sp
            )
            Spacer(modifier = Modifier.height(8.dp))

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(SurfaceLight)
                    .border(1.dp, BorderLight, RoundedCornerShape(16.dp))
                    .clickable(role = Role.Button) {
                        viewModel.refreshLocalIp()
                        showDiagnosticsDialog = true
                    }
                    .padding(16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                    Text(stringResource(R.string.settings_diagnostics_title), color = TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(stringResource(R.string.settings_diagnostics_sub), color = TextSecondary, fontSize = 12.sp)
                }
                Icon(Icons.Default.BugReport, contentDescription = null, tint = accent, modifier = Modifier.size(18.dp))
            }

            Spacer(modifier = Modifier.height(30.dp))

            // Version info footer with shared circularly framed emblem
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                AstronBrandMark(size = 48.dp)
                Spacer(modifier = Modifier.height(10.dp))
                Text("Astron v${BuildConfig.VERSION_NAME}", color = TextPrimary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                Text(stringResource(R.string.settings_footer_tagline), color = TextSecondary, fontSize = 11.sp)
            }

            Spacer(modifier = Modifier.height(24.dp))
            }
        }
    }

    // Relay Endpoint Dialog
    if (showRelayDialog) {
        val trimmedRelayHost = editRelayHost.trim()
        val nonLoopbackInsecure = !editRelayUseTls &&
            trimmedRelayHost.isNotEmpty() &&
            !InternetRelayTransport.isLoopbackHost(trimmedRelayHost)

        AlertDialog(
            onDismissRequest = { showRelayDialog = false },
            title = { Text(stringResource(R.string.settings_relay_dialog_title), color = TextPrimary) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedTextField(
                        value = editRelayHost,
                        onValueChange = { editRelayHost = it },
                        label = { Text(stringResource(R.string.settings_relay_host_label)) },
                        placeholder = { Text("relay.example.com") },
                        singleLine = true,
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedTextColor = TextPrimary,
                            unfocusedTextColor = TextPrimary,
                            focusedBorderColor = accent,
                            unfocusedBorderColor = BorderLight
                        )
                    )
                    OutlinedTextField(
                        value = editRelayPort,
                        onValueChange = { input -> editRelayPort = input.filter { it.isDigit() }.take(5) },
                        label = { Text(stringResource(R.string.settings_relay_port_label)) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedTextColor = TextPrimary,
                            unfocusedTextColor = TextPrimary,
                            focusedBorderColor = accent,
                            unfocusedBorderColor = BorderLight
                        )
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(SurfaceSubtle)
                            .toggleable(
                                value = editRelayUseTls,
                                role = Role.Switch,
                                onValueChange = { editRelayUseTls = it }
                            )
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                            Text(stringResource(R.string.settings_relay_tls_label), color = TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                            Text(stringResource(R.string.settings_relay_tls_sub), color = TextSecondary, fontSize = 11.sp)
                        }
                        Switch(
                            checked = editRelayUseTls,
                            onCheckedChange = null,
                            colors = switchColors
                        )
                    }
                    if (nonLoopbackInsecure) {
                        Text(
                            text = stringResource(R.string.settings_relay_tls_required_error),
                            color = ErrorAccent,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium
                        )
                    }
                }
            },
            confirmButton = {
                Button(
                    enabled = !nonLoopbackInsecure,
                    onClick = {
                        val parsedPort = editRelayPort.toIntOrNull()?.coerceIn(1, 65535)
                            ?: PreferencesRepository.DEFAULT_RELAY_PORT
                        viewModel.updateRelayEndpoint(trimmedRelayHost, parsedPort, editRelayUseTls)
                        showRelayDialog = false
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = CosmicCyan, contentColor = Color.White)
                ) {
                    Text(stringResource(R.string.settings_save), color = Color.White)
                }
            },
            dismissButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (relayHost.isNotBlank()) {
                        TextButton(onClick = {
                            viewModel.updateRelayEndpoint("", PreferencesRepository.DEFAULT_RELAY_PORT, true)
                            showRelayDialog = false
                        }) {
                            Text(stringResource(R.string.settings_relay_clear), color = TextSecondary)
                        }
                    }
                    TextButton(onClick = { showRelayDialog = false }) {
                        Text(stringResource(R.string.btn_cancel), color = TextSecondary)
                    }
                }
            },
            containerColor = SurfaceLight
        )
    }

    // Edit Name Dialog
    if (showNameDialog) {
        AlertDialog(
            onDismissRequest = { showNameDialog = false },
            title = { Text(stringResource(R.string.settings_device_name), color = TextPrimary) },
            text = {
                OutlinedTextField(
                    value = editNameText,
                    onValueChange = { editNameText = it },
                    singleLine = true,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = TextPrimary,
                        unfocusedTextColor = TextPrimary,
                        focusedBorderColor = CosmicCyan,
                        unfocusedBorderColor = BorderLight
                    )
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        if (editNameText.isNotBlank()) {
                            viewModel.updateDeviceName(editNameText)
                        }
                        showNameDialog = false
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = CosmicCyan, contentColor = Color.White)
                ) {
                    Text(stringResource(R.string.btn_save), color = Color.White)
                }
            },
            dismissButton = {
                TextButton(onClick = { showNameDialog = false }) {
                    Text(stringResource(R.string.btn_cancel), color = TextSecondary)
                }
            },
            containerColor = SurfaceLight
        )
    }

    // Priority Selection Dialog
    if (showPriorityDialog) {
        AlertDialog(
            onDismissRequest = { showPriorityDialog = false },
            title = { Text(stringResource(R.string.settings_transfer_priority_mode), color = TextPrimary) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    TransferPriority.entries.forEach { priority ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(if (priority == transferPriority) accent.copy(alpha = 0.14f) else SurfaceSubtle)
                                .clickable(role = Role.RadioButton) {
                                    viewModel.updateTransferPriority(priority)
                                    showPriorityDialog = false
                                }
                                .padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(priority.title, color = TextPrimary, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                                Text(priority.description, color = TextSecondary, fontSize = 11.sp)
                            }
                            if (priority == transferPriority) {
                                Icon(Icons.Default.Check, contentDescription = "Selected", tint = accent, modifier = Modifier.size(18.dp))
                            }
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { showPriorityDialog = false }) {
                    Text(stringResource(R.string.btn_close), color = TextSecondary)
                }
            },
            containerColor = SurfaceLight
        )
    }

    // Diagnostics Dialog (live hardware & engine state)
    if (showDiagnosticsDialog) {
        val relayEndpointLabel = if (relayHost.isNotBlank()) {
            "${if (relayUseTls) "wss" else "ws"}://$relayHost:$relayPort"
        } else {
            ""
        }
        AlertDialog(
            onDismissRequest = { showDiagnosticsDialog = false },
            title = { Text(stringResource(R.string.settings_diagnostics_title), color = TextPrimary) },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    com.astron.app.ui.screens.home.components.LiveDiagnosticsList(
                        deviceName = deviceName,
                        localIp = localIp,
                        relayEndpoint = relayEndpointLabel,
                        transferPriority = transferPriority
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = { showDiagnosticsDialog = false },
                    colors = ButtonDefaults.buttonColors(containerColor = CosmicCyan, contentColor = Color.White)
                ) {
                    Text(stringResource(R.string.btn_done), color = Color.White)
                }
            },
            containerColor = SurfaceLight
        )
    }
}
