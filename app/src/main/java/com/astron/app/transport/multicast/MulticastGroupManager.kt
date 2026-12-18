package com.astron.app.transport.multicast

import android.content.Context
import android.net.wifi.WifiManager
import androidx.core.net.toUri
import com.astron.app.core.model.TransferItem
import com.astron.app.core.model.TransferManifest
import com.astron.app.core.security.CryptoManager
import com.astron.app.core.storage.StorageManager
import com.astron.app.core.util.AstronLog
import com.astron.app.core.util.Base64Compat
import com.astron.app.core.util.NetworkUtils
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.RandomAccessFile
import java.net.DatagramPacket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.nio.ByteBuffer
import java.security.KeyPair
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.CRC32
import javax.crypto.SecretKey
import javax.inject.Inject
import javax.inject.Singleton

data class MulticastGroupStatus(
    val isRunning: Boolean = false,
    val isSender: Boolean = false,
    val connectedReceivers: Int = 0,
    val totalTransferredBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val currentFileName: String = "",
    val lastError: String? = null
)

@Serializable
internal data class MulticastAnnounceHeader(
    val sessionId: String,
    val senderDeviceName: String,
    val senderPubKeyB64: String
)

@Serializable
internal data class MulticastGroupBootstrap(
    val groupSecretB64: String,
    val manifest: TransferManifest
)

