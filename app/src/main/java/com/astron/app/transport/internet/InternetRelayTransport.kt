package com.astron.app.transport.internet

import android.content.Context
import com.astron.app.core.model.DuplicateAction
import com.astron.app.core.model.TransferItem
import com.astron.app.core.model.TransferManifest
import com.astron.app.core.security.CryptoManager
import com.astron.app.core.storage.StorageManager
import com.astron.app.core.util.AstronLog
import com.astron.app.core.util.Base64Compat
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

@Serializable
data class RelayControlMessage(
    val type: String, // "JOIN", "PEER_CONNECTED", "ECDH_KEY", "MANIFEST", "FILE_START", "FILE_END", "COMPLETE", "CANCEL", "REJECT", "ERROR"
    val sessionId: String,
    val pairingCode: String,
    val role: String, // "SENDER", "RECEIVER"
    val payload: String = ""
)

sealed class RelayConnectionState {
    data object Idle : RelayConnectionState()
    data class Connecting(val endpoint: String) : RelayConnectionState()
    data class WaitingForPeer(val pairingCode: String) : RelayConnectionState()
    data class Connected(val peerRole: String) : RelayConnectionState()
    data class Error(val message: String) : RelayConnectionState()
}

@Singleton
class InternetRelayTransport @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val storageManager: StorageManager
) : Closeable {
    companion object {
        private const val TAG = "InternetRelayTransport"
        const val DEFAULT_RELAY_HOST = "relay.astron.app"
        const val DEFAULT_RELAY_PORT = 443
        const val CHUNK_SIZE = 64 * 1024 // 64 KB for internet streaming
        private const val HANDSHAKE_TIMEOUT_MS = 20_000L

        internal fun resolveWebSocketScheme(useTls: Boolean): String = if (useTls) "wss" else "ws"

        internal fun isLoopbackHost(host: String): Boolean {
            val normalized = host.trim().lowercase()
            return normalized == "localhost" ||
                normalized == "127.0.0.1" ||
                normalized == "::1" ||
                normalized == "[::1]"
        }

        /**
         * Derives an opaque routing room identifier from [pairingCode] so the relay server
         * never learns the raw pairing secret used to salt the end-to-end ECDH key exchange.
         */
        internal fun deriveRelayRoomId(pairingCode: String): String =
            CryptoManager.sha256Hex("Astron-Relay-Room-v2:$pairingCode").take(32)

        /**
         * Pure JVM-testable helper advancing sequential multi-file stream cursor without double-incrementing
         * when both byte-count completion and FILE_END control frame arrive for the same file.
         */
        internal fun advanceFileIndex(
            currentIndex: Int,
            alreadyFinishedCurrentFile: Boolean
        ): Pair<Int, Boolean> {
            return if (alreadyFinishedCurrentFile) {
                currentIndex to false
            } else {
                (currentIndex + 1) to false
            }
        }
    }

    private sealed class WsEvent {
        data class Text(val value: String) : WsEvent()
        data class Binary(val bytes: ByteArray) : WsEvent()
        data class Closed(val code: Int, val reason: String) : WsEvent()
        data class Failure(val error: Throwable) : WsEvent()
    }

    private val json = Json { ignoreUnknownKeys = true }

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .pingInterval(15, TimeUnit.SECONDS)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.SECONDS) // Required for long-lived WebSocket streams
            .build()
    }

    private val _connectionState = MutableStateFlow<RelayConnectionState>(RelayConnectionState.Idle)
    val connectionState: StateFlow<RelayConnectionState> = _connectionState.asStateFlow()

    @Volatile
    private var activeWebSocket: WebSocket? = null

    private suspend fun openWebSocketSession(
        url: String
    ): Pair<WebSocket, Channel<WsEvent>> {
        val events = Channel<WsEvent>(Channel.UNLIMITED)
        val connected = CompletableDeferred<WebSocket>()
        val request = Request.Builder().url(url).build()

        val ws = httpClient.newWebSocket(
            request,
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    connected.complete(webSocket)
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    events.trySend(WsEvent.Text(text))
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    events.trySend(WsEvent.Binary(bytes.toByteArray()))
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    events.trySend(WsEvent.Closed(code, reason))
                    events.close()
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    events.trySend(WsEvent.Closed(code, reason))
                    events.close()
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    if (!connected.isCompleted) {
                        connected.completeExceptionally(t)
                    }
                    events.trySend(WsEvent.Failure(t))
                    events.close(t)
                }
            }
        )
        activeWebSocket = ws
        return try {
            val opened = withTimeout(HANDSHAKE_TIMEOUT_MS) { connected.await() }
            opened to events
        } catch (t: Throwable) {
            try { ws.cancel() } catch (_: Throwable) {}
            if (activeWebSocket === ws) activeWebSocket = null
            throw t
        }
    }

    /**
     * SENDER: Connects to relay, authenticates peer via ephemeral ECDH + [pairingCode] HKDF salt,
     * and streams AES-256-GCM encrypted files with SHA-256 verification.
     */
    suspend fun sendViaRelay(
        relayHost: String = DEFAULT_RELAY_HOST,
        relayPort: Int = DEFAULT_RELAY_PORT,
        pairingCode: String,
        manifest: TransferManifest,
        items: List<TransferItem>,
        onProgress: (transferred: Long, total: Long, activeFileName: String) -> Unit,
        onFileVerified: (fileId: String) -> Unit,
        isCancelled: () -> Boolean,
        awaitUnpause: suspend () -> Unit,
        useTls: Boolean = true,
        onSecurityCodeDerived: ((String) -> Unit)? = null
    ): Boolean = withContext(Dispatchers.IO) {
        if (pairingCode.isBlank()) {
            _connectionState.value = RelayConnectionState.Error("Pairing code is required for Internet Relay transfers.")
            return@withContext false
        }
        if (relayHost.isBlank() || relayPort !in 1..65535) {
            _connectionState.value = RelayConnectionState.Error("Invalid Internet Relay endpoint configuration.")
            return@withContext false
        }
        if (!useTls && !isLoopbackHost(relayHost)) {
            _connectionState.value = RelayConnectionState.Error(
                "Non-loopback Internet Relay servers require TLS (wss://). Enable Use TLS in Settings > Remote Internet Relay."
            )
            return@withContext false
        }

        var ws: WebSocket? = null
        try {
            _connectionState.value = RelayConnectionState.Connecting(AstronLog.redactHost(relayHost))
            val scheme = resolveWebSocketScheme(useTls)
            val httpScheme = if (scheme == "wss") "https" else "http"
            val url = "$httpScheme://$relayHost:$relayPort/ws/transfer"
            val roomId = deriveRelayRoomId(pairingCode)

            val (socket, incoming) = openWebSocketSession(url)
            ws = socket

            // 1. Send JOIN using hashed roomId (never expose raw pairingCode secret on relay control channel)
            val joinMsg = RelayControlMessage(
                type = "JOIN",
                sessionId = manifest.sessionId,
                pairingCode = roomId,
                role = "SENDER"
            )
            if (!socket.send(json.encodeToString(joinMsg))) {
                _connectionState.value = RelayConnectionState.Error("Failed sending relay JOIN frame")
                return@withContext false
            }
            _connectionState.value = RelayConnectionState.WaitingForPeer(AstronLog.redactSecret(pairingCode))

            // 2. Wait for PEER_CONNECTED — fail closed on ERROR, close, or cancellation
            var peerConnected = false
            for (event in incoming) {
                if (isCancelled()) {
                    return@withContext false
                }
                when (event) {
                    is WsEvent.Text -> {
                        val msg = try { json.decodeFromString<RelayControlMessage>(event.value) } catch (_: Exception) { null }
                        when (msg?.type) {
                            "PEER_CONNECTED" -> {
                                _connectionState.value = RelayConnectionState.Connected("RECEIVER")
                                peerConnected = true
                                break
                            }
                            "ERROR" -> {
                                _connectionState.value = RelayConnectionState.Error(msg.payload.ifBlank { "Relay rejected room join" })
                                return@withContext false
                            }
                        }
                    }
                    is WsEvent.Closed -> {
                        _connectionState.value = RelayConnectionState.Error("Relay closed before peer connected: ${event.reason}")
                        return@withContext false
                    }
                    is WsEvent.Failure -> {
                        _connectionState.value = RelayConnectionState.Error(event.error.message ?: "Relay socket error")
                        return@withContext false
                    }
                    is WsEvent.Binary -> Unit
                }
            }
            if (!peerConnected || isCancelled()) {
                _connectionState.value = RelayConnectionState.Error("Peer did not connect to relay room")
                return@withContext false
            }

            // 3. Perform Ephemeral NIST P-256 ECDH bound to secret pairingCode via HKDF
            val senderKeyPair = CryptoManager.generateEcKeyPair()
            val senderPubBytes = CryptoManager.exportPublicKey(senderKeyPair.public)
            val ecdhInitMsg = RelayControlMessage(
                type = "ECDH_KEY",
                sessionId = manifest.sessionId,
                pairingCode = roomId,
                role = "SENDER",
                payload = Base64Compat.encodeToString(senderPubBytes)
            )
            if (!socket.send(json.encodeToString(ecdhInitMsg))) {
                _connectionState.value = RelayConnectionState.Error("Failed sending ECDH public key to relay")
                return@withContext false
            }

            var peerPubBytes: ByteArray? = null
            for (event in incoming) {
                if (isCancelled()) return@withContext false
                when (event) {
                    is WsEvent.Text -> {
                        val msg = try { json.decodeFromString<RelayControlMessage>(event.value) } catch (_: Exception) { null }
                        when (msg?.type) {
                            "ECDH_KEY" -> {
                                val decoded = runCatching { Base64Compat.decode(msg.payload) }.getOrNull()
                                if (decoded == null || decoded.isEmpty() || decoded.size > 2048) {
                                    _connectionState.value = RelayConnectionState.Error("Invalid peer ECDH key over relay")
                                    return@withContext false
                                }
                                peerPubBytes = decoded
                                break
                            }
                            "REJECT", "CANCEL" -> {
                                _connectionState.value = RelayConnectionState.Error("Transfer rejected by receiver")
                                return@withContext false
                            }
                            "ERROR" -> {
                                _connectionState.value = RelayConnectionState.Error(msg.payload.ifBlank { "Relay key exchange failed" })
                                return@withContext false
                            }
                        }
                    }
                    is WsEvent.Closed, is WsEvent.Failure -> {
                        _connectionState.value = RelayConnectionState.Error("Connection lost during ECDH key exchange")
                        return@withContext false
                    }
                    is WsEvent.Binary -> Unit
                }
            }
            val remotePubKey = peerPubBytes ?: run {
                _connectionState.value = RelayConnectionState.Error("Receiver did not complete ECDH key exchange")
                return@withContext false
            }

            val sessionKey = CryptoManager.deriveSharedSecretEcdh(
                privateKey = senderKeyPair.private,
                peerPublicKeyBytes = remotePubKey,
                salt = "Astron-Relay-Salt:$pairingCode".toByteArray(Charsets.UTF_8),
                info = "Astron-Relay-ECDH-$roomId"
            )
            onSecurityCodeDerived?.invoke(CryptoManager.computeSessionSas(sessionKey, manifest.sessionId))

            // 4. Send ECDH + GCM encrypted Manifest
            val manifestJson = json.encodeToString(manifest)
            val encryptedManifest = CryptoManager.encryptPayload(manifestJson.toByteArray(Charsets.UTF_8), sessionKey)
            val manifestMsg = RelayControlMessage(
                type = "MANIFEST",
                sessionId = manifest.sessionId,
                pairingCode = roomId,
                role = "SENDER",
                payload = Base64Compat.encodeToString(encryptedManifest)
            )
            socket.send(json.encodeToString(manifestMsg))

            // 5. Stream encrypted file chunks
            var totalTransferred = 0L
            val totalBytes = manifest.totalBytes
            val buffer = ByteArray(CHUNK_SIZE)
            var abortedMidTransfer = false

            for (item in items) {
                if (isCancelled()) {
                    abortedMidTransfer = true
                    break
                }
                awaitUnpause()

                val startMsg = RelayControlMessage(
                    type = "FILE_START",
                    sessionId = manifest.sessionId,
                    pairingCode = roomId,
                    role = "SENDER",
                    payload = item.id
                )
                socket.send(json.encodeToString(startMsg))

                if (item.size > 0L) {
                    val inputStream = openItemInputStream(item)
                    if (inputStream == null) {
                        AstronLog.e(TAG, "Unable to read item for Internet Relay send")
                        _connectionState.value = RelayConnectionState.Error("Cannot read ${item.name}")
                        socket.send(json.encodeToString(RelayControlMessage("CANCEL", manifest.sessionId, roomId, "SENDER")))
                        return@withContext false
                    }
                    inputStream.use { stream ->
                        var bytesRead: Int
                        while (stream.read(buffer).also { bytesRead = it } != -1) {
                            if (isCancelled()) {
                                abortedMidTransfer = true
                                break
                            }
                            awaitUnpause()

                            val rawChunk = if (bytesRead == CHUNK_SIZE) buffer else buffer.copyOf(bytesRead)
                            val encryptedChunk = CryptoManager.encryptPayload(rawChunk, sessionKey)
                            socket.send(encryptedChunk.toByteString())

                            totalTransferred += bytesRead
                            onProgress(totalTransferred, totalBytes, item.name)
                        }
                    }
                } else {
                    onProgress(totalTransferred, totalBytes, item.name)
                }

                if (abortedMidTransfer || isCancelled()) {
                    abortedMidTransfer = true
                    break
                }

                val endMsg = RelayControlMessage(
                    type = "FILE_END",
                    sessionId = manifest.sessionId,
                    pairingCode = roomId,
                    role = "SENDER",
                    payload = item.id
                )
                socket.send(json.encodeToString(endMsg))
                onFileVerified(item.id)
            }

            if (abortedMidTransfer || isCancelled()) {
                socket.send(json.encodeToString(RelayControlMessage("CANCEL", manifest.sessionId, roomId, "SENDER")))
                _connectionState.value = RelayConnectionState.Idle
                return@withContext false
            }

            // 6. Send COMPLETE and close cleanly
            val doneMsg = RelayControlMessage(
                type = "COMPLETE",
                sessionId = manifest.sessionId,
                pairingCode = roomId,
                role = "SENDER"
            )
            socket.send(json.encodeToString(doneMsg))
            _connectionState.value = RelayConnectionState.Idle
            true
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            AstronLog.e(TAG, "Error in sendViaRelay", e)
            _connectionState.value = RelayConnectionState.Error(e.message ?: "Relay transfer failed")
            false
        } finally {
            try { ws?.close(1000, "Session finished") } catch (_: Throwable) {}
            if (activeWebSocket === ws) activeWebSocket = null
        }
    }

    /**
     * RECEIVER: Connects to relay with pairing code, negotiates ECDH, decrypts chunks into
     * `.astron_tmp` staging, enforces constant-time SHA-256 verification, and commits atomically.
     */
    suspend fun receiveViaRelay(
        relayHost: String = DEFAULT_RELAY_HOST,
        relayPort: Int = DEFAULT_RELAY_PORT,
        pairingCode: String,
        onIncomingManifest: suspend (TransferManifest) -> Boolean,
        onProgress: (transferred: Long, total: Long, activeFileName: String) -> Unit,
        onFileCompleted: (fileId: String, file: File, isVerified: Boolean) -> Unit,
        isCancelled: () -> Boolean,
        awaitUnpause: suspend () -> Unit,
        useTls: Boolean = true,
        onSecurityCodeDerived: ((String) -> Unit)? = null
    ): Boolean = withContext(Dispatchers.IO) {
        if (pairingCode.isBlank()) {
            _connectionState.value = RelayConnectionState.Error("Pairing code is required for Internet Relay receive.")
            return@withContext false
        }
        if (relayHost.isBlank() || relayPort !in 1..65535) {
            _connectionState.value = RelayConnectionState.Error("Invalid Internet Relay endpoint configuration.")
            return@withContext false
        }
        if (!useTls && !isLoopbackHost(relayHost)) {
            _connectionState.value = RelayConnectionState.Error(
                "Non-loopback Internet Relay servers require TLS (wss://). Enable Use TLS in Settings > Remote Internet Relay."
            )
            return@withContext false
        }

        var ws: WebSocket? = null
        var currentStagingFile: File? = null
        var currentOutputStream: FileOutputStream? = null
        try {
            _connectionState.value = RelayConnectionState.Connecting(AstronLog.redactHost(relayHost))
            val scheme = resolveWebSocketScheme(useTls)
            val httpScheme = if (scheme == "wss") "https" else "http"
            val url = "$httpScheme://$relayHost:$relayPort/ws/transfer"
            val roomId = deriveRelayRoomId(pairingCode)

            val (socket, incoming) = openWebSocketSession(url)
            ws = socket

            // 1. Send JOIN as RECEIVER with hashed roomId
            val joinMsg = RelayControlMessage(
                type = "JOIN",
                sessionId = "",
                pairingCode = roomId,
                role = "RECEIVER"
            )
            if (!socket.send(json.encodeToString(joinMsg))) {
                _connectionState.value = RelayConnectionState.Error("Failed sending relay JOIN frame")
                return@withContext false
            }
            _connectionState.value = RelayConnectionState.WaitingForPeer(AstronLog.redactSecret(pairingCode))

            val rxKeyPair = CryptoManager.generateEcKeyPair()
            val rxPubBytes = CryptoManager.exportPublicKey(rxKeyPair.public)

            var sessionKey: javax.crypto.SecretKey? = null
            var manifest: TransferManifest? = null
            var currentItemIndex = 0
            var currentFileCompletedBySize = false
            var currentFinalFile: File? = null
            var currentFileTransferred = 0L
            var totalTransferred = 0L
            var currentSha = MessageDigest.getInstance("SHA-256")
            var verifiedFilesCount = 0
            var anyVerificationFailed = false
            var receivedComplete = false

            fun finishCurrentFile(markCompleted: Boolean = true) {
                try { currentOutputStream?.flush() } catch (_: Exception) {}
                try { currentOutputStream?.close() } catch (_: Exception) {}
                currentOutputStream = null

                val currentItem = manifest?.items?.getOrNull(currentItemIndex)
                val staging = currentStagingFile
                val finalTarget = currentFinalFile
                if (markCompleted && currentItem != null && staging != null && finalTarget != null) {
                    val computedHash = currentSha.digest().joinToString("") { "%02x".format(it) }
                    val expectedHash = currentItem.checksumSha256
                    val verified = !expectedHash.isNullOrBlank() &&
                        CryptoManager.constantTimeEquals(computedHash.lowercase(), expectedHash.lowercase())
                    if (!verified) {
                        staging.delete()
                        anyVerificationFailed = true
                        onFileCompleted(currentItem.id, finalTarget, false)
                    } else {
                        val committed = storageManager.commitStagingFile(staging, finalTarget)
                        verifiedFilesCount++
                        onFileCompleted(currentItem.id, committed, true)
                    }
                } else {
                    staging?.delete()
                }
                currentStagingFile = null
                currentFinalFile = null
            }

            suspend fun prepareFile(index: Int) {
                currentItemIndex = index
                currentFileCompletedBySize = false
                val activeManifest = manifest ?: return
                if (index in activeManifest.items.indices) {
                    val item = activeManifest.items[index]
                    val target = storageManager.prepareDestinationFile(
                        item.name,
                        item.relativePath,
                        DuplicateAction.KEEP_BOTH
                    )
                    val staging = storageManager.getStagingFile(target)
                    staging.parentFile?.mkdirs()
                    if (staging.exists()) staging.delete()
                    currentFinalFile = target
                    currentStagingFile = staging
                    currentOutputStream = FileOutputStream(staging)
                    currentSha = MessageDigest.getInstance("SHA-256")
                    currentFileTransferred = 0L
                }
            }

            for (event in incoming) {
                if (isCancelled()) {
                    finishCurrentFile(markCompleted = false)
                    break
                }
                awaitUnpause()

                when (event) {
                    is WsEvent.Text -> {
                        val msg = try { json.decodeFromString<RelayControlMessage>(event.value) } catch (_: Exception) { null }
                        when (msg?.type) {
                            "PEER_CONNECTED" -> {
                                _connectionState.value = RelayConnectionState.Connected("SENDER")
                            }
                            "ECDH_KEY" -> {
                                val senderPubBytes = runCatching { Base64Compat.decode(msg.payload) }.getOrNull()
                                if (senderPubBytes == null || senderPubBytes.isEmpty() || senderPubBytes.size > 2048) {
                                    _connectionState.value = RelayConnectionState.Error("Invalid sender ECDH key")
                                    finishCurrentFile(markCompleted = false)
                                    return@withContext false
                                }
                                sessionKey = CryptoManager.deriveSharedSecretEcdh(
                                    privateKey = rxKeyPair.private,
                                    peerPublicKeyBytes = senderPubBytes,
                                    salt = "Astron-Relay-Salt:$pairingCode".toByteArray(Charsets.UTF_8),
                                    info = "Astron-Relay-ECDH-$roomId"
                                )
                                val reply = RelayControlMessage(
                                    type = "ECDH_KEY",
                                    sessionId = msg.sessionId,
                                    pairingCode = roomId,
                                    role = "RECEIVER",
                                    payload = Base64Compat.encodeToString(rxPubBytes)
                                )
                                socket.send(json.encodeToString(reply))
                                _connectionState.value = RelayConnectionState.Connected("SENDER")
                            }
                            "MANIFEST" -> {
                                val key = sessionKey ?: run {
                                    _connectionState.value = RelayConnectionState.Error("Rejected manifest before ECDH key exchange")
                                    return@withContext false
                                }
                                val encryptedBytes = Base64Compat.decode(msg.payload)
                                val decryptedBytes = CryptoManager.decryptPayload(encryptedBytes, key)
                                val manifestString = String(decryptedBytes, Charsets.UTF_8)
                                val parsedManifest = json.decodeFromString<TransferManifest>(manifestString)

                                onSecurityCodeDerived?.invoke(CryptoManager.computeSessionSas(key, parsedManifest.sessionId))
                                val accepted = onIncomingManifest(parsedManifest)
                                if (!accepted) {
                                    socket.send(json.encodeToString(RelayControlMessage("REJECT", msg.sessionId, roomId, "RECEIVER")))
                                    return@withContext false
                                }
                                manifest = parsedManifest
                            }
                            "FILE_START" -> {
                                finishCurrentFile(markCompleted = false)
                                val currentManifest = manifest
                                val itemIdx = currentManifest?.items?.indexOfFirst { it.id == msg.payload } ?: currentItemIndex
                                val targetIdx = if (itemIdx >= 0) itemIdx else currentItemIndex
                                prepareFile(targetIdx)
                                val item = currentManifest?.items?.getOrNull(targetIdx)
                                if (item != null && currentManifest != null) {
                                    onProgress(totalTransferred, currentManifest.totalBytes, item.name)
                                    if (item.size == 0L) {
                                        finishCurrentFile(markCompleted = true)
                                        currentItemIndex++
                                        currentFileCompletedBySize = true
                                    }
                                }
                            }
                            "FILE_END" -> {
                                if (!currentFileCompletedBySize) {
                                    finishCurrentFile(markCompleted = true)
                                }
                                val (nextIdx, flag) = advanceFileIndex(currentItemIndex, currentFileCompletedBySize)
                                currentItemIndex = nextIdx
                                currentFileCompletedBySize = flag
                            }
                            "COMPLETE" -> {
                                if (!currentFileCompletedBySize) {
                                    finishCurrentFile(markCompleted = true)
                                }
                                receivedComplete = true
                                break
                            }
                            "CANCEL", "ERROR" -> {
                                finishCurrentFile(markCompleted = false)
                                _connectionState.value = RelayConnectionState.Error(
                                    msg.payload.ifBlank { "Relay transfer cancelled or failed" }
                                )
                                return@withContext false
                            }
                        }
                    }

                    is WsEvent.Binary -> {
                        val key = sessionKey ?: run {
                            _connectionState.value = RelayConnectionState.Error("Rejected binary payload before ECDH handshake")
                            finishCurrentFile(markCompleted = false)
                            return@withContext false
                        }
                        val chunk = CryptoManager.decryptPayload(event.bytes, key)
                        if (currentOutputStream == null) {
                            prepareFile(currentItemIndex)
                        }
                        currentOutputStream?.write(chunk)
                        currentSha.update(chunk)
                        currentFileTransferred += chunk.size
                        totalTransferred += chunk.size

                        val currentItem = manifest?.items?.getOrNull(currentItemIndex)
                        val fileName = currentItem?.name ?: "File"
                        onProgress(totalTransferred, manifest?.totalBytes ?: 0L, fileName)

                        if (currentItem != null && currentFileTransferred >= currentItem.size) {
                            finishCurrentFile(markCompleted = true)
                            currentItemIndex++
                            currentFileCompletedBySize = true
                        }
                    }

                    is WsEvent.Closed, is WsEvent.Failure -> {
                        if (!receivedComplete) {
                            finishCurrentFile(markCompleted = false)
                            _connectionState.value = RelayConnectionState.Error("Relay connection closed before completion")
                            return@withContext false
                        }
                        break
                    }
                }
            }

            val expectedCount = manifest?.items?.size ?: -1
            val success = receivedComplete &&
                !isCancelled() &&
                !anyVerificationFailed &&
                expectedCount >= 0 &&
                verifiedFilesCount >= expectedCount
            _connectionState.value = RelayConnectionState.Idle
            success
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            AstronLog.e(TAG, "Error in receiveViaRelay", e)
            _connectionState.value = RelayConnectionState.Error(e.message ?: "Relay receive failed")
            false
        } finally {
            try { currentOutputStream?.close() } catch (_: Exception) {}
            currentStagingFile?.delete()
            try { ws?.close(1000, "Session finished") } catch (_: Throwable) {}
            if (activeWebSocket === ws) activeWebSocket = null
        }
    }

    override fun close() {
        try {
            val ws = activeWebSocket
            activeWebSocket = null
            ws?.cancel()
        } catch (e: Exception) {
            AstronLog.w(TAG, "Error closing relay session", e)
        }
    }

    private fun openItemInputStream(item: TransferItem): InputStream? {
        return try {
            val uri = item.uri
            val path = item.realFilePath
            if (uri != null) {
                context.contentResolver.openInputStream(uri)
            } else if (path != null) {
                File(path).inputStream()
            } else null
        } catch (e: Exception) {
            AstronLog.e(TAG, "Failed to open stream for relay item", e)
            null
        }
    }
}
