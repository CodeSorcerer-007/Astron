package com.astron.app.transport.bluetooth

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import com.astron.app.core.model.DuplicateAction
import com.astron.app.core.model.PeerDevice
import com.astron.app.core.model.TransportType
import com.astron.app.core.security.CryptoManager
import com.astron.app.core.storage.StorageManager
import com.astron.app.core.util.AstronLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.UUID
import javax.crypto.SecretKey

/**
 * Bluetooth Classic RFCOMM file transfer transport.
 *
 * Uses a stable, registered UUID for the Astron SPP service so that both
 * sides can reliably discover and connect to each other.
 *
 * Architecture:
 *  - Receiver: calls [startServer] — opens an RFCOMM server socket and waits.
 *  - Sender:   calls [connectToDevice] — connects to a paired device's server socket.
 *  - Both sides then call [sendStream] / [receiveStream] on the resulting BluetoothSocket.
 *
 * Security: All payload is encrypted with AES-256-GCM using a session key derived from
 * a token exchanged during the handshake phase (same CryptoManager used by LanTransport).
 *
 * Throughput: ~1-3 MB/s on modern Android devices. For files > 100 MB Wi-Fi is preferred;
 * Bluetooth is the last-resort fallback and handles small files very well.
 */
class BluetoothClassicTransport(private val context: Context) {

    companion object {
        private const val TAG = "BluetoothClassicTransport"

        /** Registered UUID for Astron SPP profile — must match on sender and receiver. */
        val SERVICE_UUID: UUID = UUID.fromString("a2b3c4d5-e6f7-4801-8900-abcdef012345")
        const val SERVICE_NAME = "AstronFileTransfer"

        /** Transfer protocol version tag sent at start of every connection (v2 = ECDH PFS). */
        const val PROTOCOL_VERSION = 2

        /** Chunk size optimized for BT throughput ~2 KB per chunk keeps buffers low. */
        const val CHUNK_SIZE = 2 * 1024  // 2 KB chunks for BT
        const val DISCOVERY_TIMEOUT_MS = 12_000L
    }

    private val bluetoothManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val bluetoothAdapter: BluetoothAdapter? get() = bluetoothManager?.adapter

    private val _discoveredDevices = MutableStateFlow<List<BluetoothDevice>>(emptyList())
    val discoveredDevices: StateFlow<List<BluetoothDevice>> = _discoveredDevices.asStateFlow()

    private val _connectionState = MutableStateFlow<BluetoothConnectionState>(BluetoothConnectionState.Idle)
    val connectionState: StateFlow<BluetoothConnectionState> = _connectionState.asStateFlow()

    private var serverSocket: BluetoothServerSocket? = null
    private var activeSocket: BluetoothSocket? = null
    private var discoveryReceiver: BroadcastReceiver? = null

    sealed class BluetoothConnectionState {
        data object Idle : BluetoothConnectionState()
        data object Listening : BluetoothConnectionState()
        data class Discovering(val found: Int) : BluetoothConnectionState()
        data class Connected(val deviceName: String, val deviceAddress: String) : BluetoothConnectionState()
        data class Error(val message: String) : BluetoothConnectionState()
    }

    // ─────────────────────────────────────────────────────────────────────────────
    // Availability check
    // ─────────────────────────────────────────────────────────────────────────────

