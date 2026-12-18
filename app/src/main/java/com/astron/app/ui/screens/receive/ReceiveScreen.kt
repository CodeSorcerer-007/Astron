package com.astron.app.ui.screens.receive

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material.icons.filled.WifiTethering
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.ui.platform.LocalContext
import com.astron.app.core.nfc.NfcManager
import com.astron.app.core.nfc.NfcPairingPayload
import com.astron.app.core.util.HapticFeedbackManager
import com.astron.app.core.util.NetworkUtils
import com.astron.app.core.util.PairingUtils
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import com.astron.app.R
import com.astron.app.core.model.SessionState
import com.astron.app.core.permissions.PermissionManager
import com.astron.app.ui.components.CosmicStarfield
import com.astron.app.ui.components.IncomingTransferDialog
import com.astron.app.ui.theme.BorderLight
import com.astron.app.ui.theme.CanvasLight
import com.astron.app.ui.theme.CosmicAccent
import com.astron.app.ui.theme.CosmicCyan
import com.astron.app.ui.theme.ErrorAccent
import com.astron.app.ui.theme.SurfaceLight
import com.astron.app.ui.theme.SurfaceSubtle
import com.astron.app.ui.theme.TextPrimary
import com.astron.app.ui.theme.TextSecondary
import com.astron.app.ui.theme.VerifiedAccent

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ReceiveScreen(
    onNavigateBack: () -> Unit,
    onTransferAccepted: () -> Unit,
    viewModel: ReceiveViewModel = hiltViewModel()
) {
    val deviceName by viewModel.deviceName.collectAsStateWithLifecycle()
    val session by viewModel.session.collectAsStateWithLifecycle()
    val pendingManifest by viewModel.pendingManifest.collectAsStateWithLifecycle()
    val qrBitmap by viewModel.qrBitmap.collectAsStateWithLifecycle()
    val isHotspotMode by viewModel.isHotspotMode.collectAsStateWithLifecycle()
    val hotspotConfig by viewModel.hotspotConfig.collectAsStateWithLifecycle()
    val wifiDirectGroup by viewModel.wifiDirectGroup.collectAsStateWithLifecycle()
    val hotspotError by viewModel.hotspotError.collectAsStateWithLifecycle()
    val localIp by viewModel.localIp.collectAsStateWithLifecycle()

    val context = LocalContext.current
    val activity = context as? Activity
    val hapticManager = remember { HapticFeedbackManager(context) }
    val isHceReady = remember { NfcManager.isHceSupported(context) }
    val isNfcReady = remember { NfcManager.isNfcAvailable(context) }
    val accent = CosmicAccent

    val hotspotPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
        if (PermissionManager.hasNearbyWifiPermission(context)) {
            viewModel.clearHotspotError()
            viewModel.toggleHotspotMode()
        } else {
            val permanentlyDenied = activity != null && PermissionManager.getNearbyWifiPermissions().none {
                androidx.core.app.ActivityCompat.shouldShowRequestPermissionRationale(activity, it)
            }
            if (permanentlyDenied) {
                val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.fromParts("package", context.packageName, null)
                }
                try { context.startActivity(intent) } catch (_: Throwable) {}
            } else {
                android.widget.Toast.makeText(
                    context,
                    "Location or Nearby Wi-Fi permission is required for Direct Hotspot",
                    android.widget.Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    LaunchedEffect(Unit) {
        viewModel.startReceiver()
    }

    LaunchedEffect(qrBitmap, isHotspotMode, hotspotConfig, wifiDirectGroup) {
        if (activity != null) {
            val config = hotspotConfig
            val p2pGroup = wifiDirectGroup
            val name = deviceName.ifBlank { NetworkUtils.getDefaultDeviceName() }
            val nfcPayload = when {
                isHotspotMode && config != null -> NfcPairingPayload(
                    deviceName = name,
                    hostIp = config.ipAddress,
                    port = PairingUtils.DEFAULT_PORT,
                    sessionToken = viewModel.pairingToken,
                    transportType = "HOTSPOT",
                    hotspotSsid = config.ssid,
                    hotspotPass = config.passphrase
                )
                p2pGroup != null -> NfcPairingPayload(
                    deviceName = name,
                    hostIp = p2pGroup.goIpAddress,
                    port = PairingUtils.DEFAULT_PORT,
                    sessionToken = viewModel.pairingToken,
                    transportType = "WIFI_DIRECT",
                    hotspotSsid = p2pGroup.groupName,
                    hotspotPass = p2pGroup.passphrase
                )
                else -> NfcPairingPayload(
                    deviceName = name,
                    hostIp = localIp ?: "127.0.0.1",
                    port = PairingUtils.DEFAULT_PORT,
                    sessionToken = viewModel.pairingToken,
                    transportType = "LAN"
                )
            }
            NfcManager.setupNdefPush(activity, nfcPayload)
        }
    }

    BackHandler {
        viewModel.stopReceiver(force = true)
        onNavigateBack()
    }

    DisposableEffect(Unit) {
        onDispose {
            activity?.let { NfcManager.clearNdefPush(it) }
            val state = viewModel.session.value?.state
            if (state != SessionState.TRANSFERRING && state != SessionState.VERIFYING && state != SessionState.COMPLETED) {
                viewModel.stopReceiver(force = false)
            }
        }
    }

    // Auto-navigate to transfer screen when state turns into TRANSFERRING
    LaunchedEffect(session?.state) {
        if (session?.state == SessionState.TRANSFERRING) {
            onTransferAccepted()
        }
    }

    val infiniteTransition = rememberInfiniteTransition(label = "pulse")
    val pulseScale by infiniteTransition.animateFloat(
        initialValue = 0.8f,
        targetValue = 1.35f,
        animationSpec = infiniteRepeatable(
            animation = tween(2400, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "pulseScale"
    )
    val pulseAlpha by infiniteTransition.animateFloat(
        initialValue = 0.5f,
        targetValue = 0f,
        animationSpec = infiniteRepeatable(
            animation = tween(2400, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "pulseAlpha"
    )

    Box(modifier = Modifier.fillMaxSize()) {
        // Cosmic Starfield Background
        CosmicStarfield(starCount = 35)

        Scaffold(
            containerColor = androidx.compose.ui.graphics.Color.Transparent,
            modifier = Modifier.windowInsetsPadding(WindowInsets.safeDrawing),
            topBar = {
                TopAppBar(
                    title = { Text(stringResource(R.string.receive_title), color = TextPrimary, fontWeight = FontWeight.Bold) },
                    navigationIcon = {
                        IconButton(onClick = {
                            viewModel.stopReceiver(force = true)
                            onNavigateBack()
                        }) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                contentDescription = stringResource(R.string.btn_back),
                                tint = TextPrimary
                            )
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = androidx.compose.ui.graphics.Color.Transparent)
                )
            },
            bottomBar = {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp, vertical = 14.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(SurfaceLight)
                            .border(1.dp, BorderLight, RoundedCornerShape(999.dp))
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .background(if (localIp != null) VerifiedAccent else TextSecondary, CircleShape)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "IP: ${localIp ?: "Offline"} • Port: 52737",
                            color = TextSecondary,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium
                        )
                    }
                }
            }
        ) { padding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 10.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Spacer(modifier = Modifier.height(6.dp))

                // Presence Radar Pulse
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier.size(92.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(76.dp)
                            .scale(pulseScale)
                            .background(CosmicCyan.copy(alpha = pulseAlpha), CircleShape)
                    )
                    Box(
                        modifier = Modifier
                            .size(52.dp)
                            .clip(CircleShape)
                            .background(accent.copy(alpha = 0.14f))
                            .border(1.5.dp, accent, CircleShape),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = if (isHotspotMode || wifiDirectGroup != null) Icons.Default.WifiTethering else Icons.Default.Wifi,
                            contentDescription = "Broadcasting Beacon",
                            tint = accent,
                            modifier = Modifier.size(24.dp)
                        )
                    }
                }

                Spacer(modifier = Modifier.height(10.dp))

                Text(
                    text = stringResource(R.string.receive_visible_as, deviceName),
                    color = TextPrimary,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold
                )

                Text(
                    text = when {
                        isHotspotMode -> stringResource(R.string.receive_hotspot_active_desc)
                        wifiDirectGroup != null -> "Wi-Fi Direct Group Active (${wifiDirectGroup!!.groupName})"
                        else -> stringResource(R.string.receive_nearby_discovery)
                    },
                    color = TextSecondary,
                    fontSize = 12.sp,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
                )

                Spacer(modifier = Modifier.height(12.dp))

                // Offline Zero-Router Hotspot Toggle Pill
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(if (isHotspotMode) accent.copy(alpha = 0.15f) else SurfaceLight)
                        .border(1.dp, if (isHotspotMode) accent else BorderLight, RoundedCornerShape(999.dp))
                        .clickable(role = Role.Switch) {
                            if (!isHotspotMode && !PermissionManager.hasNearbyWifiPermission(context)) {
                                hotspotPermissionLauncher.launch(PermissionManager.getNearbyWifiPermissions().toTypedArray())
                            } else {
                                viewModel.toggleHotspotMode()
                            }
                        }
                        .padding(horizontal = 14.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = if (isHotspotMode) Icons.Default.WifiTethering else Icons.Default.Wifi,
                        contentDescription = null,
                        tint = if (isHotspotMode) accent else TextSecondary,
                        modifier = Modifier.size(15.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = if (isHotspotMode) {
                            "Hotspot Mode Active (${hotspotConfig?.ssid ?: "Starting..."})"
                        } else {
                            stringResource(R.string.receive_hotspot_fallback_prompt)
                        },
                        color = if (isHotspotMode) accent else TextPrimary,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                    )
                }

                if (!hotspotError.isNullOrBlank()) {
                    Spacer(modifier = Modifier.height(10.dp))
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(ErrorAccent.copy(alpha = 0.1f))
                            .border(1.dp, ErrorAccent.copy(alpha = 0.35f), RoundedCornerShape(12.dp))
                            .padding(horizontal = 12.dp, vertical = 8.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                imageVector = Icons.Default.WarningAmber,
                                contentDescription = "Hotspot Error",
                                tint = ErrorAccent,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = hotspotError!!,
                                color = TextPrimary,
                                fontSize = 11.sp,
                                modifier = Modifier.weight(1f)
                            )
                            IconButton(
                                onClick = { viewModel.clearHotspotError() },
                                modifier = Modifier.size(24.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Close,
                                    contentDescription = "Dismiss error",
                                    tint = TextSecondary,
                                    modifier = Modifier.size(14.dp)
                                )
                            }
                        }
                        Spacer(modifier = Modifier.height(6.dp))
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (!PermissionManager.hasNearbyWifiPermission(context)) {
                                Text(
                                    text = "Grant Permission",
                                    color = CosmicCyan,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(8.dp))
                                        .clickable(role = Role.Button) {
                                            hotspotPermissionLauncher.launch(
                                                PermissionManager.getNearbyWifiPermissions().toTypedArray()
                                            )
                                        }
                                        .padding(vertical = 4.dp, horizontal = 6.dp)
                                )
                            }
                            Text(
                                text = stringResource(R.string.receive_wifi_direct_fallback),
                                color = accent,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable(role = Role.Button) { viewModel.activateWifiDirectFallback() }
                                    .padding(vertical = 4.dp, horizontal = 6.dp)
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(14.dp))

                // Pairing QR Code Card for Instant Optical/Direct Pairing
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(24.dp))
                        .background(SurfaceLight)
                        .border(1.dp, BorderLight, RoundedCornerShape(24.dp))
                        .padding(18.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        if (qrBitmap != null) {
                            Box(
                                modifier = Modifier
                                    .size(200.dp)
                                    .clip(RoundedCornerShape(16.dp))
                                    .background(androidx.compose.ui.graphics.Color.White)
                                    .border(1.dp, BorderLight, RoundedCornerShape(16.dp))
                                    .padding(6.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Image(
                                    bitmap = qrBitmap!!.asImageBitmap(),
                                    contentDescription = stringResource(R.string.receive_qr_content_desc),
                                    modifier = Modifier.fillMaxSize()
                                )
                            }
                        } else {
                            Box(
                                modifier = Modifier
                                    .size(200.dp)
                                    .background(SurfaceSubtle, RoundedCornerShape(16.dp)),
                                contentAlignment = Alignment.Center
                            ) {
                                com.astron.app.ui.components.CosmicOrbitLoader(
                                    size = 80.dp,
                                    message = stringResource(R.string.receive_generating_qr)
                                )
                            }
                        }

                        Spacer(modifier = Modifier.height(12.dp))

                        Text(
                            text = stringResource(R.string.receive_qr_scan_title),
                            color = accent,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = when {
                                isHotspotMode -> "Sender scans this QR to auto-join hotspot & pair"
                                wifiDirectGroup != null -> "Sender scans this QR to join Wi-Fi Direct group & pair"
                                else -> "Sender scans this QR with their camera to connect directly"
                            },
                            color = TextSecondary,
                            fontSize = 11.sp,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.padding(top = 2.dp)
                        )

                        Spacer(modifier = Modifier.height(6.dp))

                        Text(
                            text = when {
                                isHceReady -> stringResource(R.string.nfc_hce_ready_status)
                                isNfcReady -> stringResource(R.string.nfc_reader_only_status)
                                else -> stringResource(R.string.nfc_unavailable_status)
                            },
                            color = if (isHceReady || isNfcReady) accent else TextSecondary,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            textAlign = TextAlign.Center
                        )
                    }
                }

                Spacer(modifier = Modifier.height(16.dp))
            }
        }

        // Modal dialog for incoming transfer authorization
        pendingManifest?.let { manifest ->
            IncomingTransferDialog(
                manifest = manifest,
                onAccept = {
                    viewModel.acceptIncomingTransfer()
                },
                onDecline = {
                    viewModel.rejectIncomingTransfer()
                },
                securityCode = session?.securityCode
            )
        }
    }
}
