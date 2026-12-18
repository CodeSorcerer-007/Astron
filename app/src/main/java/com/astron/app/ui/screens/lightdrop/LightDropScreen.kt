package com.astron.app.ui.screens.lightdrop

import android.Manifest
import android.graphics.Bitmap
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
import androidx.compose.material.icons.automirrored.filled.ScreenShare
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.FlashOn
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.WarningAmber
import com.astron.app.core.model.TransferItem
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.astron.app.R
import com.astron.app.transport.lightdrop.OpticalDensity
import com.astron.app.ui.components.CameraQrScanner
import com.astron.app.ui.components.CosmicStarfield
import com.astron.app.ui.theme.BorderLight
import com.astron.app.ui.theme.CanvasLight
import com.astron.app.ui.theme.CosmicAccent
import com.astron.app.ui.theme.CosmicCyan
import com.astron.app.ui.theme.CrimsonError
import com.astron.app.ui.theme.EmeraldVerified
import com.astron.app.ui.theme.SolarGold
import com.astron.app.ui.theme.StellarViolet
import com.astron.app.ui.theme.SurfaceHover
import com.astron.app.ui.theme.SurfaceLight
import com.astron.app.ui.theme.SurfaceSubtle
import com.astron.app.ui.theme.TextPrimary
import com.astron.app.ui.theme.TextSecondary
import com.google.accompanist.permissions.ExperimentalPermissionsApi
import com.google.accompanist.permissions.isGranted
import com.google.accompanist.permissions.rememberPermissionState

@OptIn(ExperimentalMaterial3Api::class, ExperimentalPermissionsApi::class)
@Composable
fun LightDropScreen(
    onNavigateBack: () -> Unit,
    sharedFiles: List<TransferItem> = emptyList(),
    viewModel: LightDropViewModel = hiltViewModel()
) {
    val selectedTab by viewModel.selectedTab.collectAsStateWithLifecycle()
    val cameraPermissionState = rememberPermissionState(Manifest.permission.CAMERA)
    val accent = CosmicAccent

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(CanvasLight)
    ) {
        CosmicStarfield(starCount = 35)

        Scaffold(
            containerColor = Color.Transparent,
            modifier = Modifier.windowInsetsPadding(WindowInsets.safeDrawing),
            topBar = {
                TopAppBar(
                    title = { Text(stringResource(R.string.lightdrop_title), color = TextPrimary, fontWeight = FontWeight.Bold) },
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
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 10.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                // Tab Selector
                PrimaryTabRow(
                    selectedTabIndex = selectedTab,
                    containerColor = SurfaceLight,
                    contentColor = accent,
                    modifier = Modifier
                        .clip(RoundedCornerShape(16.dp))
                        .border(1.dp, BorderLight, RoundedCornerShape(16.dp))
                ) {
                    Tab(
                        selected = selectedTab == 0,
                        onClick = { viewModel.selectTab(0) },
                        text = { Text(stringResource(R.string.lightdrop_tab_transmit), fontWeight = FontWeight.Bold, fontSize = 13.sp) },
                        icon = { Icon(Icons.AutoMirrored.Filled.ScreenShare, contentDescription = "Transmit screen mode", modifier = Modifier.size(18.dp)) }
                    )
                    Tab(
                        selected = selectedTab == 1,
                        onClick = { viewModel.selectTab(1) },
                        text = { Text(stringResource(R.string.lightdrop_tab_receive), fontWeight = FontWeight.Bold, fontSize = 13.sp) },
                        icon = { Icon(Icons.Default.CameraAlt, contentDescription = "Receive camera mode", modifier = Modifier.size(18.dp)) }
                    )
                }

                Spacer(modifier = Modifier.height(18.dp))

                if (selectedTab == 0) {
                    TransmitOpticalView(viewModel, sharedFiles)
                } else {
                    if (!cameraPermissionState.status.isGranted) {
                        CameraPermissionGate(onRequestPermission = { cameraPermissionState.launchPermissionRequest() })
                    } else {
                        ReceiveOpticalView(viewModel)
                    }
                }
            }
        }
    }
}

