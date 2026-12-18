package com.astron.app.transport.usb

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.util.Log
import androidx.core.content.ContextCompat
import com.astron.app.core.model.PeerDevice
import com.astron.app.core.model.TransferItem
import com.astron.app.core.model.TransportType
import com.astron.app.core.security.CryptoManager
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import javax.inject.Inject
import javax.inject.Singleton

data class UsbDriveInfo(
    val id: String,
    val name: String,
    val path: String,
    val totalSpaceBytes: Long,
    val freeSpaceBytes: Long,
    val isWritable: Boolean
)

sealed class UsbOtgState {
    data object Disconnected : UsbOtgState()
    data class Connected(val drive: UsbDriveInfo) : UsbOtgState()
    data class Transferring(val fileName: String, val progress: Float, val speedBps: Long) : UsbOtgState()
    data class Completed(val filesCount: Int, val totalBytes: Long) : UsbOtgState()
    data class Error(val message: String) : UsbOtgState()
}

/**
 * High-speed USB On-The-Go (OTG) Physical Transfer Manager.
 *
 * Enables direct zero-radio, ultra-fast (150-400 MB/s) import and export between
 * Astron and external USB drives, thumb drives, or external SSDs connected via USB-C/OTG.
 */
@Singleton
class UsbOtgManager @Inject constructor(
    @param:ApplicationContext private val context: Context
) {
    companion object {
        const val TAG = "UsbOtgManager"
        const val OTG_BUFFER_SIZE = 256 * 1024 // 256 KB high-throughput disk write buffer
    }

    private val usbManager: UsbManager? by lazy {
        context.getSystemService(Context.USB_SERVICE) as? UsbManager
    }

    private val _otgState = MutableStateFlow<UsbOtgState>(UsbOtgState.Disconnected)
    val otgState: StateFlow<UsbOtgState> = _otgState.asStateFlow()

    private val _attachedDrives = MutableStateFlow<List<UsbDriveInfo>>(emptyList())
    val attachedDrives: StateFlow<List<UsbDriveInfo>> = _attachedDrives.asStateFlow()

    private var usbReceiver: BroadcastReceiver? = null

    init {
        registerUsbReceiver()
        scanMountedUsbDrives()
    }

    /**
     * Checks if device supports USB Host / OTG hardware.
     */
    fun isOtgSupported(): Boolean {
        return context.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_USB_HOST)
    }

    /**
     * Checks if a USB Mass Storage device or external drive is currently mounted.
     */
    fun isUsbDriveConnected(): Boolean {
        return _attachedDrives.value.isNotEmpty()
    }

    /**
     * Scans for mounted external storage directories associated with removable USB volumes.
     */
    fun scanMountedUsbDrives(): List<UsbDriveInfo> {
        val drives = mutableListOf<UsbDriveInfo>()
        try {
            val canonicalSeen = mutableSetOf<String>()

            // 1. Check external files dirs provided by Android OS for mounted removable USB volumes
            val externalDirs = context.getExternalFilesDirs(null)
            for (dir in externalDirs) {
                if (dir == null) continue
                try {
                    val isRemovable = Environment.isExternalStorageRemovable(dir)
                    if (isRemovable && dir.canWrite()) {
                        val canonical = dir.canonicalPath
                        if (!canonicalSeen.add(canonical)) continue
                        val stat = StatFs(dir.path)
                        val total = stat.totalBytes
                        val free = stat.availableBytes
                        val driveName = dir.parentFile?.parentFile?.name ?: "USB Drive"
                        drives.add(
                            UsbDriveInfo(
                                id = "usb_${dir.hashCode()}",
                                name = "USB Storage ($driveName)",
                                path = dir.absolutePath,
                                totalSpaceBytes = total,
                                freeSpaceBytes = free,
                                isWritable = true
                            )
                        )
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "Error inspecting external volume: ${t.message}")
                }
            }

            // 2. Check OS StorageVolumes on Android 11+ (API 30+) for genuinely mounted removable USB storage
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val osStorageManager = context.getSystemService(Context.STORAGE_SERVICE) as? android.os.storage.StorageManager
                osStorageManager?.storageVolumes?.forEach { volume ->
                    try {
                        val dir = volume.directory
                        if (volume.isRemovable && volume.state == Environment.MEDIA_MOUNTED && dir != null && dir.canWrite()) {
                            val canonical = dir.canonicalPath
                            if (canonicalSeen.add(canonical)) {
                                val stat = StatFs(dir.path)
                                val label = volume.getDescription(context)?.takeIf { it.isNotBlank() } ?: "USB Storage"
                                drives.add(
                                    UsbDriveInfo(
                                        id = "usb_vol_${canonical.hashCode()}",
                                        name = label,
                                        path = dir.absolutePath,
                                        totalSpaceBytes = stat.totalBytes,
                                        freeSpaceBytes = stat.availableBytes,
                                        isWritable = true
                                    )
                                )
                            }
                        }
                    } catch (t: Throwable) {
                        Log.w(TAG, "Error inspecting StorageVolume: ${t.message}")
                    }
                }
            }

            // 3. Report unmounted USB mass-storage devices honestly without falling back to phone internal storage
            val unmountedNames = mutableListOf<String>()
            usbManager?.deviceList?.values?.forEach { usbDevice ->
                if (isMassStorageDevice(usbDevice) && drives.isEmpty()) {
                    unmountedNames.add(usbDevice.productName ?: usbDevice.deviceName)
                }
            }

            _attachedDrives.value = drives
            if (drives.isNotEmpty()) {
                _otgState.value = UsbOtgState.Connected(drives.first())
            } else if (unmountedNames.isNotEmpty()) {
                val label = unmountedNames.first()
                Log.w(TAG, "USB mass-storage device '$label' is attached but not mounted as removable Android storage")
                _otgState.value = UsbOtgState.Error(
                    "USB drive '$label' detected, but no mounted OS USB volume is writable yet"
                )
            } else {
                _otgState.value = UsbOtgState.Disconnected
            }
            return drives
        } catch (e: Exception) {
            Log.w(TAG, "Error scanning USB drives", e)
        }

        _attachedDrives.value = drives
        _otgState.value = UsbOtgState.Disconnected
        return drives
    }

    private fun isMassStorageDevice(device: UsbDevice): Boolean {
        for (i in 0 until device.interfaceCount) {
            val usbInterface = device.getInterface(i)
            if (usbInterface.interfaceClass == UsbConstants.USB_CLASS_MASS_STORAGE) {
                return true
            }
        }
        return false
    }

    private fun registerUsbReceiver() {
        if (usbReceiver != null) return
        val filter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            addAction(Intent.ACTION_MEDIA_MOUNTED)
            addAction(Intent.ACTION_MEDIA_UNMOUNTED)
            addAction(Intent.ACTION_MEDIA_REMOVED)
            addDataScheme("file")
        }

        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, intent: Intent?) {
                Log.d(TAG, "USB State changed: ${intent?.action}")
                scanMountedUsbDrives()
            }
        }
        try {
            ContextCompat.registerReceiver(
                context,
                receiver,
                filter,
                ContextCompat.RECEIVER_EXPORTED
            )
            usbReceiver = receiver
        } catch (_: Throwable) {
            // Intent filters with data schemes may require un-schemed filter on some platforms
            try {
                val simpleFilter = IntentFilter().apply {
                    addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
                    addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
                }
                ContextCompat.registerReceiver(
                    context,
                    receiver,
                    simpleFilter,
                    ContextCompat.RECEIVER_EXPORTED
                )
                usbReceiver = receiver
            } catch (_: Throwable) {}
        }
    }

    /**
     * Converts an attached USB drive to a selectable Astron PeerDevice.
     */
    fun toPeerDevice(drive: UsbDriveInfo): PeerDevice {
        return PeerDevice(
            id = drive.id,
            name = drive.name,
            hostAddress = drive.path,
            port = 0,
            transportType = TransportType.USB_OTG,
            signalStrength = 100
        )
    }

    /**
     * Exports selected items directly to the connected USB drive.
     */
    suspend fun exportFilesToUsb(
        targetDrive: UsbDriveInfo,
        items: List<TransferItem>,
        onProgress: (transferredBytes: Long, totalBytes: Long, activeFileName: String) -> Unit,
        onFileCompleted: (fileId: String) -> Unit,
        isCancelled: () -> Boolean
    ): Boolean = withContext(Dispatchers.IO) {
        val destinationFolder = File(targetDrive.path, "Astron_Export").also { it.mkdirs() }
        val totalBytes = items.sumOf { it.size }
        if (targetDrive.freeSpaceBytes in 1 until totalBytes) {
            _otgState.value = UsbOtgState.Error("Insufficient free space on ${targetDrive.name}")
            return@withContext false
        }
        var overallTransferred = 0L

        try {
            for (item in items) {
                if (isCancelled()) break

                val inStream = openItemInputStream(item) ?: run {
                    _otgState.value = UsbOtgState.Error("Unable to read ${item.name} for USB export")
                    return@withContext false
                }
                val sanitizedName = CryptoManager.sanitizeFilename(item.name)
                val targetFile = File(destinationFolder, sanitizedName)
                val stagingFile = File(destinationFolder, "$sanitizedName.astron_tmp")
                if (stagingFile.exists()) stagingFile.delete()

                val buffer = ByteArray(OTG_BUFFER_SIZE)
                var bytesRead: Int
                var fileWritten = 0L

                inStream.use { input ->
                    RandomAccessFile(stagingFile, "rw").use { output ->
                        output.setLength(0)
                        while (input.read(buffer).also { bytesRead = it } != -1) {
                            if (isCancelled()) break
                            output.write(buffer, 0, bytesRead)
                            fileWritten += bytesRead
                            overallTransferred += bytesRead
                            onProgress(overallTransferred, totalBytes, item.name)
                        }
                    }
                }

                if (!isCancelled() && (item.size <= 0L || fileWritten == item.size)) {
                    if (targetFile.exists()) targetFile.delete()
                    val promoted = stagingFile.renameTo(targetFile) || run {
                        stagingFile.copyTo(targetFile, overwrite = true)
                        stagingFile.delete()
                        true
                    }
                    if (!promoted) {
                        stagingFile.delete()
                        return@withContext false
                    }
                    onFileCompleted(item.id)
                } else {
                    stagingFile.delete()
                    return@withContext false
                }
            }

            val success = !isCancelled()
            if (success) {
                _otgState.value = UsbOtgState.Completed(items.size, totalBytes)
            }
            success
        } catch (e: Exception) {
            Log.e(TAG, "Error exporting to USB drive", e)
            _otgState.value = UsbOtgState.Error("USB export error: ${e.message}")
            false
        }
    }

    private fun openItemInputStream(item: TransferItem): InputStream? {
        return try {
            item.uri?.let { context.contentResolver.openInputStream(it) }
                ?: item.realFilePath?.let { File(it).inputStream() }
        } catch (e: Exception) {
            Log.e(TAG, "Failed opening stream for ${item.name}", e)
            null
        }
    }

    fun teardown() {
        try {
            usbReceiver?.let { context.unregisterReceiver(it) }
        } catch (_: Throwable) {}
        usbReceiver = null
    }
}
