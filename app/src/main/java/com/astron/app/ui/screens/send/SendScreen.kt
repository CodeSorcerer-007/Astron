package com.astron.app.ui.screens.send

import android.app.Activity
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import com.astron.app.core.nfc.NfcManager
import com.astron.app.ui.components.CosmicStarfield
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material.icons.filled.Android
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.NearMe
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.astron.app.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.astron.app.core.model.PeerDevice
import com.astron.app.core.model.TransportType
import com.astron.app.core.util.AppFileManager
import com.astron.app.core.util.NetworkUtils
import com.astron.app.ui.components.AppPickerSheet
import com.astron.app.ui.components.CameraQrScanner
import com.astron.app.ui.components.ProximityRadarSheet
import com.astron.app.ui.theme.BorderLight
import com.astron.app.ui.theme.CanvasLight
import com.astron.app.ui.theme.CosmicAccent
import com.astron.app.ui.theme.CosmicCyan
import com.astron.app.ui.theme.ElectricBlue
import com.astron.app.ui.theme.StellarViolet
import com.astron.app.ui.theme.SurfaceHover
import com.astron.app.ui.theme.SurfaceLight
import com.astron.app.ui.theme.SurfaceSubtle
import com.astron.app.ui.theme.TextPrimary
import com.astron.app.ui.theme.TextSecondary
import java.net.URLDecoder

import com.astron.app.core.util.PairingUtils
import com.astron.app.core.model.TransferItem
import com.google.accompanist.permissions.ExperimentalPermissionsApi
import com.google.accompanist.permissions.isGranted
import com.google.accompanist.permissions.rememberPermissionState