@Composable
fun CameraPermissionGate(onRequestPermission: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .background(SurfaceLight)
            .border(1.dp, BorderLight, RoundedCornerShape(20.dp))
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Box(
            modifier = Modifier
                .size(56.dp)
                .clip(CircleShape)
                .background(CosmicCyan.copy(alpha = 0.12f)),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Default.Security,
                contentDescription = "Camera permission icon",
                tint = CosmicCyan,
                modifier = Modifier.size(28.dp)
            )
        }
        Spacer(modifier = Modifier.height(16.dp))
        Text(
            text = stringResource(R.string.lightdrop_camera_required),
            color = TextPrimary,
            fontSize = 17.sp,
            fontWeight = FontWeight.Bold
        )
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = "Light Drop uses your device's camera to scan and decode high-speed optical QR frame sequences without Wi-Fi, cellular, or Bluetooth.",
            color = TextSecondary,
            fontSize = 12.sp,
            textAlign = TextAlign.Center
        )
        Spacer(modifier = Modifier.height(20.dp))
        Button(
            onClick = onRequestPermission,
            colors = ButtonDefaults.buttonColors(containerColor = CosmicCyan),
            shape = RoundedCornerShape(12.dp)
        ) {
            Text(stringResource(R.string.lightdrop_grant_camera), color = Color.White, fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
fun TransmitOpticalView(
    viewModel: LightDropViewModel,
    sharedFiles: List<TransferItem> = emptyList()
) {
    val frames by viewModel.frames.collectAsStateWithLifecycle()
    val currentFrameIndex by viewModel.currentFrameIndex.collectAsStateWithLifecycle()
    val currentBitmap by viewModel.currentFrameBitmap.collectAsStateWithLifecycle()
    val fps by viewModel.fps.collectAsStateWithLifecycle()
    val density by viewModel.density.collectAsStateWithLifecycle()
    val activeFileName by viewModel.activeFileName.collectAsStateWithLifecycle()
    val transmitError by viewModel.transmitError.collectAsStateWithLifecycle()

    val filePickerLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
        contract = androidx.activity.result.contract.ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            viewModel.preparePickedUri(uri)
        }
    }

    LaunchedEffect(sharedFiles) {
        if (sharedFiles.isNotEmpty()) {
            viewModel.prepareFiles(sharedFiles)
        } else if (viewModel.frames.value.isEmpty()) {
            viewModel.prepareDemoData()
        }
        viewModel.startTransmission()
    }

    DisposableEffect(Unit) {
        onDispose {
            viewModel.stopTransmission()
        }
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(12.dp))
                .background(StellarViolet.copy(alpha = 0.12f))
                .padding(horizontal = 14.dp, vertical = 6.dp)
        ) {
            Text(
                text = stringResource(R.string.lightdrop_zero_radio_badge),
                color = StellarViolet,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold
            )
        }

        if (!transmitError.isNullOrBlank()) {
            Spacer(modifier = Modifier.height(8.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(CrimsonError.copy(alpha = 0.1f))
                    .border(1.dp, CrimsonError.copy(alpha = 0.35f), RoundedCornerShape(12.dp))
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = Icons.Default.WarningAmber,
                    contentDescription = null,
                    tint = CrimsonError,
                    modifier = Modifier.size(16.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = transmitError!!,
                    color = CrimsonError,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium
                )
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        // Selected File / File Picker Button
        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(12.dp))
                .background(SurfaceLight)
                .border(1.dp, BorderLight, RoundedCornerShape(12.dp))
                .clickable { filePickerLauncher.launch(arrayOf("*/*")) }
                .padding(horizontal = 14.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = Icons.Default.AttachFile,
                contentDescription = "Pick file",
                tint = CosmicCyan,
                modifier = Modifier.size(16.dp)
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = activeFileName ?: stringResource(R.string.lightdrop_select_file),
                color = TextPrimary,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false)
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = stringResource(R.string.lightdrop_choose_file),
                color = CosmicCyan,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold
            )
        }

        Spacer(modifier = Modifier.height(10.dp))

        // Animated Frame QR Display
        Box(
            modifier = Modifier
                .size(220.dp)
                .clip(RoundedCornerShape(20.dp))
                .background(Color.White)
                .border(1.5.dp, BorderLight, RoundedCornerShape(20.dp))
                .padding(8.dp),
            contentAlignment = Alignment.Center
        ) {
            if (currentBitmap != null) {
                Image(
                    bitmap = currentBitmap!!.asImageBitmap(),
                    contentDescription = "Optical Frame $currentFrameIndex",
                    modifier = Modifier.fillMaxSize()
                )
            } else if (!transmitError.isNullOrBlank()) {
                Text(
                    text = "Choose a file under 5 MB above to generate optical frames",
                    color = CrimsonError,
                    fontSize = 12.sp,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(16.dp)
                )
            } else {
                Text(stringResource(R.string.lightdrop_generating_frames), color = TextSecondary, fontSize = 12.sp)
            }
        }

        Spacer(modifier = Modifier.height(10.dp))

        Text(
            text = "Frame ${currentFrameIndex + 1} of ${frames.size.coerceAtLeast(1)}",
            color = TextPrimary,
            fontSize = 15.sp,
            fontWeight = FontWeight.Bold
        )

        Spacer(modifier = Modifier.height(2.dp))

        Text(
            text = stringResource(R.string.lightdrop_point_camera),
            color = TextSecondary,
            fontSize = 11.sp
        )

        Spacer(modifier = Modifier.height(14.dp))

        // Density Selector Chips
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(SurfaceLight)
                .border(1.dp, BorderLight, RoundedCornerShape(16.dp))
                .padding(12.dp)
        ) {
            Text(
                text = "Optical Density (${density.chunkSize} B/frame)",
                color = TextPrimary,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(modifier = Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OpticalDensity.entries.forEach { optDensity ->
                    val isSelected = optDensity == density
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(10.dp))
                            .background(
                                if (isSelected) CosmicCyan.copy(alpha = 0.16f) else SurfaceHover
                            )
                            .border(
                                width = 1.5.dp,
                                color = if (isSelected) CosmicCyan else Color.Transparent,
                                shape = RoundedCornerShape(10.dp)
                            )
                            .clickable { viewModel.setDensity(optDensity) }
                            .padding(vertical = 8.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = when (optDensity) {
                                OpticalDensity.RESILIENT -> "128B"
                                OpticalDensity.BALANCED -> "256B"
                                OpticalDensity.ULTRA -> "512B"
                            },
                            color = if (isSelected) CosmicCyan else TextSecondary,
                            fontSize = 12.sp,
                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium
                        )
                    }
                }
            }
            Spacer(modifier = Modifier.height(10.dp))
            Text(
                text = density.description,
                color = TextSecondary,
                fontSize = 11.sp
            )
        }

        Spacer(modifier = Modifier.height(10.dp))

        // Frame rate slider
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(SurfaceLight)
                .border(1.dp, BorderLight, RoundedCornerShape(16.dp))
                .padding(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text("Transmission Speed", color = TextPrimary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                Text("${fps.toInt()} FPS", color = CosmicCyan, fontSize = 12.sp, fontWeight = FontWeight.Bold)
            }
            Slider(
                value = fps,
                onValueChange = { viewModel.setFps(it) },
                valueRange = 5f..25f,
                colors = SliderDefaults.colors(
                    thumbColor = CosmicCyan,
                    activeTrackColor = CosmicCyan,
                    inactiveTrackColor = SurfaceHover
                )
            )
        }
    }
}

