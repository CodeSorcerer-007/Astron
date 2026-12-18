package com.astron.app.transport.lan

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import com.astron.app.core.model.ManifestItem
import com.astron.app.core.model.PeerDevice
import com.astron.app.core.model.TransferItem
import com.astron.app.core.model.TransferManifest
import com.astron.app.core.model.TransportType
import com.astron.app.core.security.CryptoManager
import com.astron.app.core.storage.StorageManager
import com.astron.app.core.util.NetworkUtils
import com.astron.app.core.model.TransferPriority
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.yield
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.SecretKey

class LanTransport(
    private val context: Context,
    private val storageManager: StorageManager
) {
    companion object {
        const val TAG = "LanTransport"
        const val SERVICE_TYPE = "_astron._tcp."
        const val DEFAULT_PORT = 52737
        const val CHUNK_BUFFER_SIZE = 128 * 1024 // 128 KB chunk buffer default
        const val MIN_CHUNK_SIZE = 32 * 1024 // 32 KB minimum buffer for jittery links
        const val MAX_CHUNK_SIZE = 512 * 1024 // 512 KB maximum buffer for high-bandwidth Wi-Fi 7 / 6E

        fun getChunkBufferSize(priority: TransferPriority): Int = when (priority) {
            TransferPriority.MAX_SPEED -> 256 * 1024
            TransferPriority.BALANCED -> 128 * 1024
            TransferPriority.BATTERY_SAVER -> 64 * 1024
            TransferPriority.RELIABILITY -> 32 * 1024
        }

        /**
         * Dynamically scales chunk buffer size between 32 KB and 512 KB based on
         * measured socket round-trip time (RTT) and transfer priority.
         *
         * - RTT < 15ms (Ultra low-latency Wi-Fi 7 / MLO / LAN gigabit): 512 KB
         * - RTT < 40ms (Fast 5 GHz Wi-Fi): 256 KB
         * - RTT < 100ms (Standard Wi-Fi): 128 KB
         * - RTT < 200ms (Congested / Jittery Wi-Fi): 64 KB
         * - RTT >= 200ms (Severe jitter / Weak signal): 32 KB
         */
        fun calculateDynamicChunkSize(rttMs: Long, priority: TransferPriority = TransferPriority.BALANCED): Int {
            val base = getChunkBufferSize(priority)
            return when {
                rttMs < 15 -> (base * 2).coerceIn(MIN_CHUNK_SIZE, MAX_CHUNK_SIZE)
                rttMs < 40 -> base.coerceIn(MIN_CHUNK_SIZE, 256 * 1024)
                rttMs < 100 -> (base / 2).coerceIn(MIN_CHUNK_SIZE, 128 * 1024)
                rttMs < 200 -> 64 * 1024
                else -> MIN_CHUNK_SIZE
            }
        }

        // Packet OpCodes
        const val OP_HANDSHAKE_REQ: Byte = 0x01
        const val OP_HANDSHAKE_RESP: Byte = 0x02
        const val OP_MANIFEST: Byte = 0x03
        const val OP_FILE_START: Byte = 0x04
        const val OP_CHUNK: Byte = 0x05
        const val OP_FILE_END: Byte = 0x06
        const val OP_TRANSFER_COMPLETE: Byte = 0x07
        const val OP_CANCEL: Byte = 0x08
        const val OP_FILE_RESUME: Byte = 0x09
        const val OP_MANIFEST_ACK: Byte = 0x0A
        const val OP_STREAM_DONE: Byte = 0x0B
        const val OP_HANDSHAKE_ECDH_REQ: Byte = 0x11
        const val OP_HANDSHAKE_ECDH_RESP: Byte = 0x12
        const val OP_MANIFEST_ENC: Byte = 0x13

        const val MAX_ALLOWED_CHUNK_SIZE = 1024 * 1024 // 1 MB sanity limit
        const val MAX_APPROVED_SESSIONS = 64
        const val SESSION_APPROVAL_TTL_MS = 15 * 60 * 1000L
    }

    private val json = Json { ignoreUnknownKeys = true }
    private val nsdManager = try {
        context.getSystemService(Context.NSD_SERVICE) as? NsdManager
    } catch (_: Throwable) {
        null
    }

    private var registrationListener: NsdManager.RegistrationListener? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private var serverSocket: ServerSocket? = null
    private var isAdvertising = false
    private var isDiscovering = false
    private val connectionSemaphore = Semaphore(3)
    private val approvedSessions = ConcurrentHashMap<String, Long>()
    private val sessionProgressMap = ConcurrentHashMap<String, AtomicLong>()

    private fun pruneApprovedSessions(nowMs: Long = System.currentTimeMillis()) {
        val iterator = approvedSessions.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (nowMs - entry.value > SESSION_APPROVAL_TTL_MS) {
                iterator.remove()
            }
        }
        while (approvedSessions.size >= MAX_APPROVED_SESSIONS) {
            val oldest = approvedSessions.entries.minByOrNull { it.value } ?: break
            approvedSessions.remove(oldest.key, oldest.value)
        }
    }

    private fun sessionApprovalKey(sessionId: String, senderDeviceId: String): String =
        "$sessionId:$senderDeviceId"

    private fun isSessionApproved(key: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        val approvedAt = approvedSessions[key] ?: return false
        if (nowMs - approvedAt > SESSION_APPROVAL_TTL_MS) {
            approvedSessions.remove(key, approvedAt)
            return false
        }
        return true
    }

    private fun rememberApprovedSession(key: String, nowMs: Long = System.currentTimeMillis()) {
        pruneApprovedSessions(nowMs)
        approvedSessions[key] = nowMs
    }

    val boundPort: Int
        get() = serverSocket?.localPort ?: 0

    /**
     * Starts advertising this device on the local network via NSD (mDNS).
     */
    fun startAdvertising(deviceName: String, port: Int = DEFAULT_PORT) {
        if (isAdvertising) return
        val serviceInfo = NsdServiceInfo().apply {
            serviceName = "Astron-$deviceName-${UUID.randomUUID().toString().take(6)}"
            serviceType = SERVICE_TYPE
            setPort(port)
        }

        registrationListener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(serviceInfo: NsdServiceInfo) {
                isAdvertising = true
                Log.d(TAG, "NSD Service registered: ${serviceInfo.serviceName}")
            }
            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                Log.e(TAG, "NSD Registration failed: $errorCode")
                isAdvertising = false
            }
            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) {
                isAdvertising = false
            }
            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                Log.e(TAG, "NSD Unregistration failed: $errorCode")
            }
        }

        try {
            nsdManager?.registerService(serviceInfo, NsdManager.PROTOCOL_DNS_SD, registrationListener)
        } catch (e: Exception) {
            Log.e(TAG, "Error registering NSD service", e)
        }
    }

    fun stopAdvertising() {
        try {
            registrationListener?.let { nsdManager?.unregisterService(it) }
        } catch (_: Throwable) {}
        registrationListener = null
        isAdvertising = false
    }

    /**
     * Starts discovering other Astron peers on the local Wi-Fi.
     */
    fun startDiscovery(
        onPeerFound: (PeerDevice) -> Unit,
        onPeerLost: ((serviceName: String) -> Unit)? = null
    ) {
        if (isDiscovering) return

        discoveryListener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {
                isDiscovering = true
                Log.d(TAG, "NSD Discovery started")
            }

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (serviceInfo.serviceType.contains("astron")) {
                    resolveService(serviceInfo, onPeerFound)
                }
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                Log.d(TAG, "NSD Service lost: ${serviceInfo.serviceName}")
                onPeerLost?.invoke(serviceInfo.serviceName)
            }

            override fun onDiscoveryStopped(serviceType: String) {
                isDiscovering = false
            }

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                isDiscovering = false
                Log.e(TAG, "NSD Start discovery failed: $errorCode")
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.e(TAG, "NSD Stop discovery failed: $errorCode")
            }
        }

        try {
            nsdManager?.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discoveryListener)
        } catch (e: Exception) {
            Log.e(TAG, "Error starting NSD discovery", e)
        }
    }

    private val activeServiceInfoCallbacks = ConcurrentHashMap<String, Any>()
    private val nsdExecutor: ExecutorService by lazy { Executors.newSingleThreadExecutor() }

    private fun resolveService(serviceInfo: NsdServiceInfo, onPeerFound: (PeerDevice) -> Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            resolveServiceModern(serviceInfo, onPeerFound)
        } else {
            resolveServiceLegacy(serviceInfo, onPeerFound)
        }
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun resolveServiceModern(serviceInfo: NsdServiceInfo, onPeerFound: (PeerDevice) -> Unit) {
        val serviceName = serviceInfo.serviceName
        if (activeServiceInfoCallbacks.containsKey(serviceName)) return
        val callback = object : NsdManager.ServiceInfoCallback {
            override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {
                Log.w(TAG, "NSD ServiceInfo callback registration failed ($errorCode) for $serviceName")
                activeServiceInfoCallbacks.remove(serviceName)
            }

            override fun onServiceUpdated(updatedInfo: NsdServiceInfo) {
                val host = updatedInfo.hostAddresses.firstOrNull { !it.isLoopbackAddress }?.hostAddress
                    ?: updatedInfo.hostAddresses.firstOrNull()?.hostAddress
                    ?: return
                emitResolvedPeer(updatedInfo.serviceName, host, updatedInfo.port, onPeerFound)
            }

            override fun onServiceLost() {
                activeServiceInfoCallbacks.remove(serviceName)
            }

            override fun onServiceInfoCallbackUnregistered() {
                activeServiceInfoCallbacks.remove(serviceName)
            }
        }
        try {
            activeServiceInfoCallbacks[serviceName] = callback
            nsdManager?.registerServiceInfoCallback(serviceInfo, nsdExecutor, callback)
        } catch (e: Exception) {
            activeServiceInfoCallbacks.remove(serviceName)
            Log.e(TAG, "Error registering NSD service info callback", e)
        }
    }

    @Suppress("DEPRECATION")
    private fun resolveServiceLegacy(serviceInfo: NsdServiceInfo, onPeerFound: (PeerDevice) -> Unit) {
        val resolver = object : NsdManager.ResolveListener {
            override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                Log.w(TAG, "NSD Resolve failed for ${serviceInfo.serviceName}: $errorCode")
            }

            override fun onServiceResolved(resolvedInfo: NsdServiceInfo) {
                val host = resolvedInfo.host?.hostAddress ?: return
                emitResolvedPeer(resolvedInfo.serviceName, host, resolvedInfo.port, onPeerFound)
            }
        }

        try {
            nsdManager?.resolveService(serviceInfo, resolver)
        } catch (e: Exception) {
            Log.e(TAG, "Error initiating NSD resolve", e)
        }
    }

    private fun emitResolvedPeer(
        serviceName: String,
        host: String,
        port: Int,
        onPeerFound: (PeerDevice) -> Unit
    ) {
        val localIp = NetworkUtils.getLocalIpAddress()
        if (host == localIp && port == DEFAULT_PORT) {
            return
        }

        val displayName = serviceName
            .removePrefix("Astron-")
            .substringBeforeLast('-')
            .ifBlank { "Nearby Device" }

        val peer = PeerDevice(
            id = "$host:$port",
            name = displayName,
            hostAddress = host,
            port = port,
            transportType = TransportType.LOCAL_WIFI,
            signalStrength = 95
        )
        onPeerFound(peer)
    }

    fun stopDiscovery() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                activeServiceInfoCallbacks.values.forEach { cb ->
                    runCatching {
                        @Suppress("UNCHECKED_CAST")
                        nsdManager?.unregisterServiceInfoCallback(cb as NsdManager.ServiceInfoCallback)
                    }
                }
                activeServiceInfoCallbacks.clear()
            }
            discoveryListener?.let { nsdManager?.stopServiceDiscovery(it) }
        } catch (_: Throwable) {}
        discoveryListener = null
        isDiscovering = false
    }

    /**
     * SENDER: Sends a batch of files to a remote peer over a high-speed TCP socket,
     * utilizing multi-stream parallel socket dispatch when MAX_SPEED is enabled.
     */
    suspend fun sendFiles(
        peer: PeerDevice,
        manifest: TransferManifest,
        items: List<TransferItem>,
        priority: TransferPriority = TransferPriority.BALANCED,
        onProgress: (transferredBytes: Long, totalBytes: Long, activeFileName: String) -> Unit,
        onFileVerified: (fileId: String) -> Unit,
        isCancelled: () -> Boolean,
        awaitUnpause: suspend () -> Unit = {},
        onSecurityCodeDerived: ((sessionId: String, sasCode: String) -> Unit)? = null
    ): Boolean = withContext(Dispatchers.IO) {
        val chunkSize = getChunkBufferSize(priority)
        val totalTransferred = AtomicLong(0L)
        val itemQueue = ConcurrentLinkedQueue(items)

        var primarySocket: Socket? = null
        try {
            var lastConnectEx: Exception? = null
            for (attempt in 1..3) {
                try {
                    val s = Socket().apply {
                        tcpNoDelay = true
                        keepAlive = true
                        sendBufferSize = chunkSize
                        connect(InetSocketAddress(peer.hostAddress, peer.port), 7_000)
                    }
                    primarySocket = s
                    break
                } catch (e: Exception) {
                    lastConnectEx = e
                    if (attempt < 3 && !isCancelled()) {
                        kotlinx.coroutines.delay(250L * attempt)
                    }
                }
            }
            if (primarySocket == null) {
                throw lastConnectEx ?: java.io.IOException("Could not connect to ${peer.hostAddress}:${peer.port}")
            }

            val outStream = DataOutputStream(BufferedOutputStream(primarySocket.getOutputStream(), chunkSize))
            val inStream = DataInputStream(BufferedInputStream(primarySocket.getInputStream()))

            // 1. Handshake with Ephemeral ECDH (NIST P-256) for Perfect Forward Secrecy (PFS)
            val senderEcKeyPair = CryptoManager.generateEcKeyPair()
            val senderPubKeyBytes = CryptoManager.exportPublicKey(senderEcKeyPair.public)

            val handshakeStartNs = System.nanoTime()
            outStream.writeByte(OP_HANDSHAKE_ECDH_REQ.toInt())
            outStream.writeUTF(manifest.sessionId)
            outStream.writeUTF(manifest.senderDeviceName)
            outStream.writeInt(senderPubKeyBytes.size)
            outStream.write(senderPubKeyBytes)
            outStream.flush()

            val respOp = inStream.readByte()
            val rttMs = ((System.nanoTime() - handshakeStartNs) / 1_000_000L).coerceAtLeast(1L)

            val sessionKey: SecretKey = when (respOp) {
                OP_HANDSHAKE_ECDH_RESP -> {
                    val peerKeyLen = inStream.readInt()
                    if (peerKeyLen <= 0 || peerKeyLen > 2048) {
                        Log.e(TAG, "Invalid peer public key length: $peerKeyLen")
                        return@withContext false
                    }
                    val peerPubKeyBytes = ByteArray(peerKeyLen)
                    inStream.readFully(peerPubKeyBytes)
                    CryptoManager.deriveSharedSecretEcdh(
                        privateKey = senderEcKeyPair.private,
                        peerPublicKeyBytes = peerPubKeyBytes,
                        salt = manifest.sessionId.toByteArray(Charsets.UTF_8),
                        info = "Astron-ECDH-Session-${manifest.sessionId}"
                    )
                }
                else -> {
                    Log.e(TAG, "Rejected unauthenticated or unsupported handshake response (op=$respOp)")
                    return@withContext false
                }
            }

            // Dynamically scale chunk buffer size based on real-time RTT
            val dynamicChunkSize = calculateDynamicChunkSize(rttMs, priority)
            onSecurityCodeDerived?.invoke(
                manifest.sessionId,
                CryptoManager.computeSessionSas(sessionKey, manifest.sessionId)
            )
            Log.d(TAG, "Dynamic chunk size adapted to ${dynamicChunkSize / 1024} KB (RTT=${rttMs}ms, priority=$priority)")

            // 2. Send AES-256-GCM Encrypted Manifest JSON (protects filenames & hashes on LAN)
            val manifestJson = json.encodeToString(manifest)
            val manifestBytes = manifestJson.toByteArray(Charsets.UTF_8)
            val encryptedManifest = CryptoManager.encryptAesGcm(manifestBytes, sessionKey)
            outStream.writeByte(OP_MANIFEST_ENC.toInt())
            outStream.writeInt(encryptedManifest.size)
            outStream.write(encryptedManifest)
            outStream.flush()

            // Wait for receiver manifest approval before streaming chunks
            val manifestAck = inStream.readByte()
            if (manifestAck != OP_MANIFEST_ACK) {
                Log.w(TAG, "Transfer was cancelled or rejected by receiver (ack=$manifestAck)")
                return@withContext false
            }

            val maxStreams = if (priority == TransferPriority.MAX_SPEED && items.size > 1) 3.coerceAtMost(items.size) else 1

            if (maxStreams <= 1) {
                // Single-stream sequential transmission
                val streamed = sendStreamItems(
                    outStream = outStream,
                    itemQueue = itemQueue,
                    sessionKey = sessionKey,
                    chunkSize = dynamicChunkSize,
                    manifest = manifest,
                    priority = priority,
                    totalTransferred = totalTransferred,
                    onProgress = onProgress,
                    onFileVerified = onFileVerified,
                    isCancelled = isCancelled,
                    awaitUnpause = awaitUnpause
                )
                if (streamed) {
                    outStream.writeByte(OP_TRANSFER_COMPLETE.toInt())
                    outStream.flush()
                    try {
                        primarySocket.soTimeout = 15_000
                        inStream.readByte()
                    } catch (_: Exception) {}
                }
                return@withContext streamed
            } else {
                // Multi-Stream Parallel Socket Acceleration
                val allStreamsOk = coroutineScope {
                    val deferreds = (0 until maxStreams).map { streamIndex ->
                        async(Dispatchers.IO) {
                            if (streamIndex == 0) {
                                sendStreamItems(
                                    outStream = outStream,
                                    itemQueue = itemQueue,
                                    sessionKey = sessionKey,
                                    chunkSize = dynamicChunkSize,
                                    manifest = manifest,
                                    priority = priority,
                                    totalTransferred = totalTransferred,
                                    onProgress = onProgress,
                                    onFileVerified = onFileVerified,
                                    isCancelled = isCancelled,
                                    awaitUnpause = awaitUnpause
                                )
                            } else {
                                var workerSocket: Socket? = null
                                var enteredStreaming = false
                                try {
                                    workerSocket = Socket().apply {
                                        tcpNoDelay = true
                                        keepAlive = true
                                        sendBufferSize = chunkSize
                                        connect(InetSocketAddress(peer.hostAddress, peer.port), 10_000)
                                    }
                                    val workerOut = DataOutputStream(BufferedOutputStream(workerSocket.getOutputStream(), chunkSize))
                                    val workerIn = DataInputStream(BufferedInputStream(workerSocket.getInputStream()))

                                    // Handshake worker with mandatory ECDH PFS
                                    val workerKeyPair = CryptoManager.generateEcKeyPair()
                                    val workerPubKeyBytes = CryptoManager.exportPublicKey(workerKeyPair.public)

                                    workerOut.writeByte(OP_HANDSHAKE_ECDH_REQ.toInt())
                                    workerOut.writeUTF(manifest.sessionId)
                                    workerOut.writeUTF(manifest.senderDeviceName)
                                    workerOut.writeInt(workerPubKeyBytes.size)
                                    workerOut.write(workerPubKeyBytes)
                                    workerOut.flush()

                                    val wResp = workerIn.readByte()
                                    val workerSessionKey = when (wResp) {
                                        OP_HANDSHAKE_ECDH_RESP -> {
                                            val wPeerKeyLen = workerIn.readInt()
                                            if (wPeerKeyLen <= 0 || wPeerKeyLen > 2048) {
                                                Log.e(TAG, "Invalid worker peer key length: $wPeerKeyLen")
                                                return@async false
                                            }
                                            val wPeerKeyBytes = ByteArray(wPeerKeyLen)
                                            workerIn.readFully(wPeerKeyBytes)
                                            CryptoManager.deriveSharedSecretEcdh(
                                                privateKey = workerKeyPair.private,
                                                peerPublicKeyBytes = wPeerKeyBytes,
                                                salt = manifest.sessionId.toByteArray(Charsets.UTF_8),
                                                info = "Astron-ECDH-Session-${manifest.sessionId}"
                                            )
                                        }
                                        else -> null
                                    }

                                    if (workerSessionKey != null) {
                                        val encWorkerManifest = CryptoManager.encryptAesGcm(manifestBytes, workerSessionKey)
                                        workerOut.writeByte(OP_MANIFEST_ENC.toInt())
                                        workerOut.writeInt(encWorkerManifest.size)
                                        workerOut.write(encWorkerManifest)
                                        workerOut.flush()

                                        val wAck = workerIn.readByte()
                                        if (wAck == OP_MANIFEST_ACK) {
                                            enteredStreaming = true
                                            val wOk = sendStreamItems(
                                                outStream = workerOut,
                                                itemQueue = itemQueue,
                                                sessionKey = workerSessionKey,
                                                chunkSize = dynamicChunkSize,
                                                manifest = manifest,
                                                priority = priority,
                                                totalTransferred = totalTransferred,
                                                onProgress = onProgress,
                                                onFileVerified = onFileVerified,
                                                isCancelled = isCancelled,
                                                awaitUnpause = awaitUnpause
                                            )
                                            if (wOk) {
                                                workerOut.writeByte(OP_STREAM_DONE.toInt())
                                                workerOut.flush()
                                                workerSocket.soTimeout = 15_000
                                                workerIn.readByte() == OP_STREAM_DONE
                                            } else {
                                                false
                                            }
                                        } else {
                                            false
                                        }
                                    } else {
                                        false
                                    }
                                } catch (e: Exception) {
                                    Log.w(TAG, "Worker stream $streamIndex failed (enteredStreaming=$enteredStreaming)", e)
                                    !enteredStreaming
                                } finally {
                                    try { workerSocket?.close() } catch (_: Exception) {}
                                }
                            }
                        }
                    }
                    val results = deferreds.awaitAll()
                    results.isNotEmpty() && results.all { it } && itemQueue.isEmpty()
                }
                if (allStreamsOk) {
                    outStream.writeByte(OP_TRANSFER_COMPLETE.toInt())
                    outStream.flush()
                    try {
                        primarySocket.soTimeout = 15_000
                        inStream.readByte()
                    } catch (_: Exception) {}
                }
                return@withContext allStreamsOk
            }
        } catch (e: Exception) {
            Log.e(TAG, "LAN sendFiles failed", e)
            return@withContext false
        } finally {
            try { primarySocket?.close() } catch (_: Exception) {}
        }
    }

    private suspend fun sendStreamItems(
        outStream: DataOutputStream,
        itemQueue: ConcurrentLinkedQueue<TransferItem>,
        sessionKey: SecretKey,
        chunkSize: Int,
        manifest: TransferManifest,
        priority: TransferPriority,
        totalTransferred: AtomicLong,
        onProgress: (transferredBytes: Long, totalBytes: Long, activeFileName: String) -> Unit,
        onFileVerified: (fileId: String) -> Unit,
        isCancelled: () -> Boolean,
        awaitUnpause: suspend () -> Unit
    ): Boolean {
        var currentChunkSize = chunkSize
        var buffer = ByteArray(currentChunkSize)

        while (true) {
            val item = itemQueue.poll() ?: break

            if (isCancelled()) {
                outStream.writeByte(OP_CANCEL.toInt())
                outStream.flush()
                return false
            }

            val startOffset = item.transferredBytes
            val inputStream = try {
                storageManager.openItemInputStreamAtOffset(item, startOffset)
            } catch (e: Exception) {
                Log.e(TAG, "Error opening input stream for ${item.name}", e)
                null
            }

            if (inputStream == null) {
                Log.e(TAG, "Unable to open input stream for ${item.name}; aborting stream")
                outStream.writeByte(OP_CANCEL.toInt())
                outStream.flush()
                return false
            }

            if (startOffset > 0L) {
                outStream.writeByte(OP_FILE_RESUME.toInt())
                outStream.writeUTF(item.id)
                outStream.writeUTF(item.name)
                outStream.writeLong(item.size)
                outStream.writeLong(startOffset)
            } else {
                outStream.writeByte(OP_FILE_START.toInt())
                outStream.writeUTF(item.id)
                outStream.writeUTF(item.name)
                outStream.writeLong(item.size)
            }
            outStream.flush()

            // Stream chunks with dynamic RTT backpressure adaptation
            var bytesRead: Int
            var fileTransferred = 0L

            inputStream.use { stream ->
                while (stream.read(buffer).also { bytesRead = it } != -1) {
                    if (isCancelled()) {
                        outStream.writeByte(OP_CANCEL.toInt())
                        outStream.flush()
                        return false
                    }
                    awaitUnpause()

                    val plainChunk = if (bytesRead == buffer.size) buffer else buffer.copyOf(bytesRead)
                    val encryptedChunk = CryptoManager.encryptAesGcm(plainChunk, sessionKey)

                    val writeStart = System.currentTimeMillis()
                    outStream.writeByte(OP_CHUNK.toInt())
                    outStream.writeInt(encryptedChunk.size)
                    outStream.write(encryptedChunk)
                    outStream.flush()
                    val writeDuration = System.currentTimeMillis() - writeStart

                    // Dynamic adaptation: back off chunk size if socket buffer stalls
                    if (writeDuration > 300 && currentChunkSize > MIN_CHUNK_SIZE) {
                        currentChunkSize = (currentChunkSize / 2).coerceAtLeast(MIN_CHUNK_SIZE)
                        buffer = ByteArray(currentChunkSize)
                    } else if (writeDuration < 15 && currentChunkSize < MAX_CHUNK_SIZE && priority == TransferPriority.MAX_SPEED) {
                        currentChunkSize = (currentChunkSize * 2).coerceAtMost(MAX_CHUNK_SIZE)
                        buffer = ByteArray(currentChunkSize)
                    }

                    fileTransferred += bytesRead
                    val total = totalTransferred.addAndGet(bytesRead.toLong())
                    onProgress(total, manifest.totalBytes, item.name)

                    if (priority == TransferPriority.BATTERY_SAVER) {
                        yield()
                    }
                }
            }

            outStream.writeByte(OP_FILE_END.toInt())
            outStream.writeUTF(item.id)
            outStream.flush()

            onFileVerified(item.id)
        }

        return true
    }

    /**
     * RECEIVER: Starts listening on a local port for incoming transfers.
     */
    suspend fun startReceiverServer(
        port: Int = DEFAULT_PORT,
        priority: TransferPriority = TransferPriority.BALANCED,
        onIncomingRequest: suspend (manifest: TransferManifest) -> Boolean,
        onProgress: (transferredBytes: Long, totalBytes: Long, activeFileName: String) -> Unit,
        onFileCompleted: (fileId: String, file: File, checksumVerified: Boolean) -> Unit,
        onTransferCompleted: ((sessionId: String) -> Unit)? = null,
        onTransferFailed: ((sessionId: String, error: String) -> Unit)? = null,
        isCancelled: () -> Boolean,
        awaitUnpause: suspend () -> Unit = {},
        onServerListening: ((port: Int) -> Unit)? = null,
        onSecurityCodeDerived: ((sessionId: String, sasCode: String) -> Unit)? = null
    ) = withContext(Dispatchers.IO) {
        val chunkSize = getChunkBufferSize(priority)
        try {
            serverSocket = ServerSocket(port).apply {
                reuseAddress = true
                receiveBufferSize = chunkSize
            }
            val actualPort = serverSocket?.localPort ?: port
            Log.d(TAG, "Receiver server listening on port $actualPort")
            onServerListening?.invoke(actualPort)

            coroutineScope {
                while (isActive && !isCancelled()) {
                    val clientSocket = try {
                        serverSocket?.accept() ?: break
                    } catch (_: Exception) {
                        break
                    }

                    clientSocket.tcpNoDelay = true
                    clientSocket.keepAlive = true
                    clientSocket.receiveBufferSize = chunkSize

                    // Handle each transfer with bounded concurrent connection limit
                    launch(Dispatchers.IO) {
                        if (!connectionSemaphore.tryAcquire()) {
                            try { clientSocket.close() } catch (_: Exception) {}
                            return@launch
                        }
                        try {
                            handleIncomingConnection(
                                clientSocket,
                                chunkSize,
                                onIncomingRequest,
                                onProgress,
                                onFileCompleted,
                                onTransferCompleted,
                                onTransferFailed,
                                isCancelled,
                                awaitUnpause,
                                onSecurityCodeDerived
                            )
                        } finally {
                            connectionSemaphore.release()
                        }
                    }
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            if (!isCancelled() && serverSocket?.isClosed == false) {
                Log.e(TAG, "Receiver server exception", e)
            }
        } finally {
            stopReceiverServer()
        }
    }

    private suspend fun handleIncomingConnection(
        socket: Socket,
        chunkSize: Int,
        onIncomingRequest: suspend (manifest: TransferManifest) -> Boolean,
        onProgress: (transferredBytes: Long, totalBytes: Long, activeFileName: String) -> Unit,
        onFileCompleted: (fileId: String, file: File, checksumVerified: Boolean) -> Unit,
        onTransferCompleted: ((sessionId: String) -> Unit)? = null,
        onTransferFailed: ((sessionId: String, error: String) -> Unit)? = null,
        isCancelled: () -> Boolean,
        awaitUnpause: suspend () -> Unit = {},
        onSecurityCodeDerived: ((sessionId: String, sasCode: String) -> Unit)? = null
    ) = withContext(Dispatchers.IO) {
        var currentWriteSession: StorageManager.FileWriteSession? = null
        var manifest: TransferManifest? = null
        var currentStagingFile: File? = null
        var currentFinalFile: File? = null
        try {
            val inStream = DataInputStream(BufferedInputStream(socket.getInputStream(), chunkSize))
            val outStream = DataOutputStream(BufferedOutputStream(socket.getOutputStream()))

            // 1. Handshake with ECDH
            val handshakeOp = inStream.readByte()
            val (sessionId, senderName, sessionKey) = when (handshakeOp) {
                OP_HANDSHAKE_ECDH_REQ -> {
                    val sId = inStream.readUTF()
                    val sName = inStream.readUTF()
                    val peerKeyLen = inStream.readInt()
                    if (peerKeyLen <= 0 || peerKeyLen > 2048) {
                        socket.close()
                        return@withContext
                    }
                    val peerPubKeyBytes = ByteArray(peerKeyLen)
                    inStream.readFully(peerPubKeyBytes)

                    val receiverKeyPair = CryptoManager.generateEcKeyPair()
                    val receiverPubKeyBytes = CryptoManager.exportPublicKey(receiverKeyPair.public)
                    val key = CryptoManager.deriveSharedSecretEcdh(
                        privateKey = receiverKeyPair.private,
                        peerPublicKeyBytes = peerPubKeyBytes,
                        salt = sId.toByteArray(Charsets.UTF_8),
                        info = "Astron-ECDH-Session-$sId"
                    )

                    outStream.writeByte(OP_HANDSHAKE_ECDH_RESP.toInt())
                    outStream.writeInt(receiverPubKeyBytes.size)
                    outStream.write(receiverPubKeyBytes)
                    outStream.flush()
                    Triple(sId, sName, key)
                }
                else -> {
                    Log.w(TAG, "Rejected unsupported/legacy handshake opcode: $handshakeOp")
                    socket.close()
                    return@withContext
                }
            }

            // 2. Read ECDH-encrypted Manifest (fail closed on unencrypted manifest downgrade)
            val manifestOp = inStream.readByte()
            if (manifestOp != OP_MANIFEST_ENC) {
                Log.w(TAG, "Rejected unencrypted or unexpected manifest opcode: $manifestOp")
                socket.close()
                return@withContext
            }
            val manifestLen = inStream.readInt()
            if (manifestLen <= 28 || manifestLen > 10 * 1024 * 1024) {
                socket.close()
                return@withContext
            }
            val encManifestBytes = ByteArray(manifestLen)
            inStream.readFully(encManifestBytes)
            val manifestBytes = CryptoManager.decryptAesGcm(encManifestBytes, sessionKey)

            val parsedManifest = json.decodeFromString<TransferManifest>(String(manifestBytes, Charsets.UTF_8))
            if (parsedManifest.sessionId != sessionId) {
                Log.w(TAG, "Rejected mismatched sessionId in encrypted manifest")
                socket.close()
                return@withContext
            }
            manifest = parsedManifest
            onSecurityCodeDerived?.invoke(
                parsedManifest.sessionId,
                CryptoManager.computeSessionSas(sessionKey, parsedManifest.sessionId)
            )

            // Ask user for approval if not already approved (bounded & TTL-scoped)
            val approvalKey = sessionApprovalKey(parsedManifest.sessionId, parsedManifest.senderDeviceId)
            val approved = if (isSessionApproved(approvalKey)) {
                true
            } else {
                val userApproved = onIncomingRequest(parsedManifest)
                if (userApproved) {
                    rememberApprovedSession(approvalKey)
                }
                userApproved
            }

            if (!approved) {
                outStream.writeByte(OP_CANCEL.toInt())
                outStream.flush()
                socket.close()
                return@withContext
            }

            // Acknowledge manifest acceptance to sender
            outStream.writeByte(OP_MANIFEST_ACK.toInt())
            outStream.flush()

            val sessionTransferred = sessionProgressMap.getOrPut(parsedManifest.sessionId) { AtomicLong(0L) }

            // Map of file metadata by ID
            val manifestMap = parsedManifest.items.associateBy { it.id }

            // 3. Receive Files (atomic .astron_tmp staging until transfer & SHA-256 complete)
            var currentItem: ManifestItem? = null
            var currentFileBytes = 0L

            while (isActive && !isCancelled()) {
                val op = inStream.readByte()
                when (op) {
                    OP_FILE_START -> {
                        val fileId = inStream.readUTF()
                        val fileName = inStream.readUTF()
                        val fileSize = inStream.readLong()

                        currentItem = manifestMap[fileId]
                        val relPath = currentItem?.relativePath ?: ""
                        val target = storageManager.prepareDestinationFile(
                            fileName,
                            relPath,
                            com.astron.app.core.model.DuplicateAction.KEEP_BOTH
                        )
                        val staging = storageManager.getStagingFile(target)
                        if (staging.exists()) staging.delete()
                        currentFinalFile = target
                        currentStagingFile = staging
                        currentFileBytes = 0L
                        currentWriteSession?.close()
                        currentWriteSession = storageManager.openWriteSession(staging, 0L)
                    }
                    OP_FILE_RESUME -> {
                        val fileId = inStream.readUTF()
                        val fileName = inStream.readUTF()
                        val fileSize = inStream.readLong()
                        val resumeOffset = inStream.readLong()
                        if (resumeOffset < 0L || (fileSize >= 0L && resumeOffset > fileSize)) {
                            Log.w(TAG, "Rejected invalid resumeOffset=$resumeOffset for size=$fileSize")
                            outStream.writeByte(OP_CANCEL.toInt())
                            outStream.flush()
                            break
                        }

                        currentItem = manifestMap[fileId]
                        val relPath = currentItem?.relativePath ?: ""
                        val target = storageManager.prepareDestinationFile(
                            fileName,
                            relPath,
                            com.astron.app.core.model.DuplicateAction.KEEP_BOTH,
                            isResume = true
                        )
                        val staging = storageManager.getStagingFile(target)
                        currentFinalFile = target
                        currentStagingFile = staging
                        currentFileBytes = resumeOffset
                        currentWriteSession?.close()
                        currentWriteSession = storageManager.openWriteSession(staging, resumeOffset)
                    }
                    OP_CHUNK -> {
                        val chunkLen = inStream.readInt()
                        if (chunkLen <= 0 || chunkLen > MAX_ALLOWED_CHUNK_SIZE) {
                            socket.close()
                            return@withContext
                        }
                        val encryptedBuffer = ByteArray(chunkLen)
                        inStream.readFully(encryptedBuffer, 0, chunkLen)

                        val plainChunk = CryptoManager.decryptAesGcm(encryptedBuffer, sessionKey)

                        awaitUnpause()
                        currentWriteSession?.writeChunk(plainChunk, plainChunk.size)
                        currentFileBytes += plainChunk.size
                        val totalSoFar = sessionTransferred.addAndGet(plainChunk.size.toLong())
                        (currentFinalFile ?: currentStagingFile)?.let { target ->
                            onProgress(totalSoFar, parsedManifest.totalBytes, target.name)
                        }
                    }
                    OP_FILE_END -> {
                        val fileId = inStream.readUTF()
                        currentWriteSession?.close()
                        currentWriteSession = null

                        val staging = currentStagingFile
                        val finalTarget = currentFinalFile
                        if (staging != null && finalTarget != null) {
                            // Mandatory cryptographic SHA-256 verification before atomic commit (fail closed on missing hash)
                            val expectedSha = currentItem?.checksumSha256
                            val isVerified = if (!expectedSha.isNullOrBlank()) {
                                val actualSha = CryptoManager.computeSha256(staging.inputStream())
                                CryptoManager.constantTimeEquals(actualSha.lowercase(), expectedSha.lowercase())
                            } else {
                                false
                            }
                            if (!isVerified) {
                                staging.delete()
                                onFileCompleted(fileId, finalTarget, false)
                            } else {
                                val committed = storageManager.commitStagingFile(staging, finalTarget)
                                onFileCompleted(fileId, committed, true)
                            }
                        }
                        currentStagingFile = null
                        currentFinalFile = null
                        currentItem = null
                    }
                    OP_STREAM_DONE -> {
                        // Secondary multi-stream worker finished its slice cleanly; ACK so primary waits for receiver disk flush + SHA-256
                        outStream.writeByte(OP_STREAM_DONE.toInt())
                        outStream.flush()
                        break
                    }
                    OP_TRANSFER_COMPLETE -> {
                        outStream.writeByte(OP_TRANSFER_COMPLETE.toInt())
                        outStream.flush()
                        approvedSessions.remove(approvalKey)
                        sessionProgressMap.remove(parsedManifest.sessionId)
                        onTransferCompleted?.invoke(parsedManifest.sessionId)
                        break
                    }
                    OP_CANCEL -> {
                        currentWriteSession?.close()
                        currentWriteSession = null
                        currentStagingFile?.delete()
                        currentStagingFile = null
                        currentFinalFile = null
                        approvedSessions.remove(approvalKey)
                        sessionProgressMap.remove(parsedManifest.sessionId)
                        onTransferFailed?.invoke(parsedManifest.sessionId, "Cancelled by sender")
                        break
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error handling incoming LAN transfer", e)
            manifest?.sessionId?.let { sId ->
                sessionProgressMap.remove(sId)
                onTransferFailed?.invoke(sId, e.message ?: "Transfer error")
            }
        } finally {
            try { currentWriteSession?.close() } catch (_: Exception) {}
            try { socket.close() } catch (_: Exception) {}
        }
    }

    fun stopReceiverServer() {
        try {
            serverSocket?.close()
        } catch (_: Exception) {}
        serverSocket = null
        approvedSessions.clear()
        sessionProgressMap.clear()
    }
}