@OptIn(ExperimentalMaterial3Api::class, ExperimentalPermissionsApi::class)
@Composable
fun SendScreen(
    onNavigateBack: () -> Unit,
    onTransferStarted: () -> Unit,
    onNavigateToWebDrop: (List<TransferItem>) -> Unit,
    onNavigateToLightDrop: (List<TransferItem>) -> Unit = {},
    onNavigateToFileBrowser: (() -> Unit)? = null,
    initialUris: List<Uri> = emptyList(),
    initialItems: List<TransferItem> = emptyList(),
    initialNfcPayload: com.astron.app.core.nfc.NfcPairingPayload? = null,
    viewModel: SendViewModel = hiltViewModel()
) {
    val haptic = LocalHapticFeedback.current
    val hapticEngine = com.astron.app.core.util.LocalHapticEngine.current
    val context = LocalContext.current
    val activity = context as? Activity
    val coroutineScope = rememberCoroutineScope()
    val accent = CosmicAccent

    val selectedItems by viewModel.selectedItems.collectAsStateWithLifecycle()
    val discoveredPeers by viewModel.discoveredPeers.collectAsStateWithLifecycle()

    var showRadarSheet by remember { mutableStateOf(false) }
    var showAppPickerSheet by remember { mutableStateOf(false) }
    var showDirectQrScanner by remember { mutableStateOf(false) }
    var previewItem by remember { mutableStateOf<TransferItem?>(null) }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    DisposableEffect(activity) {
        if (activity != null) {
            NfcManager.enableReaderMode(activity) { nfcPayload ->
                viewModel.handleNfcPeer(nfcPayload.toPeerDevice())
                showRadarSheet = true
            }
        }
        onDispose {
            activity?.let { NfcManager.disableReaderMode(it) }
        }
    }

    LaunchedEffect(initialUris) {
        viewModel.initializeWithUris(initialUris)
    }

    LaunchedEffect(initialItems) {
        if (initialItems.isNotEmpty()) {
            viewModel.addTransferItems(initialItems)
            viewModel.startDiscovery()
            showRadarSheet = true
        }
    }

    LaunchedEffect(initialNfcPayload) {
        if (initialNfcPayload != null) {
            val peer = initialNfcPayload.toPeerDevice()
            viewModel.handleNfcPeer(peer)
            showRadarSheet = true
        }
    }

    // Document/File Picker
    val filePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNotEmpty()) {
            viewModel.addUris(uris)
        }
    }

    // Photo/Video Picker
    val photoPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickMultipleVisualMedia()
    ) { uris ->
        if (uris.isNotEmpty()) {
            viewModel.addUris(uris)
        }
    }

    Box(modifier = Modifier.fillMaxSize().background(CanvasLight)) {
        CosmicStarfield(starCount = 35)

        Scaffold(
            containerColor = Color.Transparent,
            modifier = Modifier.windowInsetsPadding(WindowInsets.safeDrawing),
            topBar = {
                TopAppBar(
                    title = { Text(stringResource(R.string.send_title), color = TextPrimary, fontWeight = FontWeight.Bold) },
                    navigationIcon = {
                        IconButton(onClick = onNavigateBack) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                contentDescription = stringResource(R.string.btn_back),
                                tint = TextPrimary
                            )
                        }
                    },
                    actions = {
                        IconButton(onClick = { showDirectQrScanner = true }) {
                            Icon(
                                imageVector = Icons.Default.QrCodeScanner,
                                contentDescription = stringResource(R.string.send_scan_qr_desc),
                                tint = accent
                            )
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent)
                )
            },
            bottomBar = {
                if (selectedItems.isNotEmpty()) {
                    val totalBytes = selectedItems.sumOf { it.size }
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(SurfaceLight)
                            .border(1.dp, BorderLight, RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp))
                            .padding(20.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
        Text(
            text = "${selectedItems.size} ${if (selectedItems.size == 1) "item" else "items"} ready",
            color = TextPrimary,
                                    fontSize = 15.sp,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = NetworkUtils.formatBytes(totalBytes),
                                    color = accent,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }

                            Spacer(modifier = Modifier.width(12.dp))

                            Button(
                                onClick = {
                                    hapticEngine?.heavyClick() ?: haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                    viewModel.startDiscovery()
                                    showRadarSheet = true
                                },
                                shape = RoundedCornerShape(16.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = CosmicCyan,
                                    contentColor = Color.White
                                ),
                                modifier = Modifier.height(48.dp)
                            ) {
                                Icon(Icons.Default.NearMe, contentDescription = stringResource(R.string.btn_send), modifier = Modifier.size(18.dp), tint = Color.White)
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(stringResource(R.string.btn_send), fontWeight = FontWeight.Bold, fontSize = 15.sp, color = Color.White)
                            }
                        }
                    }
                }
            }
        ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 20.dp)
        ) {
            // Built-in God-Tier File Explorer Card
            if (onNavigateToFileBrowser != null) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(
                            androidx.compose.ui.graphics.Brush.horizontalGradient(
                                listOf(CosmicCyan.copy(alpha = 0.15f), StellarViolet.copy(alpha = 0.15f))
                            )
                        )
                        .border(1.dp, CosmicCyan.copy(alpha = 0.4f), RoundedCornerShape(16.dp))
                        .clickable { onNavigateToFileBrowser() }
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        modifier = Modifier.weight(1f),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .size(36.dp)
                                .clip(CircleShape)
                                .background(CosmicCyan.copy(alpha = 0.2f)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Default.Folder,
                                contentDescription = null,
                                tint = CosmicCyan,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                        Spacer(modifier = Modifier.width(12.dp))
                        Column {
                            Text(
                                text = "Built-in File Explorer",
                                color = TextPrimary,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = "Browse, multi-select & preview videos, docs, apps",
                                color = TextSecondary,
                                fontSize = 11.sp
                            )
                        }
                    }
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowForward,
                        contentDescription = "Open explorer",
                        tint = CosmicCyan,
                        modifier = Modifier.size(16.dp)
                    )
                }
                Spacer(modifier = Modifier.height(12.dp))
            }

            // Source Selection Trio: Photos, Files, Apps (APK)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                // Photos & Videos Button
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(16.dp))
                        .background(SurfaceLight)
                        .border(1.dp, BorderLight, RoundedCornerShape(16.dp))
                        .clickable {
                            photoPickerLauncher.launch(
                                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo)
                            )
                        }
                        .padding(vertical = 14.dp, horizontal = 10.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Box(
                        modifier = Modifier
                            .size(38.dp)
                            .clip(CircleShape)
                            .background(CosmicCyan.copy(alpha = 0.1f)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(Icons.Default.PhotoLibrary, contentDescription = null, tint = CosmicCyan, modifier = Modifier.size(20.dp))
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    Text("Photos", color = TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                    Text("Media", color = TextSecondary, fontSize = 11.sp)
                }

                // Any File / Documents Button
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(16.dp))
                        .background(SurfaceLight)
                        .border(1.dp, BorderLight, RoundedCornerShape(16.dp))
                        .clickable {
                            filePickerLauncher.launch(arrayOf("*/*"))
                        }
                        .padding(vertical = 14.dp, horizontal = 10.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Box(
                        modifier = Modifier
                            .size(38.dp)
                            .clip(CircleShape)
                            .background(ElectricBlue.copy(alpha = 0.1f)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(Icons.Default.Folder, contentDescription = null, tint = ElectricBlue, modifier = Modifier.size(20.dp))
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    Text("Files", color = TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                    Text("Docs & Zip", color = TextSecondary, fontSize = 11.sp)
                }

                // Apps (APK) Extractor Button
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(16.dp))
                        .background(SurfaceLight)
                        .border(1.dp, BorderLight, RoundedCornerShape(16.dp))
                        .clickable {
                            showAppPickerSheet = true
                        }
                        .padding(vertical = 14.dp, horizontal = 10.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Box(
                        modifier = Modifier
                            .size(38.dp)
                            .clip(CircleShape)
                            .background(StellarViolet.copy(alpha = 0.1f)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(Icons.Default.Android, contentDescription = null, tint = StellarViolet, modifier = Modifier.size(20.dp))
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    Text("Apps", color = TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                    Text("Extract APK", color = TextSecondary, fontSize = 11.sp)
                }
            }

            Spacer(modifier = Modifier.height(18.dp))

            if (selectedItems.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    contentAlignment = Alignment.Center
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Box(
                            modifier = Modifier
                                .size(64.dp)
                                .clip(CircleShape)
                                .background(SurfaceSubtle)
                                .border(1.dp, BorderLight, CircleShape),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.InsertDriveFile,
                                contentDescription = "No files selected",
                                tint = TextSecondary,
                                modifier = Modifier.size(30.dp)
                            )
                        }
                        Spacer(modifier = Modifier.height(16.dp))
                        Text(
                            text = "No items selected yet",
                            color = TextPrimary,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = "Choose photos, documents, or apps above to send",
                            color = TextSecondary,
                            fontSize = 13.sp
                        )
                    }
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Selected Items (${selectedItems.size})",
                        color = TextPrimary,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = "Clear all",
                        color = CosmicCyan,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.clickable { viewModel.clearItems() }
                    )
                }

                Spacer(modifier = Modifier.height(10.dp))

                LazyColumn(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(selectedItems, key = { it.id }) { item ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(SurfaceLight)
                                .border(1.dp, BorderLight, RoundedCornerShape(14.dp))
                                .clickable { previewItem = item }
                                .padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(38.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(
                                        if (item.mimeType.contains("package-archive"))
                                            StellarViolet.copy(alpha = 0.12f)
                                        else CosmicCyan.copy(alpha = 0.12f)
                                    ),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = if (item.mimeType.contains("package-archive"))
                                        Icons.Default.Android
                                    else
                                        Icons.AutoMirrored.Filled.InsertDriveFile,
                                    contentDescription = item.mimeType,
                                    tint = if (item.mimeType.contains("package-archive")) StellarViolet else CosmicCyan,
                                    modifier = Modifier.size(20.dp)
                                )
                            }

                            Spacer(modifier = Modifier.width(12.dp))

                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = item.name,
                                    color = TextPrimary,
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Spacer(modifier = Modifier.height(2.dp))
                                Text(
                                    text = NetworkUtils.formatBytes(item.size),
                                    color = TextSecondary,
                                    fontSize = 12.sp
                                )
                            }

                            IconButton(
                                onClick = { viewModel.removeItem(item) },
                                modifier = Modifier.size(32.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Close,
                                    contentDescription = "Remove ${item.name}",
                                    tint = TextSecondary,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    // App Picker Sheet
    if (showAppPickerSheet) {
        AppPickerSheet(
            onDismiss = { showAppPickerSheet = false },
            onAppsSelected = { chosenApps ->
                showAppPickerSheet = false
                coroutineScope.launch {
                    val transferItems = withContext(Dispatchers.IO) {
                        chosenApps.map { AppFileManager.appToTransferItem(it, context.cacheDir) }
                    }
                    viewModel.addTransferItems(transferItems)
                }
            }
        )
    }

            // Direct QR Scanner Modal
    if (showDirectQrScanner) {
        val qrCameraPerm = rememberPermissionState(android.Manifest.permission.CAMERA)
        ModalBottomSheet(
            onDismissRequest = { showDirectQrScanner = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = SurfaceLight
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    text = "Scan Receiver's QR Code",
                    color = TextPrimary,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = "Point camera at the receiver's screen to connect instantly",
                    color = TextSecondary,
                    fontSize = 12.sp
                )
                Spacer(modifier = Modifier.height(18.dp))

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(300.dp)
                        .clip(RoundedCornerShape(20.dp))
                        .border(1.dp, BorderLight, RoundedCornerShape(20.dp)),
                    contentAlignment = Alignment.Center
                ) {
                    if (qrCameraPerm.status.isGranted) {
                        CameraQrScanner(
                            modifier = Modifier.fillMaxSize(),
                            onQrScanned = { qrText ->
                                val peer = PairingUtils.parsePairingQr(qrText)
                                if (peer != null && showDirectQrScanner) {
                                    showDirectQrScanner = false
                                    if (selectedItems.isEmpty()) {
                                        viewModel.handleNfcPeer(peer)
                                        android.widget.Toast.makeText(
                                            context,
                                            "Paired with ${peer.name} — choose files to send",
                                            android.widget.Toast.LENGTH_SHORT
                                        ).show()
                                    } else {
                                        viewModel.sendToPeer(peer) {
                                            onTransferStarted()
                                        }
                                    }
                                }
                            }
                        )
                    } else {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            modifier = Modifier.padding(20.dp)
                        ) {
                            Text(
                                text = "Camera permission is required to scan pairing QR codes",
                                color = TextSecondary,
                                fontSize = 13.sp,
                                textAlign = androidx.compose.ui.text.style.TextAlign.Center
                            )
                            Spacer(modifier = Modifier.height(12.dp))
                            Button(
                                onClick = { qrCameraPerm.launchPermissionRequest() },
                                colors = ButtonDefaults.buttonColors(containerColor = CosmicCyan)
                            ) {
                                Text("Grant Camera Permission", color = Color.White, fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(20.dp))
            }
        }
    }

    // Proximity Radar Sheet
    if (showRadarSheet) {
        ModalBottomSheet(
            onDismissRequest = {
                showRadarSheet = false
                viewModel.stopDiscovery()
            },
            sheetState = sheetState,
            containerColor = Color.Transparent,
            dragHandle = null
        ) {
            ProximityRadarSheet(
                discoveredPeers = discoveredPeers,
                onSelectPeer = { peer ->
                    showRadarSheet = false
                    viewModel.stopDiscovery()
                    viewModel.sendToPeer(peer) {
                        onTransferStarted()
                    }
                },
                onWebDropSelected = {
                    showRadarSheet = false
                    viewModel.stopDiscovery()
                    onNavigateToWebDrop(selectedItems)
                },
                onLightDropSelected = {
                    showRadarSheet = false
                    viewModel.stopDiscovery()
                    onNavigateToLightDrop(selectedItems)
                }
            )
        }
        }
    }

    if (previewItem != null) {
        com.astron.app.ui.components.FilePreviewSheet(
            item = previewItem,
            onDismiss = { previewItem = null },
            onSelectToggle = { itemToRemove ->
                viewModel.removeItem(itemToRemove)
                previewItem = null
            },
            isSelected = true
        )
    }
}