@Composable
fun ReceiveOpticalView(viewModel: LightDropViewModel) {
    val receivedFrames by viewModel.receivedFrames.collectAsStateWithLifecycle()
    val totalExpected by viewModel.totalFramesExpected.collectAsStateWithLifecycle()
    val completedFile by viewModel.completedFile.collectAsStateWithLifecycle()
    val isShaVerified by viewModel.isShaVerified.collectAsStateWithLifecycle()
    val verificationError by viewModel.verificationError.collectAsStateWithLifecycle()
    val missingFrames = remember(receivedFrames, totalExpected) { viewModel.getMissingFrames() }

    val progress = if (totalExpected > 0) {
        (receivedFrames.size.toFloat() / totalExpected).coerceIn(0f, 1f)
    } else 0f

    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        if (completedFile != null) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(24.dp))
                    .background(SurfaceLight)
                    .border(1.5.dp, CosmicCyan, RoundedCornerShape(24.dp))
                    .padding(24.dp),
                contentAlignment = Alignment.Center
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Box(
                        modifier = Modifier
                            .size(56.dp)
                            .clip(CircleShape)
                            .background(CosmicCyan.copy(alpha = 0.12f)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Default.FlashOn,
                            contentDescription = "Transfer complete",
                            tint = CosmicCyan,
                            modifier = Modifier.size(30.dp)
                        )
                    }
                    Spacer(modifier = Modifier.height(14.dp))
                    Text(
                        text = "Optical Transfer Complete",
                        color = TextPrimary,
                        fontSize = 17.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = completedFile!!.name,
                        color = TextSecondary,
                        fontSize = 13.sp
                    )
                    Spacer(modifier = Modifier.height(16.dp))
                    Button(
                        onClick = { viewModel.resetReceiver() },
                        colors = ButtonDefaults.buttonColors(containerColor = CosmicCyan)
                    ) {
                        Text("Scan Another File", color = Color.White, fontWeight = FontWeight.Bold)
                    }
                }
            }
        } else {
            CameraQrScanner(
                onQrScanned = { rawPayload ->
                    viewModel.onFrameScanned(rawPayload)
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(260.dp),
                scanOverlayColor = CosmicCyan
            )
        }

        Spacer(modifier = Modifier.height(16.dp))

        // Decoded Frames Status
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(SurfaceLight)
                .border(1.dp, BorderLight, RoundedCornerShape(16.dp))
                .padding(16.dp)
        ) {
            Column {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Optical Reassembly",
                        color = TextPrimary,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = if (totalExpected > 0) "${receivedFrames.size} / $totalExpected frames" else "Ready to scan",
                        color = CosmicCyan,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }

                Spacer(modifier = Modifier.height(10.dp))

                LinearProgressIndicator(
                    progress = { progress },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(6.dp)
                        .clip(RoundedCornerShape(3.dp)),
                    color = CosmicCyan,
                    trackColor = SurfaceSubtle
                )

                Spacer(modifier = Modifier.height(10.dp))

                if (!verificationError.isNullOrBlank()) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.WarningAmber,
                            contentDescription = null,
                            tint = com.astron.app.ui.theme.CrimsonError,
                            modifier = Modifier.size(14.dp)
                        )
                        Text(
                            text = verificationError!!,
                            color = com.astron.app.ui.theme.CrimsonError,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium
                        )
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                } else if (totalExpected > 0) {
                    if (missingFrames.isEmpty()) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.CheckCircle,
                                contentDescription = null,
                                tint = EmeraldVerified,
                                modifier = Modifier.size(14.dp)
                            )
                            Text(
                                text = if (isShaVerified) "All frames captured • SHA-256 verified" else "All frames captured • CRC32 verified",
                                color = EmeraldVerified,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Medium
                            )
                        }
                    } else {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.WarningAmber,
                                contentDescription = null,
                                tint = SolarGold,
                                modifier = Modifier.size(14.dp)
                            )
                            val missingStr = missingFrames.take(4).map { "#$it" }.joinToString(", ")
                            val suffix = if (missingFrames.size > 4) " +${missingFrames.size - 4} more" else ""
                            Text(
                                text = "Missing ${missingFrames.size} frames ($missingStr$suffix)",
                                color = SolarGold,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Medium
                            )
                        }
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                }

                Text(
                    text = "Screen-to-Camera optical stream automatically decodes frames and verifies integrity with CRC32 & SHA-256.",
                    color = TextSecondary,
                    fontSize = 11.sp
                )
            }
        }
    }
}
