package com.astron.app.ui.screens.home.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import com.astron.app.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.astron.app.core.model.TransferPriority
import com.astron.app.core.nfc.NfcManager
import com.astron.app.core.permissions.PermissionManager
import com.astron.app.core.util.NetworkUtils
import com.astron.app.transport.CapabilityDetector
import com.astron.app.transport.lan.LanTransport
import com.astron.app.transport.webdrop.WebDropServer
import com.astron.app.ui.theme.CosmicCyan
import com.astron.app.ui.theme.ErrorAccent
import com.astron.app.ui.theme.SurfaceLight
import com.astron.app.ui.theme.TextPrimary
import com.astron.app.ui.theme.TextSecondary
import com.astron.app.ui.theme.VerifiedAccent

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeDiagnosticsSheet(
    deviceName: String,
    localIp: String?,
    totalStorage: Long,
    freeStorage: Long,
    onDismiss: () -> Unit,
    onNavigateToSettings: () -> Unit,
    onOpenPermissions: (() -> Unit)? = null
) {
    val context = LocalContext.current
    val allPermissionsGranted by produceState(initialValue = false, key1 = context) {
        value = withContext(Dispatchers.IO) {
            runCatching { PermissionManager.hasAllRequiredPermissions(context) }.getOrDefault(false)
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = SurfaceLight,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(24.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.home_diagnostics_title),
                    color = TextPrimary,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold
                )
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(if (localIp != null) VerifiedAccent.copy(alpha = 0.14f) else ErrorAccent.copy(alpha = 0.14f))
                        .border(1.dp, if (localIp != null) VerifiedAccent.copy(alpha = 0.35f) else ErrorAccent.copy(alpha = 0.35f), RoundedCornerShape(999.dp))
                        .padding(horizontal = 10.dp, vertical = 4.dp)
                ) {
                    Text(
                        text = stringResource(if (localIp != null) R.string.home_diagnostics_lan_ready else R.string.home_diagnostics_offline),
                        color = if (localIp != null) VerifiedAccent else ErrorAccent,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
            }

            Spacer(modifier = Modifier.height(18.dp))

            LiveDiagnosticsList(
                deviceName = deviceName,
                localIp = localIp,
                totalStorage = totalStorage,
                freeStorage = freeStorage
            )

            Spacer(modifier = Modifier.height(16.dp))

            if (!allPermissionsGranted && onOpenPermissions != null) {
                OutlinedButton(
                    onClick = {
                        onDismiss()
                        onOpenPermissions()
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(46.dp),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Text(stringResource(R.string.home_diagnostics_configure_perms), color = CosmicCyan, fontWeight = FontWeight.SemiBold)
                }
                Spacer(modifier = Modifier.height(10.dp))
            }

            Button(
                onClick = {
                    onDismiss()
                    onNavigateToSettings()
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp),
                colors = ButtonDefaults.buttonColors(containerColor = CosmicCyan),
                shape = RoundedCornerShape(14.dp)
            ) {
                Text(stringResource(R.string.home_diagnostics_manage_settings), color = Color.White, fontWeight = FontWeight.Bold)
            }

            Spacer(modifier = Modifier.height(16.dp))
        }
    }
}

@Composable
fun LiveDiagnosticsList(
    deviceName: String,
    localIp: String?,
    totalStorage: Long? = null,
    freeStorage: Long? = null,
    relayEndpoint: String? = null,
    transferPriority: TransferPriority? = null
) {
    val context = LocalContext.current
    val capsState by produceState<com.astron.app.transport.DeviceCapabilities?>(initialValue = null, key1 = localIp) {
        value = withContext(Dispatchers.IO) {
            runCatching { CapabilityDetector.refresh(context) }.getOrNull()
        }
    }
    val caps = capsState
    val activeWebDropUrl = WebDropServer.activeDisplayUrl
    val hasHce by produceState(initialValue = false, key1 = context) {
        value = withContext(Dispatchers.IO) {
            runCatching { NfcManager.isHceSupported(context) }.getOrDefault(false)
        }
    }
    val staApConcurrent by produceState(initialValue = false, key1 = context) {
        value = withContext(Dispatchers.IO) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                runCatching { wm?.isStaApConcurrencySupported ?: false }.getOrDefault(false)
            } else false
        }
    }
    val allPermsGranted by produceState(initialValue = false, key1 = context) {
        value = withContext(Dispatchers.IO) {
            runCatching { PermissionManager.hasAllRequiredPermissions(context) }.getOrDefault(false)
        }
    }

    Column(modifier = Modifier.fillMaxWidth()) {
        DiagnosticItem("Device Identity", "$deviceName (${Build.MODEL})")
        DiagnosticItem("Local IPv4 Address", localIp ?: "No active Wi-Fi interface")
        DiagnosticItem("Network Type", caps?.networkType?.name ?: "Checking...")
        DiagnosticItem("LAN Socket Port", "TCP 52737 (ECDH P-256 + AES-256-GCM)")
        DiagnosticItem("Web Drop Server", activeWebDropUrl ?: "Standby (starts on Web Drop screen)")
        if (relayEndpoint != null) {
            DiagnosticItem("Relay Server", relayEndpoint.ifBlank { "Unconfigured" })
        }
        DiagnosticItem("Wi-Fi Direct / Aware", "Direct: ${if (caps?.hasWifiDirect == true) "Supported" else "No"} • Aware: ${if (caps?.hasWifiAware == true) "Supported" else "No"}")
        DiagnosticItem("STA + AP Hotspot", if (staApConcurrent) "Concurrent Supported" else "Single-Radio (Exclusive SoftAP)")
        DiagnosticItem("Bluetooth / BLE / NFC", "BLE: ${if (caps?.hasBle == true) "Supported" else "No"} • NFC HCE: ${if (hasHce) "Active" else if (caps?.hasNfc == true) "Reader Only" else "No"}")
        DiagnosticItem("USB Host / OTG", if (caps?.hasUsbDriveAttached == true) "Drive Mounted" else if (caps?.hasUsbHost == true) "Host Ready (No Drive)" else "Unsupported")
        if (transferPriority != null) {
            val baseChunkKb = LanTransport.getChunkBufferSize(transferPriority) / 1024
            DiagnosticItem("Base Chunk Size", "$baseChunkKb KB (${transferPriority.title})")
        } else {
            DiagnosticItem("Chunk Adaptation", "32 KB – 512 KB (RTT & priority adaptive)")
        }
        DiagnosticItem("Integrity Policy", "SHA-256 Verification (LAN/Optical) • .astron_tmp Atomic Commit")
        DiagnosticItem("Permissions", if (allPermsGranted) "All Core Permissions Granted" else "Some Optional Permissions Pending")
        if (totalStorage != null && freeStorage != null) {
            DiagnosticItem("Storage Remaining", "${NetworkUtils.formatBytes(freeStorage)} free of ${NetworkUtils.formatBytes(totalStorage)}")
        }
    }
}

@Composable
private fun DiagnosticItem(label: String, value: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 5.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            color = TextSecondary,
            fontSize = 12.sp,
            modifier = Modifier.weight(0.42f)
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = value,
            color = TextPrimary,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.weight(0.58f),
            textAlign = TextAlign.End,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
    }
}