@Singleton
class MulticastGroupManager @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val storageManager: StorageManager
) {
    companion object {
        const val TAG = "MulticastGroupManager"
        const val MULTICAST_IP = "239.255.42.99"
        const val MULTICAST_PORT = 52738
        const val MAGIC = 0x4153544D // "ASTM" in ASCII
        const val CHUNK_DATA_SIZE = 1400 // Fits within standard 1500 MTU without IP fragmentation
        const val FEC_BLOCK_SIZE = 4 // 1 parity chunk per 4 data chunks

        // OpCodes
        const val OP_ANNOUNCE: Byte = 0x01
        const val OP_CHUNK: Byte = 0x02
        const val OP_PARITY: Byte = 0x03
        const val OP_ACK_REQ: Byte = 0x04
        const val OP_NACK: Byte = 0x05
        const val OP_COMPLETE: Byte = 0x06
        const val OP_PEER_READY: Byte = 0x07
        const val OP_GROUP_KEY: Byte = 0x08
        const val MAX_CACHED_CHUNKS = 256

        internal fun deriveGroupKeyFromSecret(groupSecretB64: String, sessionId: String): SecretKey =
            CryptoManager.deriveKeyFromToken(
                token = groupSecretB64,
                salt = sessionId.toByteArray(Charsets.UTF_8),
                info = "Astron-Multicast-AES256-v2"
            )

        fun computeCrc32(data: ByteArray, offset: Int = 0, length: Int = data.size): Long {
            val crc = CRC32()
            crc.update(data, offset, length)
            return crc.value
        }

        fun xorParity(chunks: List<ByteArray>): ByteArray {
            if (chunks.isEmpty()) return ByteArray(0)
            val maxLen = chunks.maxOf { it.size }
            val parity = ByteArray(maxLen)
            for (chunk in chunks) {
                for (i in chunk.indices) {
                    parity[i] = (parity[i].toInt() xor chunk[i].toInt()).toByte()
                }
            }
            return parity
        }

        fun recoverMissingChunk(availableChunks: List<ByteArray>, parityChunk: ByteArray): ByteArray {
            val maxLen = (availableChunks + listOf(parityChunk)).maxOf { it.size }
            val recovered = parityChunk.copyOf(maxLen)
            for (chunk in availableChunks) {
                for (i in chunk.indices) {
                    recovered[i] = (recovered[i].toInt() xor chunk[i].toInt()).toByte()
                }
            }
            return recovered
        }

        fun sendNack(
            socket: MulticastSocket,
            groupAddress: InetAddress,
            fileId: String,
            chunkIndex: Int,
            port: Int = MULTICAST_PORT
        ) {
            val fBytes = fileId.toByteArray(Charsets.UTF_8)
            val buf = ByteBuffer.allocate(4 + 1 + 2 + fBytes.size + 4)
            buf.putInt(MAGIC)
            buf.put(OP_NACK)
            buf.putShort(fBytes.size.toShort())
            buf.put(fBytes)
            buf.putInt(chunkIndex)
            try {
                val packet = DatagramPacket(buf.array(), buf.array().size, groupAddress, port)
                socket.send(packet)
            } catch (_: Exception) {}
        }

        internal fun verifySha256Matches(file: File, expectedHash: String?): Boolean {
            if (expectedHash.isNullOrBlank()) return false
            if (!file.exists()) return false
            return runCatching {
                val actual = file.inputStream().use { CryptoManager.computeSha256(it) }
                CryptoManager.constantTimeEquals(actual.lowercase(), expectedHash.lowercase())
            }.getOrDefault(false)
        }
    }

    private val json = Json { ignoreUnknownKeys = true }
    private var multicastLock: WifiManager.MulticastLock? = null
    private var activeSocket: MulticastSocket? = null
    @Volatile
    private var isCancelledFlag = false

    private val _status = MutableStateFlow(MulticastGroupStatus())
    val status: StateFlow<MulticastGroupStatus> = _status.asStateFlow()

    private fun acquireMulticastLock() {
        try {
            val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            multicastLock = wifiManager?.createMulticastLock("AstronMulticastLock")?.apply {
                setReferenceCounted(false)
                acquire()
            }
            AstronLog.d(TAG, "MulticastLock acquired")
        } catch (t: Throwable) {
            AstronLog.w(TAG, "Could not acquire MulticastLock", t)
        }
    }

    private fun releaseMulticastLock() {
        try {
            multicastLock?.takeIf { it.isHeld }?.release()
            multicastLock = null
        } catch (_: Throwable) {}
    }

    private fun buildEncryptedChunkPacket(
        fileId: String,
        chunkIndex: Int,
        plainChunk: ByteArray,
        groupKey: SecretKey,
        targetAddress: InetAddress,
        targetPort: Int
    ): DatagramPacket {
        val encrypted = CryptoManager.encryptAesGcm(plainChunk, groupKey)
        val crc = computeCrc32(encrypted)
        val nameBytes = fileId.toByteArray(Charsets.UTF_8)
        val pb = ByteBuffer.allocate(4 + 1 + 2 + nameBytes.size + 4 + 4 + 8 + encrypted.size)
        pb.putInt(MAGIC)
        pb.put(OP_CHUNK)
        pb.putShort(nameBytes.size.toShort())
        pb.put(nameBytes)
        pb.putInt(chunkIndex)
        pb.putInt(encrypted.size)
        pb.putLong(crc)
        pb.put(encrypted)
        return DatagramPacket(pb.array(), pb.array().size, targetAddress, targetPort)
    }

    private fun buildEncryptedParityPacket(
        fileId: String,
        blockIndex: Int,
        plainParity: ByteArray,
        groupKey: SecretKey,
        targetAddress: InetAddress,
        targetPort: Int
    ): DatagramPacket {
        val encryptedParity = CryptoManager.encryptAesGcm(plainParity, groupKey)
        val parityCrc = computeCrc32(encryptedParity)
        val nameBytes = fileId.toByteArray(Charsets.UTF_8)
        val parityBuffer = ByteBuffer.allocate(4 + 1 + 2 + nameBytes.size + 4 + 4 + 8 + encryptedParity.size)
        parityBuffer.putInt(MAGIC)
        parityBuffer.put(OP_PARITY)
        parityBuffer.putShort(nameBytes.size.toShort())
        parityBuffer.put(nameBytes)
        parityBuffer.putInt(blockIndex)
        parityBuffer.putInt(encryptedParity.size)
        parityBuffer.putLong(parityCrc)
        parityBuffer.put(encryptedParity)
        return DatagramPacket(parityBuffer.array(), parityBuffer.array().size, targetAddress, targetPort)
    }

    /**
     * SENDER: Broadcasts files via UDP Multicast using CSPRNG group key wrapped over per-peer ECDH,
     * encrypted OP_CHUNK and encrypted OP_PARITY FEC frames, plus ARQ NACK retransmission.
     */
    suspend fun startGroupBroadcast(
        manifest: TransferManifest,
        items: List<TransferItem>,
        onProgress: (transferred: Long, total: Long, activeFileName: String) -> Unit,
        onComplete: (Boolean) -> Unit,
        groupIp: String = MULTICAST_IP,
        groupPort: Int = MULTICAST_PORT
    ) = withContext(Dispatchers.IO) {
        acquireMulticastLock()
        isCancelledFlag = false
        val groupAddress = InetAddress.getByName(groupIp)
        var socket: MulticastSocket? = null

        try {
            val wifiIf = if (groupIp == MULTICAST_IP) NetworkUtils.getActiveWifiNetworkInterface() else null
            socket = MulticastSocket().apply {
                timeToLive = 2
                sendBufferSize = 256 * 1024
                if (wifiIf != null) {
                    try { networkInterface = wifiIf } catch (_: Throwable) {}
                }
            }
            activeSocket = socket
            _status.value = MulticastGroupStatus(
                isRunning = true,
                isSender = true,
                totalBytes = manifest.totalBytes
            )

            // Fresh CSPRNG 256-bit group secret (never derived from plaintext sessionId)
            val groupSecretB64 = Base64Compat.encodeToString(CryptoManager.generateRandomBytes(32))
            val groupKey = deriveGroupKeyFromSecret(groupSecretB64, manifest.sessionId)
            val bootstrapBytes = json.encodeToString(
                MulticastGroupBootstrap(groupSecretB64 = groupSecretB64, manifest = manifest)
            ).toByteArray(Charsets.UTF_8)

            val senderEcKeyPair = CryptoManager.generateEcKeyPair()
            val senderPubB64 = Base64Compat.encodeToString(CryptoManager.exportPublicKey(senderEcKeyPair.public))
            val announceHeader = MulticastAnnounceHeader(
                sessionId = manifest.sessionId,
                senderDeviceName = manifest.senderDeviceName,
                senderPubKeyB64 = senderPubB64
            )

            // 1. Announce minimal session header + ECDH pubkey (no filenames or hashes in plaintext)
            val headerBytes = json.encodeToString(announceHeader).toByteArray(Charsets.UTF_8)
            val announcePacketBuffer = ByteBuffer.allocate(9 + headerBytes.size)
            announcePacketBuffer.putInt(MAGIC)
            announcePacketBuffer.put(OP_ANNOUNCE)
            announcePacketBuffer.putInt(headerBytes.size)
            announcePacketBuffer.put(headerBytes)

            val announcePacket = DatagramPacket(
                announcePacketBuffer.array(),
                announcePacketBuffer.array().size,
                groupAddress,
                groupPort
            )

            val joinedPeers = mutableSetOf<String>()
            repeat(3) {
                socket.send(announcePacket)
                Thread.sleep(80)
            }

            // Wait up to 1100ms for joining receivers sending ephemeral ECDH public keys in OP_PEER_READY
            val readyDeadline = System.currentTimeMillis() + 1100
            val readyBuf = ByteArray(2048)
            val readyPacket = DatagramPacket(readyBuf, readyBuf.size)
            while (System.currentTimeMillis() < readyDeadline && !isCancelledFlag) {
                try {
                    socket.soTimeout = maxOf(1, (readyDeadline - System.currentTimeMillis()).toInt())
                    socket.receive(readyPacket)
                    val bb = ByteBuffer.wrap(readyPacket.data, 0, readyPacket.length)
                    if (bb.remaining() >= 5 && bb.int == MAGIC && bb.get() == OP_PEER_READY) {
                        val peerPubLen = if (bb.remaining() >= 2) (bb.short.toInt() and 0xFFFF) else 0
                        if (peerPubLen in 1..2048 && bb.remaining() >= peerPubLen) {
                            val peerPubBytes = ByteArray(peerPubLen)
                            bb.get(peerPubBytes)
                            val peerKey = "${readyPacket.address?.hostAddress}:${readyPacket.port}"
                            val wrapKey = runCatching {
                                CryptoManager.deriveSharedSecretEcdh(
                                    privateKey = senderEcKeyPair.private,
                                    peerPublicKeyBytes = peerPubBytes,
                                    salt = manifest.sessionId.toByteArray(Charsets.UTF_8),
                                    info = "Astron-Multicast-KeyWrap-${manifest.sessionId}"
                                )
                            }.getOrNull()
                            if (wrapKey != null) {
                                val encBootstrap = CryptoManager.encryptAesGcm(bootstrapBytes, wrapKey)
                                val kb = ByteBuffer.allocate(9 + encBootstrap.size)
                                kb.putInt(MAGIC)
                                kb.put(OP_GROUP_KEY)
                                kb.putInt(encBootstrap.size)
                                kb.put(encBootstrap)
                                val keyPacket = DatagramPacket(
                                    kb.array(),
                                    kb.array().size,
                                    readyPacket.address,
                                    readyPacket.port
                                )
                                repeat(2) { socket.send(keyPacket) }
                                joinedPeers.add(peerKey)
                                _status.value = _status.value.copy(connectedReceivers = joinedPeers.size)
                            }
                        }
                    }
                } catch (_: java.net.SocketTimeoutException) {
                    break
                } catch (_: Exception) {}
            }

            if (joinedPeers.isEmpty()) {
                val noReceiverMsg = "No receivers joined the Wi-Fi multicast group"
                AstronLog.w(TAG, noReceiverMsg)
                _status.value = _status.value.copy(
                    connectedReceivers = 0,
                    lastError = noReceiverMsg
                )
                onComplete(false)
                return@withContext
            }

            var totalBytesSent = 0L
            val sentChunksCache = object : LinkedHashMap<String, ByteArray>(MAX_CACHED_CHUNKS, 0.75f, true) {
                override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ByteArray>?): Boolean {
                    return size > MAX_CACHED_CHUNKS
                }
            }

            fun handleIncomingNacks(timeoutMs: Int) {
                val nackBuf = ByteArray(512)
                val nackPacket = DatagramPacket(nackBuf, nackBuf.size)
                val deadline = System.currentTimeMillis() + timeoutMs
                while (System.currentTimeMillis() < deadline && !isCancelledFlag) {
                    try {
                        socket.soTimeout = maxOf(1, (deadline - System.currentTimeMillis()).toInt())
                        socket.receive(nackPacket)
                        val bb = ByteBuffer.wrap(nackPacket.data, 0, nackPacket.length)
                        if (bb.remaining() >= 5 && bb.int == MAGIC && bb.get() == OP_NACK) {
                            val nLen = bb.short.toInt() and 0xFFFF
                            if (bb.remaining() >= nLen + 4) {
                                val nBytes = ByteArray(nLen)
                                bb.get(nBytes)
                                val nackFileId = String(nBytes, Charsets.UTF_8)
                                val nackChunkIdx = bb.int
                                val cached = synchronized(sentChunksCache) { sentChunksCache["$nackFileId:$nackChunkIdx"] }
                                if (cached != null) {
                                    socket.send(
                                        buildEncryptedChunkPacket(
                                            fileId = nackFileId,
                                            chunkIndex = nackChunkIdx,
                                            plainChunk = cached,
                                            groupKey = groupKey,
                                            targetAddress = groupAddress,
                                            targetPort = groupPort
                                        )
                                    )
                                }
                            }
                        }
                    } catch (_: java.net.SocketTimeoutException) {
                        break
                    } catch (_: Exception) {}
                }
            }

            // 2. Stream encrypted file chunks with encrypted FEC XOR Parity chunks
            for (item in items) {
                if (isCancelledFlag) break
                val inStream = try {
                    val fileUri = item.uri ?: item.uriString.toUri()
                    storageManager.openInputStreamAtOffset(fileUri, 0L)
                } catch (_: Exception) {
                    item.realFilePath?.let { File(it).takeIf { f -> f.exists() }?.inputStream() }
                } ?: continue

                _status.value = _status.value.copy(currentFileName = item.name)

                inStream.use { stream ->
                    val chunkBuffer = ByteArray(CHUNK_DATA_SIZE)
                    val fecBlockChunks = mutableListOf<ByteArray>()
                    var chunkIndex = 0
                    var bytesRead: Int

                    while (stream.read(chunkBuffer).also { bytesRead = it } != -1) {
                        if (isCancelledFlag) break
                        val currentChunk = if (bytesRead == CHUNK_DATA_SIZE) chunkBuffer.copyOf() else chunkBuffer.copyOf(bytesRead)
                        fecBlockChunks.add(currentChunk)
                        synchronized(sentChunksCache) {
                            sentChunksCache["${item.id}:$chunkIndex"] = currentChunk
                        }

                        socket.send(
                            buildEncryptedChunkPacket(
                                fileId = item.id,
                                chunkIndex = chunkIndex,
                                plainChunk = currentChunk,
                                groupKey = groupKey,
                                targetAddress = groupAddress,
                                targetPort = groupPort
                            )
                        )

                        totalBytesSent += bytesRead
                        _status.value = _status.value.copy(totalTransferredBytes = totalBytesSent)
                        onProgress(totalBytesSent, manifest.totalBytes, item.name)

                        // Encrypted Forward Error Correction Parity Chunk
                        if (fecBlockChunks.size == FEC_BLOCK_SIZE) {
                            val parity = xorParity(fecBlockChunks)
                            socket.send(
                                buildEncryptedParityPacket(
                                    fileId = item.id,
                                    blockIndex = chunkIndex / FEC_BLOCK_SIZE,
                                    plainParity = parity,
                                    groupKey = groupKey,
                                    targetAddress = groupAddress,
                                    targetPort = groupPort
                                )
                            )
                            fecBlockChunks.clear()
                        }

                        chunkIndex++
                        Thread.sleep(1)
                    }

                    // Flush residual parity encrypted as well (prevents plaintext leakage on tail chunks!)
                    if (fecBlockChunks.isNotEmpty() && !isCancelledFlag) {
                        val parity = xorParity(fecBlockChunks)
                        socket.send(
                            buildEncryptedParityPacket(
                                fileId = item.id,
                                blockIndex = chunkIndex / FEC_BLOCK_SIZE,
                                plainParity = parity,
                                groupKey = groupKey,
                                targetAddress = groupAddress,
                                targetPort = groupPort
                            )
                        )
                    }
                }
            }

            if (!isCancelledFlag) {
                handleIncomingNacks(200)
                val completeBuf = ByteBuffer.allocate(5)
                completeBuf.putInt(MAGIC)
                completeBuf.put(OP_COMPLETE)
                val compPacket = DatagramPacket(completeBuf.array(), completeBuf.array().size, groupAddress, groupPort)
                repeat(3) {
                    socket.send(compPacket)
                    Thread.sleep(60)
                }
                handleIncomingNacks(150)
            }

            onComplete(!isCancelledFlag)
        } catch (e: Exception) {
            AstronLog.e(TAG, "Multicast group broadcast error", e)
            onComplete(false)
        } finally {
            try { socket?.close() } catch (_: Exception) {}
            activeSocket = null
            releaseMulticastLock()
            _status.value = _status.value.copy(isRunning = false)
        }
    }

    /**
     * RECEIVER: Joins the multicast group, performs ECDH key unwrap for [groupKey],
     * writes chunks + recovered FEC chunks to `.astron_tmp` staging, verifies mandatory SHA-256,
     * and atomically commits verified files.
     */
    suspend fun startGroupReceiver(
        onManifestReceived: (TransferManifest) -> Unit,
        onProgress: (transferred: Long, total: Long, activeFileName: String) -> Unit,
        onFileFinished: (fileId: String, completedFile: File) -> Unit,
        onComplete: (Boolean) -> Unit = {},
        groupIp: String = MULTICAST_IP,
        groupPort: Int = MULTICAST_PORT,
        onReceiverListening: ((Int) -> Unit)? = null
    ) = withContext(Dispatchers.IO) {
        acquireMulticastLock()
        isCancelledFlag = false
        val isMulticastAddr = InetAddress.getByName(groupIp).isMulticastAddress
        val groupAddress = InetAddress.getByName(groupIp)
        val groupSocketAddress = InetSocketAddress(groupAddress, groupPort)
        val wifiIf = if (isMulticastAddr) NetworkUtils.getActiveWifiNetworkInterface() else null
        var socket: MulticastSocket? = null

        val stagingFiles = ConcurrentHashMap<String, File>()
        val targetFiles = ConcurrentHashMap<String, File>()
        val fileWriters = ConcurrentHashMap<String, RandomAccessFile>()

        try {
            socket = MulticastSocket(groupPort).apply {
                reuseAddress = true
                receiveBufferSize = 512 * 1024
                if (isMulticastAddr) {
                    try {
                        if (wifiIf != null) joinGroup(groupSocketAddress, wifiIf) else joinGroup(groupAddress)
                    } catch (_: Exception) {
                        joinGroup(groupAddress)
                    }
                }
            }
            activeSocket = socket
            val boundLocalPort = socket.localPort
            onReceiverListening?.invoke(boundLocalPort)
            _status.value = MulticastGroupStatus(isRunning = true, isSender = false)

            val buffer = ByteArray(65535)
            var activeManifest: TransferManifest? = null
            var activeGroupKey: SecretKey? = null
            var pendingAnnounceHeader: MulticastAnnounceHeader? = null
            var rxEcKeyPair: KeyPair? = null

            val writtenBytesPerFile = ConcurrentHashMap<String, Long>()
            val receivedChunksPerFile = ConcurrentHashMap<String, MutableSet<Int>>()
            val fileBlockChunks = ConcurrentHashMap<String, ConcurrentHashMap<Int, ConcurrentHashMap<Int, ByteArray>>>()
            val committedFiles = ConcurrentHashMap.newKeySet<String>()
            var totalReceived = 0L

            fun openStagingWriter(fileId: String, fileName: String, relativePath: String): RandomAccessFile {
                return fileWriters.getOrPut(fileId) {
                    val dest = storageManager.createDestinationFile(fileName, relativePath)
                    val staging = storageManager.getStagingFile(dest)
                    staging.parentFile?.mkdirs()
                    if (staging.exists()) staging.delete()
                    targetFiles[fileId] = dest
                    stagingFiles[fileId] = staging
                    RandomAccessFile(staging, "rw")
                }
            }

            fun finalizeFileIfVerified(fileId: String, writer: RandomAccessFile?): Boolean {
                val manifestItem = activeManifest?.items?.find { it.id == fileId } ?: return false
                try { writer?.close() } catch (_: Exception) {}
                fileWriters.remove(fileId)
                val staging = stagingFiles.remove(fileId)
                val target = targetFiles.remove(fileId)
                if (staging == null || target == null) return false

                return if (verifySha256Matches(staging, manifestItem.checksumSha256)) {
                    val committed = storageManager.commitStagingFile(staging, target)
                    committedFiles.add(fileId)
                    onFileFinished(fileId, committed)
                    true
                } else {
                    staging.delete()
                    false
                }
            }

            fun decryptAndApplyChunk(fileId: String, chunkIndex: Int, crc: Long, wirePayload: ByteArray): Boolean {
                val gKey = activeGroupKey ?: return false
                val activeM = activeManifest ?: return false
                if (chunkIndex < 0) return false
                if (computeCrc32(wirePayload) != crc) return false
                val payload = try { CryptoManager.decryptAesGcm(wirePayload, gKey) } catch (_: Throwable) { null } ?: return false

                val receivedSet = receivedChunksPerFile.getOrPut(fileId) { ConcurrentHashMap.newKeySet() }
                if (!receivedSet.add(chunkIndex)) return true

                val manifestItem = activeM.items.find { it.id == fileId } ?: return false
                val fileName = CryptoManager.sanitizeFilename(manifestItem.name)
                val writer = openStagingWriter(fileId, fileName, manifestItem.relativePath)

                val offset = chunkIndex.toLong() * CHUNK_DATA_SIZE
                writer.seek(offset)
                writer.write(payload)

                val blockIdx = chunkIndex / FEC_BLOCK_SIZE
                val blocks = fileBlockChunks.getOrPut(fileId) { ConcurrentHashMap() }
                val block = blocks.getOrPut(blockIdx) { ConcurrentHashMap() }
                block[chunkIndex] = payload

                val prev = writtenBytesPerFile[fileId] ?: 0L
                val updated = prev + payload.size
                writtenBytesPerFile[fileId] = updated

                totalReceived += payload.size
                _status.value = _status.value.copy(totalTransferredBytes = totalReceived, currentFileName = fileName)
                onProgress(totalReceived, activeM.totalBytes, fileName)

                if (updated >= manifestItem.size) {
                    fileBlockChunks[fileId]?.remove(blockIdx)
                    finalizeFileIfVerified(fileId, writer)
                }
                return true
            }

            while (isActive && !isCancelledFlag) {
                val packet = DatagramPacket(buffer, buffer.size)
                try {
                    socket.receive(packet)
                } catch (_: Exception) { break }

                if (packet.length < 5) continue
                val byteBuffer = ByteBuffer.wrap(packet.data, 0, packet.length)
                if (byteBuffer.int != MAGIC) continue

                when (byteBuffer.get()) {
                    OP_ANNOUNCE -> {
                        val headerLen = byteBuffer.int
                        if (headerLen in 1..byteBuffer.remaining()) {
                            val headerBytes = ByteArray(headerLen)
                            byteBuffer.get(headerBytes)
                            runCatching {
                                val header = json.decodeFromString<MulticastAnnounceHeader>(String(headerBytes, Charsets.UTF_8))
                                pendingAnnounceHeader = header
                                val kp = rxEcKeyPair ?: CryptoManager.generateEcKeyPair().also { rxEcKeyPair = it }
                                val pubBytes = CryptoManager.exportPublicKey(kp.public)
                                val readyBuf = ByteBuffer.allocate(4 + 1 + 2 + pubBytes.size)
                                readyBuf.putInt(MAGIC)
                                readyBuf.put(OP_PEER_READY)
                                readyBuf.putShort(pubBytes.size.toShort())
                                readyBuf.put(pubBytes)
                                socket.send(DatagramPacket(readyBuf.array(), readyBuf.array().size, packet.address, packet.port))
                            }.onFailure {
                                AstronLog.w(TAG, "Error decoding multicast announce header", it)
                            }
                        }
                    }

                    OP_GROUP_KEY -> {
                        val encLen = byteBuffer.int
                        val header = pendingAnnounceHeader
                        val kp = rxEcKeyPair
                        if (header != null && kp != null && encLen in 28..byteBuffer.remaining()) {
                            val encBytes = ByteArray(encLen)
                            byteBuffer.get(encBytes)
                            runCatching {
                                val senderPubBytes = Base64Compat.decode(header.senderPubKeyB64)
                                val wrapKey = CryptoManager.deriveSharedSecretEcdh(
                                    privateKey = kp.private,
                                    peerPublicKeyBytes = senderPubBytes,
                                    salt = header.sessionId.toByteArray(Charsets.UTF_8),
                                    info = "Astron-Multicast-KeyWrap-${header.sessionId}"
                                )
                                val decBytes = CryptoManager.decryptAesGcm(encBytes, wrapKey)
                                val bootstrap = json.decodeFromString<MulticastGroupBootstrap>(String(decBytes, Charsets.UTF_8))
                                activeGroupKey = deriveGroupKeyFromSecret(bootstrap.groupSecretB64, bootstrap.manifest.sessionId)
                                activeManifest = bootstrap.manifest
                                onManifestReceived(bootstrap.manifest)
                                _status.value = _status.value.copy(totalBytes = bootstrap.manifest.totalBytes)
                            }.onFailure {
                                AstronLog.w(TAG, "Failed decrypting multicast group key", it)
                            }
                        }
                    }

                    OP_CHUNK -> {
                        val nameLen = byteBuffer.short.toInt() and 0xFFFF
                        if (byteBuffer.remaining() >= nameLen + 16) {
                            val nameBytes = ByteArray(nameLen)
                            byteBuffer.get(nameBytes)
                            val fileId = String(nameBytes, Charsets.UTF_8)
                            val chunkIndex = byteBuffer.int
                            val payloadLen = byteBuffer.int
                            val crc = byteBuffer.long
                            if (payloadLen > 0 && payloadLen <= byteBuffer.remaining()) {
                                val wirePayload = ByteArray(payloadLen)
                                byteBuffer.get(wirePayload)
                                decryptAndApplyChunk(fileId, chunkIndex, crc, wirePayload)
                            }
                        }
                    }

                    OP_PARITY -> {
                        val gKey = activeGroupKey
                        val activeM = activeManifest
                        val nameLen = byteBuffer.short.toInt() and 0xFFFF
                        if (gKey != null && activeM != null && byteBuffer.remaining() >= nameLen + 16) {
                            val nameBytes = ByteArray(nameLen)
                            byteBuffer.get(nameBytes)
                            val fileId = String(nameBytes, Charsets.UTF_8)
                            val blockIndex = byteBuffer.int
                            val parityLen = byteBuffer.int
                            val crc = byteBuffer.long
                            if (parityLen in 28..byteBuffer.remaining()) {
                                val wireParity = ByteArray(parityLen)
                                byteBuffer.get(wireParity)

                                if (computeCrc32(wireParity) == crc) {
                                    val parityPayload = try {
                                        CryptoManager.decryptAesGcm(wireParity, gKey)
                                    } catch (_: Throwable) {
                                        null
                                    }
                                    val manifestItem = activeM.items.find { it.id == fileId }
                                    if (parityPayload != null && manifestItem != null) {
                                        val totalFileChunks = ((manifestItem.size + CHUNK_DATA_SIZE - 1) / CHUNK_DATA_SIZE).toInt()
                                        val startChunk = blockIndex * FEC_BLOCK_SIZE
                                        val endChunk = minOf(startChunk + FEC_BLOCK_SIZE, totalFileChunks)
                                        val expectedInBlock = endChunk - startChunk

                                        val receivedSet = receivedChunksPerFile.getOrPut(fileId) { ConcurrentHashMap.newKeySet() }
                                        val missingInBlock = (startChunk until endChunk).filter { !receivedSet.contains(it) }

                                        if (missingInBlock.size == 1) {
                                            val missingChunkIndex = missingInBlock.first()
                                            val blocks = fileBlockChunks.getOrPut(fileId) { ConcurrentHashMap() }
                                            val block = blocks.getOrPut(blockIndex) { ConcurrentHashMap() }
                                            val availableChunks = block.values.toList()

                                            if (availableChunks.size == expectedInBlock - 1) {
                                                val recovered = recoverMissingChunk(availableChunks, parityPayload)
                                                val expectedSize = if (missingChunkIndex == totalFileChunks - 1) {
                                                    val rem = (manifestItem.size % CHUNK_DATA_SIZE).toInt()
                                                    if (rem == 0) CHUNK_DATA_SIZE else rem
                                                } else {
                                                    CHUNK_DATA_SIZE
                                                }
                                                val validRecovered = if (recovered.size > expectedSize) recovered.copyOf(expectedSize) else recovered

                                                if (receivedSet.add(missingChunkIndex)) {
                                                    val safeName = CryptoManager.sanitizeFilename(manifestItem.name)
                                                    val writer = openStagingWriter(fileId, safeName, manifestItem.relativePath)
                                                    val offset = missingChunkIndex.toLong() * CHUNK_DATA_SIZE
                                                    writer.seek(offset)
                                                    writer.write(validRecovered)

                                                    val prev = writtenBytesPerFile[fileId] ?: 0L
                                                    val updated = prev + validRecovered.size
                                                    writtenBytesPerFile[fileId] = updated

                                                    totalReceived += validRecovered.size
                                                    _status.value = _status.value.copy(
                                                        totalTransferredBytes = totalReceived,
                                                        currentFileName = safeName
                                                    )
                                                    onProgress(totalReceived, activeM.totalBytes, safeName)

                                                    if (updated >= manifestItem.size) {
                                                        finalizeFileIfVerified(fileId, writer)
                                                    }
                                                }
                                            }
                                        } else if (missingInBlock.size > 1) {
                                            for (missingChunkIndex in missingInBlock) {
                                                sendNack(socket, groupAddress, fileId, missingChunkIndex, groupPort)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    OP_COMPLETE -> {
                        val missingChunks = mutableListOf<Pair<String, Int>>()
                        activeManifest?.items?.forEach { item ->
                            val totalFileChunks = ((item.size + CHUNK_DATA_SIZE - 1) / CHUNK_DATA_SIZE).toInt()
                            val receivedSet = receivedChunksPerFile[item.id] ?: emptySet()
                            for (cIdx in 0 until totalFileChunks) {
                                if (!receivedSet.contains(cIdx)) {
                                    missingChunks.add(item.id to cIdx)
                                }
                            }
                        }

                        if (missingChunks.isNotEmpty()) {
                            for ((fId, cIdx) in missingChunks) {
                                sendNack(socket, groupAddress, fId, cIdx, groupPort)
                            }
                            val retxBuffer = ByteArray(2048)
                            val retxPacket = DatagramPacket(retxBuffer, retxBuffer.size)
                            val retxDeadline = System.currentTimeMillis() + 350
                            while (System.currentTimeMillis() < retxDeadline && !isCancelledFlag) {
                                try {
                                    socket.soTimeout = maxOf(1, (retxDeadline - System.currentTimeMillis()).toInt())
                                    socket.receive(retxPacket)
                                    val bb = ByteBuffer.wrap(retxPacket.data, 0, retxPacket.length)
                                    if (bb.remaining() >= 5 && bb.int == MAGIC && bb.get() == OP_CHUNK) {
                                        val nLen = bb.short.toInt() and 0xFFFF
                                        if (bb.remaining() >= nLen + 16) {
                                            val nBytes = ByteArray(nLen)
                                            bb.get(nBytes)
                                            val fId = String(nBytes, Charsets.UTF_8)
                                            val cIdx = bb.int
                                            val pLen = bb.int
                                            val cCrc = bb.long
                                            if (pLen > 0 && pLen <= bb.remaining()) {
                                                val wirePayload = ByteArray(pLen)
                                                bb.get(wirePayload)
                                                decryptAndApplyChunk(fId, cIdx, cCrc, wirePayload)
                                            }
                                        }
                                    }
                                } catch (_: java.net.SocketTimeoutException) {
                                    break
                                } catch (_: Exception) {}
                            }
                        }

                        var allVerified = true
                        for ((fileId, writer) in fileWriters.toMap()) {
                            if (!finalizeFileIfVerified(fileId, writer)) {
                                allVerified = false
                            }
                        }
                        val allCompleted = allVerified && activeManifest != null && activeManifest.items.all { item ->
                            committedFiles.contains(item.id)
                        }
                        onComplete(allCompleted)
                        break
                    }
                }
            }
        } catch (e: Exception) {
            AstronLog.e(TAG, "Multicast receiver error", e)
            onComplete(false)
        } finally {
            fileWriters.values.forEach { try { it.close() } catch (_: Exception) {} }
            stagingFiles.values.forEach { try { it.delete() } catch (_: Exception) {} }
            try {
                if (isMulticastAddr) {
                    if (wifiIf != null) socket?.leaveGroup(groupSocketAddress, wifiIf) else socket?.leaveGroup(groupAddress)
                }
            } catch (_: Exception) {}
            try { socket?.close() } catch (_: Exception) {}
            activeSocket = null
            releaseMulticastLock()
            _status.value = _status.value.copy(isRunning = false)
        }
    }

    fun stopGroupTransfer() {
        isCancelledFlag = true
        try { activeSocket?.close() } catch (_: Exception) {}
        activeSocket = null
        releaseMulticastLock()
        _status.value = MulticastGroupStatus()
    }
}