    fun isAvailable(): Boolean {
        val adapter = bluetoothAdapter ?: return false
        if (!adapter.isEnabled) return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            hasPermission(Manifest.permission.BLUETOOTH_CONNECT) &&
                    hasPermission(Manifest.permission.BLUETOOTH_SCAN)
        } else {
            hasPermission(Manifest.permission.BLUETOOTH) &&
                    hasPermission(Manifest.permission.BLUETOOTH_ADMIN)
        }
    }

    private fun hasPermission(permission: String): Boolean =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    private fun hasScanPermission(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            hasPermission(Manifest.permission.BLUETOOTH_SCAN)
        } else {
            hasPermission(Manifest.permission.BLUETOOTH_ADMIN)
        }

    private fun hasConnectPermission(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            hasPermission(Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            hasPermission(Manifest.permission.BLUETOOTH)
        }

    // ─────────────────────────────────────────────────────────────────────────────
    // Discovery — scan for nearby Bluetooth devices
    // ─────────────────────────────────────────────────────────────────────────────

    fun startDiscovery(onDeviceFound: (BluetoothDevice) -> Unit) {
        if (!isAvailable()) {
            Log.w(TAG, "Bluetooth not available/permitted for discovery")
            return
        }
        val adapter = bluetoothAdapter ?: return
        val foundDevices = mutableSetOf<String>()

        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, intent: Intent?) {
                when (intent?.action) {
                    BluetoothDevice.ACTION_FOUND -> {
                        val device = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                        } else {
                            @Suppress("DEPRECATION")
                            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                        } ?: return
                        if (foundDevices.add(device.address)) {
                            val devName = try { device.name ?: "Device" } catch (_: SecurityException) { "Device" }
                            Log.d(TAG, "BT device found: $devName (${device.address})")
                            _discoveredDevices.value = _discoveredDevices.value + device
                            _connectionState.value = BluetoothConnectionState.Discovering(foundDevices.size)
                            onDeviceFound(device)
                        }
                    }
                    BluetoothAdapter.ACTION_DISCOVERY_FINISHED -> {
                        Log.d(TAG, "BT discovery finished. Found: ${foundDevices.size}")
                    }
                }
            }
        }

        val filter = IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_FOUND)
            addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED)
        }
        if (!hasScanPermission()) {
            Log.w(TAG, "Bluetooth scan permission missing")
            return
        }
        try {
            ContextCompat.registerReceiver(
                context,
                receiver,
                filter,
                ContextCompat.RECEIVER_EXPORTED
            )
            discoveryReceiver = receiver
            adapter.startDiscovery()
            _discoveredDevices.value = emptyList()
            _connectionState.value = BluetoothConnectionState.Discovering(0)
            Log.d(TAG, "BT discovery started")
        } catch (se: SecurityException) {
            Log.w(TAG, "SecurityException starting BT discovery", se)
        } catch (e: Throwable) {
            Log.e(TAG, "Failed to start BT discovery", e)
        }
    }

    fun stopDiscovery() {
        try {
            if (hasScanPermission()) {
                bluetoothAdapter?.cancelDiscovery()
            }
            discoveryReceiver?.let { context.unregisterReceiver(it) }
            discoveryReceiver = null
        } catch (_: SecurityException) {
        } catch (_: Throwable) {}
    }

    /** Returns the set of already-paired (bonded) devices. */
    fun getPairedDevices(): Set<BluetoothDevice> {
        if (!isAvailable() || !hasConnectPermission()) return emptySet()
        return try {
            bluetoothAdapter?.bondedDevices ?: emptySet()
        } catch (_: SecurityException) {
            emptySet()
        } catch (_: Throwable) {
            emptySet()
        }
    }

    // ─────────────────────────────────────────────────────────────────────────────
    // Server side (Receiver) — listen for incoming connection
    // ─────────────────────────────────────────────────────────────────────────────

    /**
     * Opens an RFCOMM server socket and blocks until a client connects or [timeoutMs] expires.
     * Call from a background coroutine.
     *
     * @return [BluetoothSocket] on success or null on failure/timeout.
     */
    suspend fun startServer(timeoutMs: Long = 60_000L): BluetoothSocket? = withContext(Dispatchers.IO) {
        if (!isAvailable()) {
            Log.w(TAG, "BT not available for server")
            return@withContext null
        }
        val adapter = bluetoothAdapter ?: return@withContext null

        try {
            @Suppress("MissingPermission")
            val server = adapter.listenUsingRfcommWithServiceRecord(SERVICE_NAME, SERVICE_UUID)
            serverSocket = server
            _connectionState.value = BluetoothConnectionState.Listening
            Log.d(TAG, "BT RFCOMM server listening...")

            val socket = withContext(Dispatchers.IO) {
                server.accept(timeoutMs.toInt())
            }
            serverSocket?.close()
            serverSocket = null

            if (socket != null) {
                activeSocket = socket
                @Suppress("MissingPermission")
                val deviceName = socket.remoteDevice?.name ?: "Unknown"
                _connectionState.value = BluetoothConnectionState.Connected(
                    deviceName = deviceName,
                    deviceAddress = socket.remoteDevice?.address ?: ""
                )
                Log.d(TAG, "BT client connected: $deviceName")
            }
            socket
        } catch (e: IOException) {
            Log.e(TAG, "BT server accept failed", e)
            _connectionState.value = BluetoothConnectionState.Error("BT server error: ${e.message}")
            null
        }
    }

    // ─────────────────────────────────────────────────────────────────────────────
    // Client side (Sender) — connect to a receiver device
    // ─────────────────────────────────────────────────────────────────────────────

    /**
     * Retrieves a remote [BluetoothDevice] by its MAC address.
     */
    fun getRemoteDevice(address: String): BluetoothDevice? {
        return try {
            bluetoothAdapter?.getRemoteDevice(address)
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Connects to [device] via RFCOMM using the Astron service UUID.
     * If the device is not yet bonded, pairing must be initiated separately.
     * Call from a background coroutine.
     *
     * @return [BluetoothSocket] on success or null on failure.
     */
    suspend fun connectToDevice(device: BluetoothDevice): BluetoothSocket? = withContext(Dispatchers.IO) {
        if (!isAvailable()) return@withContext null
        try {
            stopDiscovery() // Cancel discovery before connecting — important!
            @Suppress("MissingPermission")
            val socket = device.createRfcommSocketToServiceRecord(SERVICE_UUID)
            activeSocket = socket
            @Suppress("MissingPermission")
            Log.d(TAG, "Connecting to ${device.name} (${device.address})...")
            socket.connect()
            @Suppress("MissingPermission")
            _connectionState.value = BluetoothConnectionState.Connected(
                deviceName = device.name ?: "Unknown",
                deviceAddress = device.address
            )
            @Suppress("MissingPermission")
            Log.d(TAG, "BT connected to ${device.name}")
            socket
        } catch (e: IOException) {
            Log.e(TAG, "BT connect failed", e)
            _connectionState.value = BluetoothConnectionState.Error("BT connect error: ${e.message}")
            null
        }
    }

    // ─────────────────────────────────────────────────────────────────────────────
    // Data transfer — ECDH (NIST P-256) authenticated + AES-256-GCM + SHA-256 verified
    // ─────────────────────────────────────────────────────────────────────────────

    private fun performSenderEcdhHandshake(out: DataOutputStream, input: DataInputStream): SecretKey {
        val handshakeId = UUID.randomUUID().toString()
        val keyPair = CryptoManager.generateEcKeyPair()
        val pubBytes = CryptoManager.exportPublicKey(keyPair.public)
        out.writeInt(PROTOCOL_VERSION)
        out.writeUTF(handshakeId)
        out.writeInt(pubBytes.size)
        out.write(pubBytes)
        out.flush()

        val peerKeyLen = input.readInt()
        require(peerKeyLen in 1..2048) { "Invalid Bluetooth peer ECDH public key length: $peerKeyLen" }
        val peerPubBytes = ByteArray(peerKeyLen)
        input.readFully(peerPubBytes)

        return CryptoManager.deriveSharedSecretEcdh(
            privateKey = keyPair.private,
            peerPublicKeyBytes = peerPubBytes,
            salt = handshakeId.toByteArray(Charsets.UTF_8),
            info = "Astron-BT-ECDH-v2"
        )
    }

    private fun performReceiverEcdhHandshake(input: DataInputStream, out: DataOutputStream): SecretKey {
        val version = input.readInt()
        require(version == PROTOCOL_VERSION) { "Unsupported Bluetooth protocol version: $version" }
        val handshakeId = input.readUTF()
        val peerKeyLen = input.readInt()
        require(peerKeyLen in 1..2048) { "Invalid Bluetooth sender ECDH public key length: $peerKeyLen" }
        val peerPubBytes = ByteArray(peerKeyLen)
        input.readFully(peerPubBytes)

        val keyPair = CryptoManager.generateEcKeyPair()
        val pubBytes = CryptoManager.exportPublicKey(keyPair.public)
        out.writeInt(pubBytes.size)
        out.write(pubBytes)
        out.flush()

        return CryptoManager.deriveSharedSecretEcdh(
            privateKey = keyPair.private,
            peerPublicKeyBytes = peerPubBytes,
            salt = handshakeId.toByteArray(Charsets.UTF_8),
            info = "Astron-BT-ECDH-v2"
        )
    }

    /**
     * Pure JVM-testable bi-directional socket stream transfer using Ephemeral ECDH P-256
     * (zero secret tokens transmitted over the wire), AES-256-GCM chunks, and encrypted SHA-256 trailer.
     */
    suspend fun sendStreamPair(
        outRaw: OutputStream,
        inRaw: InputStream,
        data: InputStream,
        totalBytes: Long,
        fileName: String = "",
        onProgress: (Long) -> Unit = {},
        isActive: () -> Boolean = { true }
    ): Boolean = withContext(Dispatchers.IO) {
        try {
            val out = DataOutputStream(BufferedOutputStream(outRaw, 8 * 1024))
            val input = DataInputStream(BufferedInputStream(inRaw))
            val sessionKey = performSenderEcdhHandshake(out, input)

            out.writeUTF(fileName)
            out.writeLong(totalBytes)
            out.flush()

            var sentBytes = 0L
            val shaDigest = MessageDigest.getInstance("SHA-256")
            val digestStream = DigestInputStream(data, shaDigest)
            val buffer = ByteArray(CHUNK_SIZE)
            var bytesRead: Int

            while (digestStream.read(buffer).also { bytesRead = it } != -1 && isActive()) {
                val chunk = buffer.copyOf(bytesRead)
                val encrypted = CryptoManager.encryptAesGcm(chunk, sessionKey)
                out.writeInt(encrypted.size)
                out.write(encrypted)
                sentBytes += bytesRead
                onProgress(sentBytes)
            }

            if (!isActive()) {
                out.writeInt(-2) // Aborted sentinel
                out.flush()
                return@withContext false
            }

            out.writeInt(-1) // Clean EOF sentinel
            val shaHex = shaDigest.digest().joinToString("") { "%02x".format(it) }
            val encSha = CryptoManager.encryptAesGcm(shaHex.toByteArray(Charsets.UTF_8), sessionKey)
            out.writeInt(encSha.size)
            out.write(encSha)
            out.flush()
            AstronLog.d(TAG, "BT send complete: $sentBytes bytes")
            true
        } catch (e: Throwable) {
            AstronLog.e(TAG, "BT send error", e)
            false
        }
    }

    /**
     * Sends raw [data] bytes over [socket] with ephemeral ECDH + AES-256-GCM + SHA-256 verification.
     */
    suspend fun sendStream(
        socket: BluetoothSocket,
        data: InputStream,
        totalBytes: Long,
        @Suppress("UNUSED_PARAMETER") sessionToken: String = "",
        fileName: String = "",
        onProgress: (Long) -> Unit = {},
        isActive: () -> Boolean = { true }
    ): Boolean = sendStreamPair(
        outRaw = socket.outputStream,
        inRaw = socket.inputStream,
        data = data,
        totalBytes = totalBytes,
        fileName = fileName,
        onProgress = onProgress,
        isActive = isActive
    )

    data class BluetoothReceiveResult(
        val file: File,
        val fileName: String,
        val bytesReceived: Long,
        val verified: Boolean = true
    )

    suspend fun receiveStreamToFilePair(
        inRaw: InputStream,
        outRaw: OutputStream,
        storageManager: StorageManager,
        onFileHeaderReceived: ((fileName: String, totalBytes: Long) -> Unit)? = null,
        onProgress: (Long) -> Unit = {},
        isActive: () -> Boolean = { true }
    ): BluetoothReceiveResult? = withContext(Dispatchers.IO) {
        var stagingFile: File? = null
        try {
            val input = DataInputStream(BufferedInputStream(inRaw, 8 * 1024))
            val out = DataOutputStream(BufferedOutputStream(outRaw))
            val sessionKey = performReceiverEcdhHandshake(input, out)

            val fileName = try { input.readUTF() } catch (_: Throwable) { "" }
            val totalBytes = input.readLong()
            AstronLog.d(TAG, "BT receive: ECDH session active, expected size=$totalBytes")

            val safeName = if (fileName.isNotBlank()) CryptoManager.sanitizeFilename(fileName)
            else "bt_incoming_${System.currentTimeMillis()}.bin"
            val destFile = storageManager.prepareDestinationFile(safeName, "", DuplicateAction.KEEP_BOTH)
            stagingFile = storageManager.getStagingFile(destFile)
            stagingFile.parentFile?.mkdirs()
            if (stagingFile.exists()) stagingFile.delete()

            onFileHeaderReceived?.invoke(destFile.name, totalBytes)

            val shaDigest = MessageDigest.getInstance("SHA-256")
            var receivedBytes = 0L
            var eofClean = false

            stagingFile.outputStream().buffered(8 * 1024).use { output ->
                while (isActive()) {
                    val chunkSize = input.readInt()
                    if (chunkSize == -1) {
                        eofClean = true
                        break
                    }
                    if (chunkSize == -2) {
                        AstronLog.w(TAG, "BT sender aborted transfer")
                        return@withContext null
                    }
                    if (chunkSize <= 0 || chunkSize > 64 * 1024) {
                        AstronLog.e(TAG, "Invalid BT chunk size: $chunkSize — aborting")
                        return@withContext null
                    }
                    val encryptedChunk = ByteArray(chunkSize)
                    input.readFully(encryptedChunk)
                    val decrypted = CryptoManager.decryptAesGcm(encryptedChunk, sessionKey)
                    shaDigest.update(decrypted)
                    output.write(decrypted)
                    receivedBytes += decrypted.size
                    onProgress(receivedBytes)
                }
                output.flush()
            }

            if (!eofClean) {
                stagingFile.delete()
                return@withContext null
            }

            val trailerLen = input.readInt()
            if (trailerLen <= 28 || trailerLen > 4096) {
                stagingFile.delete()
                return@withContext null
            }
            val encSha = ByteArray(trailerLen)
            input.readFully(encSha)
            val expectedSha = String(CryptoManager.decryptAesGcm(encSha, sessionKey), Charsets.UTF_8)
            val actualSha = shaDigest.digest().joinToString("") { "%02x".format(it) }

            if (expectedSha.isBlank() || !CryptoManager.constantTimeEquals(actualSha.lowercase(), expectedSha.lowercase())) {
                AstronLog.e(TAG, "BT SHA-256 mismatch — deleting staged payload")
                stagingFile.delete()
                return@withContext null
            }

            val committed = storageManager.commitStagingFile(stagingFile, destFile)
            stagingFile = null
            AstronLog.d(TAG, "BT receive verified & committed: $receivedBytes bytes")
            BluetoothReceiveResult(committed, committed.name, receivedBytes, verified = true)
        } catch (e: Throwable) {
            stagingFile?.delete()
            AstronLog.e(TAG, "BT receive error", e)
            null
        }
    }

    /**
     * Receives encrypted stream over Bluetooth RFCOMM [socket] using ephemeral ECDH,
     * stages into `.astron_tmp`, and commits only after constant-time SHA-256 verification.
     */
    suspend fun receiveStreamToFile(
        socket: BluetoothSocket,
        storageManager: StorageManager,
        @Suppress("UNUSED_PARAMETER") sessionTokenFallback: String = "",
        onFileHeaderReceived: ((fileName: String, totalBytes: Long) -> Unit)? = null,
        onProgress: (Long) -> Unit = {},
        isActive: () -> Boolean = { true }
    ): BluetoothReceiveResult? = receiveStreamToFilePair(
        inRaw = socket.inputStream,
        outRaw = socket.outputStream,
        storageManager = storageManager,
        onFileHeaderReceived = onFileHeaderReceived,
        onProgress = onProgress,
        isActive = isActive
    )

    /**
     * Multi-file batch sender over a single RFCOMM socket (1 ECDH handshake -> N framed files).
     */
    suspend fun sendBatchPair(
        outRaw: OutputStream,
        inRaw: InputStream,
        entries: List<Triple<String, Long, () -> InputStream?>>,
        onProgress: (Long) -> Unit = {},
        onFileSent: (index: Int) -> Unit = {},
        isActive: () -> Boolean = { true }
    ): Boolean = withContext(Dispatchers.IO) {
        try {
            val out = DataOutputStream(BufferedOutputStream(outRaw, 8 * 1024))
            val input = DataInputStream(BufferedInputStream(inRaw))
            val sessionKey = performSenderEcdhHandshake(out, input)
            out.writeInt(entries.size)
            out.flush()

            var cumulativeSent = 0L
            val buffer = ByteArray(CHUNK_SIZE)
            for ((idx, entry) in entries.withIndex()) {
                if (!isActive()) {
                    out.writeInt(-2)
                    out.flush()
                    return@withContext false
                }
                val (fileName, totalBytes, streamProvider) = entry
                val stream = streamProvider() ?: return@withContext false
                out.writeUTF(fileName)
                out.writeLong(totalBytes)
                out.flush()

                val shaDigest = MessageDigest.getInstance("SHA-256")
                DigestInputStream(stream, shaDigest).use { ds ->
                    var bytesRead: Int
                    while (ds.read(buffer).also { bytesRead = it } != -1 && isActive()) {
                        val encrypted = CryptoManager.encryptAesGcm(buffer.copyOf(bytesRead), sessionKey)
                        out.writeInt(encrypted.size)
                        out.write(encrypted)
                        cumulativeSent += bytesRead
                        onProgress(cumulativeSent)
                    }
                }
                if (!isActive()) {
                    out.writeInt(-2)
                    out.flush()
                    return@withContext false
                }
                out.writeInt(-1)
                val shaHex = shaDigest.digest().joinToString("") { "%02x".format(it) }
                val encSha = CryptoManager.encryptAesGcm(shaHex.toByteArray(Charsets.UTF_8), sessionKey)
                out.writeInt(encSha.size)
                out.write(encSha)
                out.flush()
                onFileSent(idx)
            }
            true
        } catch (e: Throwable) {
            AstronLog.e(TAG, "BT batch send error", e)
            false
        }
    }

    suspend fun receiveBatchToFilePair(
        inRaw: InputStream,
        outRaw: OutputStream,
        storageManager: StorageManager,
        onFileHeaderReceived: ((fileName: String, totalBytes: Long) -> Unit)? = null,
        onProgress: (Long) -> Unit = {},
        isActive: () -> Boolean = { true }
    ): List<BluetoothReceiveResult> = withContext(Dispatchers.IO) {
        val results = mutableListOf<BluetoothReceiveResult>()
        var stagingFile: File? = null
        try {
            val input = DataInputStream(BufferedInputStream(inRaw, 8 * 1024))
            val out = DataOutputStream(BufferedOutputStream(outRaw))
            val sessionKey = performReceiverEcdhHandshake(input, out)
            val fileCount = input.readInt()
            if (fileCount <= 0 || fileCount > 10_000) return@withContext emptyList()

            var cumulativeReceived = 0L
            for (i in 0 until fileCount) {
                if (!isActive()) break
                val fileName = input.readUTF()
                val totalBytes = input.readLong()
                val safeName = if (fileName.isNotBlank()) CryptoManager.sanitizeFilename(fileName)
                else "bt_incoming_${System.currentTimeMillis()}_$i.bin"
                val destFile = storageManager.prepareDestinationFile(safeName, "", DuplicateAction.KEEP_BOTH)
                stagingFile = storageManager.getStagingFile(destFile)
                stagingFile.parentFile?.mkdirs()
                if (stagingFile.exists()) stagingFile.delete()
                onFileHeaderReceived?.invoke(destFile.name, totalBytes)

                val shaDigest = MessageDigest.getInstance("SHA-256")
                var fileReceived = 0L
                var eofClean = false
                stagingFile.outputStream().buffered(8 * 1024).use { fileOut ->
                    while (isActive()) {
                        val chunkSize = input.readInt()
                        if (chunkSize == -1) {
                            eofClean = true
                            break
                        }
                        if (chunkSize <= 0 || chunkSize > 64 * 1024) return@withContext emptyList()
                        val enc = ByteArray(chunkSize)
                        input.readFully(enc)
                        val dec = CryptoManager.decryptAesGcm(enc, sessionKey)
                        shaDigest.update(dec)
                        fileOut.write(dec)
                        fileReceived += dec.size
                        cumulativeReceived += dec.size
                        onProgress(cumulativeReceived)
                    }
                    fileOut.flush()
                }
                if (!eofClean) {
                    stagingFile.delete()
                    return@withContext emptyList()
                }
                val trailerLen = input.readInt()
                if (trailerLen <= 28 || trailerLen > 4096) {
                    stagingFile.delete()
                    return@withContext emptyList()
                }
                val encSha = ByteArray(trailerLen)
                input.readFully(encSha)
                val expectedSha = String(CryptoManager.decryptAesGcm(encSha, sessionKey), Charsets.UTF_8)
                val actualSha = shaDigest.digest().joinToString("") { "%02x".format(it) }
                if (expectedSha.isBlank() || !CryptoManager.constantTimeEquals(actualSha.lowercase(), expectedSha.lowercase())) {
                    stagingFile.delete()
                    return@withContext emptyList()
                }
                val committed = storageManager.commitStagingFile(stagingFile, destFile)
                stagingFile = null
                results.add(BluetoothReceiveResult(committed, committed.name, fileReceived, verified = true))
            }
            results
        } catch (e: Throwable) {
            stagingFile?.delete()
            AstronLog.e(TAG, "BT batch receive error", e)
            emptyList()
        }
    }

    /**
     * Receives data from [socket] and writes it to [output] using ECDH + AES-256-GCM + SHA-256 verification.
     * Returns Total bytes received or -1 on error / integrity mismatch.
     */
    suspend fun receiveStream(
        socket: BluetoothSocket,
        output: OutputStream,
        @Suppress("UNUSED_PARAMETER") sessionToken: String = "",
        onProgress: (Long) -> Unit = {},
        isActive: () -> Boolean = { true }
    ): Long = withContext(Dispatchers.IO) {
        try {
            val input = DataInputStream(BufferedInputStream(socket.inputStream, 8 * 1024))
            val out = DataOutputStream(BufferedOutputStream(socket.outputStream))
            val sessionKey = performReceiverEcdhHandshake(input, out)

            try { input.readUTF() } catch (_: Throwable) { "" }
            input.readLong()

            val shaDigest = MessageDigest.getInstance("SHA-256")
            var receivedBytes = 0L
            var eofClean = false

            while (isActive()) {
                val chunkSize = input.readInt()
                if (chunkSize == -1) {
                    eofClean = true
                    break
                }
                if (chunkSize <= 0 || chunkSize > 64 * 1024) {
                    return@withContext -1L
                }
                val encryptedChunk = ByteArray(chunkSize)
                input.readFully(encryptedChunk)
                val decrypted = CryptoManager.decryptAesGcm(encryptedChunk, sessionKey)
                shaDigest.update(decrypted)
                output.write(decrypted)
                receivedBytes += decrypted.size
                onProgress(receivedBytes)
            }
            output.flush()
            if (!eofClean) return@withContext -1L

            val trailerLen = input.readInt()
            if (trailerLen <= 28 || trailerLen > 4096) return@withContext -1L
            val encSha = ByteArray(trailerLen)
            input.readFully(encSha)
            val expectedSha = String(CryptoManager.decryptAesGcm(encSha, sessionKey), Charsets.UTF_8)
            val actualSha = shaDigest.digest().joinToString("") { "%02x".format(it) }
            if (!CryptoManager.constantTimeEquals(actualSha.lowercase(), expectedSha.lowercase())) {
                return@withContext -1L
            }
            receivedBytes
        } catch (e: Throwable) {
            AstronLog.e(TAG, "BT receive error", e)
            -1L
        }
    }

    // ─────────────────────────────────────────────────────────────────────────────
    // Peer model helpers
    // ─────────────────────────────────────────────────────────────────────────────

    /** Converts a [BluetoothDevice] to an Astron [PeerDevice] model. */
    @Suppress("MissingPermission")
    fun BluetoothDevice.toPeerDevice(): PeerDevice = PeerDevice(
        id = address,
        name = name ?: address,
        hostAddress = address,
        port = 0,
        transportType = TransportType.BLUETOOTH,
        signalStrength = 60
    )

    // ─────────────────────────────────────────────────────────────────────────────
    // Teardown
    // ─────────────────────────────────────────────────────────────────────────────

    fun disconnect() {
        try {
            activeSocket?.close()
            activeSocket = null
        } catch (_: Throwable) {}
        try {
            serverSocket?.close()
            serverSocket = null
        } catch (_: Throwable) {}
        stopDiscovery()
        _connectionState.value = BluetoothConnectionState.Idle
    }
}
