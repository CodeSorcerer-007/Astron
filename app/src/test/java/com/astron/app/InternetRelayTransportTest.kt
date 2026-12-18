package com.astron.app

import android.content.Context
import android.content.ContextWrapper
import com.astron.app.core.model.ManifestItem
import com.astron.app.core.model.TransferItem
import com.astron.app.core.model.TransferManifest
import com.astron.app.core.security.CryptoManager
import com.astron.app.core.storage.StorageManager
import com.astron.app.transport.internet.InternetRelayTransport
import com.astron.app.transport.internet.RelayConnectionState
import com.astron.app.transport.internet.RelayControlMessage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.Base64
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class InternetRelayTransportTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun createDummyContext(): Context = object : ContextWrapper(null) {
        override fun getSystemService(name: String): Any? = null
        override fun getApplicationContext(): Context = this
        override fun getPackageName(): String = "com.astron.app"
    }

    @Test
    fun testLoopbackDetectionAndRoomIdHashing() {
        assertTrue(InternetRelayTransport.isLoopbackHost("127.0.0.1"))
        assertTrue(InternetRelayTransport.isLoopbackHost("LOCALHOST"))
        assertTrue(InternetRelayTransport.isLoopbackHost("::1"))
        assertTrue(InternetRelayTransport.isLoopbackHost("[::1]"))
        assertFalse(InternetRelayTransport.isLoopbackHost("relay.astron.app"))
        assertFalse(InternetRelayTransport.isLoopbackHost("192.168.1.10"))

        val secret = "PAIRING-SECRET-9482"
        val roomA = InternetRelayTransport.deriveRelayRoomId(secret)
        val roomB = InternetRelayTransport.deriveRelayRoomId(secret)
        val roomOther = InternetRelayTransport.deriveRelayRoomId("OTHER-CODE")
        assertEquals(32, roomA.length)
        assertEquals(roomA, roomB)
        assertFalse(roomA.contains(secret, ignoreCase = true))
        assertFalse(roomA == roomOther)
    }

    @Test
    fun testNonLoopbackWithoutTlsIsRejectedFailClosed() = runBlocking {
        val ctx = createDummyContext()
        val dir = tempFolder.newFolder("relay_tls_reject")
        val storage = StorageManager(ctx).apply { customDownloadDirectory = dir }
        val transport = InternetRelayTransport(ctx, storage)
        val sampleFile = tempFolder.newFile("sample.txt").apply { writeText("hello") }
        val manifest = TransferManifest(
            sessionId = "s-tls",
            senderDeviceId = "dev1",
            senderDeviceName = "Sender",
            totalFiles = 1,
            totalBytes = sampleFile.length(),
            items = listOf(ManifestItem("f1", sampleFile.name, sampleFile.length(), "text/plain", checksumSha256 = "abc"))
        )

        val ok = transport.sendViaRelay(
            relayHost = "relay.example.com",
            relayPort = 8080,
            pairingCode = "PAIR-1234",
            manifest = manifest,
            items = listOf(TransferItem("f1", sampleFile.name, sampleFile.length(), "text/plain", realFilePath = sampleFile.absolutePath)),
            onProgress = { _, _, _ -> },
            onFileVerified = {},
            isCancelled = { false },
            awaitUnpause = {},
            useTls = false
        )

        assertFalse(ok)
        assertTrue(transport.connectionState.value is RelayConnectionState.Error)
        val err = (transport.connectionState.value as RelayConnectionState.Error).message
        assertTrue("Expected TLS required error, got: $err", err.contains("TLS", ignoreCase = true))
        transport.close()
    }

    @Test
    fun testRealWebSocketRelayEcdhEndToEndEncryptedAndVerified() = runBlocking {
        val ctx = createDummyContext()
        val rxDir = tempFolder.newFolder("relay_rx")
        val txDir = tempFolder.newFolder("relay_tx")
        val rxStorage = StorageManager(ctx).apply { customDownloadDirectory = rxDir }
        val txStorage = StorageManager(ctx).apply { customDownloadDirectory = txDir }

        val rxTransport = InternetRelayTransport(ctx, rxStorage)
        val txTransport = InternetRelayTransport(ctx, txStorage)

        val payloadBytes = ("Astron Internet Relay E2EE ECDH Test Payload — " + "0123456789ABCDEF".repeat(300))
            .toByteArray(Charsets.UTF_8)
        val srcFile = File(txDir, "relay_payload.txt").apply { writeBytes(payloadBytes) }
        val srcSha = srcFile.inputStream().use { CryptoManager.computeSha256(it) }
        val rawPairingSecret = "TOP-SECRET-PAIR-987654"

        val relay = LocalTestWsRelayServer()
        relay.start()

        try {
            var senderSas: String? = null
            var receiverSas: String? = null
            var receiverVerified: Boolean? = null
            var receivedFile: File? = null
            val verifiedIds = ConcurrentHashMap.newKeySet<String>()

            val rxJob = async(Dispatchers.IO) {
                rxTransport.receiveViaRelay(
                    relayHost = "127.0.0.1",
                    relayPort = relay.port,
                    pairingCode = rawPairingSecret,
                    onIncomingManifest = { true },
                    onProgress = { _, _, _ -> },
                    onFileCompleted = { _, file, isVerified ->
                        receivedFile = file
                        receiverVerified = isVerified
                    },
                    isCancelled = { false },
                    awaitUnpause = {},
                    useTls = false,
                    onSecurityCodeDerived = { receiverSas = it }
                )
            }

            delay(180)

            val manifest = TransferManifest(
                sessionId = "relay-sess-1",
                senderDeviceId = "tx-1",
                senderDeviceName = "SenderPhone",
                totalFiles = 1,
                totalBytes = payloadBytes.size.toLong(),
                items = listOf(
                    ManifestItem(
                        id = "file-1",
                        name = "relay_payload.txt",
                        size = payloadBytes.size.toLong(),
                        mimeType = "text/plain",
                        checksumSha256 = srcSha
                    )
                )
            )
            val txItem = TransferItem(
                id = "file-1",
                name = "relay_payload.txt",
                size = payloadBytes.size.toLong(),
                mimeType = "text/plain",
                realFilePath = srcFile.absolutePath,
                checksumSha256 = srcSha
            )

            val txOk = withTimeout(15_000) {
                txTransport.sendViaRelay(
                    relayHost = "127.0.0.1",
                    relayPort = relay.port,
                    pairingCode = rawPairingSecret,
                    manifest = manifest,
                    items = listOf(txItem),
                    onProgress = { _, _, _ -> },
                    onFileVerified = { verifiedIds.add(it) },
                    isCancelled = { false },
                    awaitUnpause = {},
                    useTls = false,
                    onSecurityCodeDerived = { senderSas = it }
                )
            }
            val rxOk = withTimeout(15_000) { rxJob.await() }

            assertTrue("Sender transfer must succeed", txOk)
            assertTrue("Receiver transfer must succeed", rxOk)
            assertTrue("Sender must verify file ID", verifiedIds.contains("file-1"))
            assertEquals(true, receiverVerified)
            val verifiedFile = receivedFile ?: throw AssertionError("Expected received file to be committed")
            assertTrue(verifiedFile.exists())
            assertTrue("Received bytes must match source", payloadBytes.contentEquals(verifiedFile.readBytes()))

            // SAS verification codes derived independently by sender and receiver must match (XXX-XXX format)
            val derivedSenderSas = senderSas ?: throw AssertionError("Expected sender SAS to be derived")
            assertTrue("Expected XXX-XXX SAS code, got $derivedSenderSas", Regex("""^\d{3}-\d{3}$""").matches(derivedSenderSas))
            assertEquals(derivedSenderSas, receiverSas)

            // Relay never saw the raw pairing secret or plaintext file bytes
            assertTrue(relay.observedJoinRoomIds.none { it.contains(rawPairingSecret) })
            assertTrue(relay.observedTextFrames.none { it.contains("Astron Internet Relay E2EE ECDH Test Payload") })
            assertTrue(relay.observedBinaryFrames.none {
                String(it, Charsets.UTF_8).contains("Astron Internet Relay E2EE ECDH Test Payload")
            })
            assertFalse(File(rxDir, ".astron_tmp").listFiles()?.isNotEmpty() == true)
        } finally {
            txTransport.close()
            rxTransport.close()
            relay.stop()
        }
    }

    @Test
    fun testRelayRejectsBlankShaAndMidTransferCancelDoesNotEmitComplete() = runBlocking {
        val ctx = createDummyContext()
        val rxDir = tempFolder.newFolder("relay_rx_fail")
        val txDir = tempFolder.newFolder("relay_tx_fail")
        val rxStorage = StorageManager(ctx).apply { customDownloadDirectory = rxDir }
        val txStorage = StorageManager(ctx).apply { customDownloadDirectory = txDir }

        val rxTransport = InternetRelayTransport(ctx, rxStorage)
        val txTransport = InternetRelayTransport(ctx, txStorage)

        val payloadBytes = ByteArray(150_000) { (it % 251).toByte() }
        val srcFile = File(txDir, "cancel_or_blank_sha.bin").apply { writeBytes(payloadBytes) }
        val relay = LocalTestWsRelayServer()
        relay.start()

        try {
            val cancelFlag = AtomicBoolean(false)
            val rxJob = async(Dispatchers.IO) {
                rxTransport.receiveViaRelay(
                    relayHost = "127.0.0.1",
                    relayPort = relay.port,
                    pairingCode = "PAIR-CANCEL-TEST",
                    onIncomingManifest = { true },
                    onProgress = { transferred, _, _ ->
                        if (transferred > 10_000) cancelFlag.set(true)
                    },
                    onFileCompleted = { _, _, _ -> },
                    isCancelled = { false },
                    awaitUnpause = {},
                    useTls = false
                )
            }

            delay(180)
            val manifest = TransferManifest(
                sessionId = "s-cancel",
                senderDeviceId = "tx-c",
                senderDeviceName = "Sender",
                totalFiles = 1,
                totalBytes = payloadBytes.size.toLong(),
                items = listOf(ManifestItem("f-c", srcFile.name, payloadBytes.size.toLong(), "application/octet-stream", checksumSha256 = null))
            )
            val txItem = TransferItem("f-c", srcFile.name, payloadBytes.size.toLong(), "application/octet-stream", realFilePath = srcFile.absolutePath, checksumSha256 = null)

            val txOk = withTimeout(15_000) {
                txTransport.sendViaRelay(
                    relayHost = "127.0.0.1",
                    relayPort = relay.port,
                    pairingCode = "PAIR-CANCEL-TEST",
                    manifest = manifest,
                    items = listOf(txItem),
                    onProgress = { transferred, _, _ ->
                        if (transferred > 0) cancelFlag.set(true)
                    },
                    onFileVerified = {},
                    isCancelled = { cancelFlag.get() },
                    awaitUnpause = {},
                    useTls = false
                )
            }
            val rxOk = withTimeout(15_000) { rxJob.await() }

            assertFalse("Cancelled transfer must return false", txOk)
            assertFalse("Receiver must fail on cancel / blank SHA", rxOk)
            assertTrue(
                "Mid-transfer cancel must never emit COMPLETE",
                relay.observedControlTypes.none { it == "COMPLETE" }
            )
            assertFalse(File(rxDir, srcFile.name).exists())
        } finally {
            txTransport.close()
            rxTransport.close()
            relay.stop()
        }
    }

    /**
     * Minimal pure-JVM RFC 6455 WebSocket relay server mirroring Astron's `/ws/transfer` room forwarding.
     */
    private class LocalTestWsRelayServer {
        private val json = Json { ignoreUnknownKeys = true }
        private val executor = Executors.newCachedThreadPool()
        private var serverSocket: ServerSocket? = null
        @Volatile
        private var running = false

        private val rooms = ConcurrentHashMap<String, MutableList<ClientConn>>()
        val observedJoinRoomIds: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val observedTextFrames: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val observedBinaryFrames: MutableList<ByteArray> = Collections.synchronizedList(mutableListOf())
        val observedControlTypes: MutableList<String> = Collections.synchronizedList(mutableListOf())

        val port: Int get() = serverSocket?.localPort ?: 0

        data class ClientConn(
            val socket: Socket,
            val role: String,
            val outLock: Any = Any()
        )

        fun start() {
            serverSocket = ServerSocket(0)
            running = true
            executor.execute {
                while (running) {
                    val sock = try { serverSocket?.accept() ?: break } catch (_: Exception) { break }
                    executor.execute { handleClient(sock) }
                }
            }
        }

        fun stop() {
            running = false
            try { serverSocket?.close() } catch (_: Exception) {}
            rooms.values.flatten().forEach { try { it.socket.close() } catch (_: Exception) {} }
            executor.shutdownNow()
        }

        private fun handleClient(socket: Socket) {
            var joinedRoom: String? = null
            var clientConn: ClientConn? = null
            try {
                val rawIn = BufferedInputStream(socket.getInputStream())
                val rawOut = BufferedOutputStream(socket.getOutputStream())
                val headers = readHttpHeaders(rawIn) ?: return
                val wsKey = headers["sec-websocket-key"] ?: return
                val accept = Base64.getEncoder().encodeToString(
                    MessageDigest.getInstance("SHA-1")
                        .digest((wsKey.trim() + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray(Charsets.ISO_8859_1))
                )
                val handshake = "HTTP/1.1 101 Switching Protocols\r\n" +
                    "Upgrade: websocket\r\n" +
                    "Connection: Upgrade\r\n" +
                    "Sec-WebSocket-Accept: $accept\r\n\r\n"
                rawOut.write(handshake.toByteArray(Charsets.ISO_8859_1))
                rawOut.flush()

                val dataIn = DataInputStream(rawIn)
                while (running && !socket.isClosed) {
                    val frame = readWsFrame(dataIn) ?: break
                    when (frame.opcode) {
                        0x8 -> {
                            sendWsFrame(ClientConn(socket, clientConn?.role ?: ""), 0x8, ByteArray(0))
                            break
                        }
                        0x9 -> sendWsFrame(ClientConn(socket, clientConn?.role ?: ""), 0xA, frame.payload)
                        0x1 -> {
                            val text = String(frame.payload, Charsets.UTF_8)
                            observedTextFrames.add(text)
                            val msg = runCatching { json.decodeFromString<RelayControlMessage>(text) }.getOrNull()
                            if (msg != null) {
                                observedControlTypes.add(msg.type)
                                if (msg.type == "JOIN") {
                                    observedJoinRoomIds.add(msg.pairingCode)
                                    joinedRoom = msg.pairingCode
                                    val conn = ClientConn(socket, msg.role)
                                    clientConn = conn
                                    val room = rooms.computeIfAbsent(msg.pairingCode) {
                                        Collections.synchronizedList(mutableListOf())
                                    }
                                    synchronized(room) {
                                        room.add(conn)
                                        if (room.size >= 2) {
                                            val peerJoined = """{"type":"PEER_CONNECTED","sessionId":"","pairingCode":"${msg.pairingCode}","role":"${msg.role}","payload":""}"""
                                            room.forEach { member ->
                                                sendWsFrame(member, 0x1, peerJoined.toByteArray(Charsets.UTF_8))
                                            }
                                        }
                                    }
                                    continue
                                }
                            }
                            joinedRoom?.let { roomKey ->
                                val room = rooms[roomKey] ?: return@let
                                synchronized(room) {
                                    room.filter { it !== clientConn }.forEach { peer ->
                                        sendWsFrame(peer, 0x1, frame.payload)
                                    }
                                }
                            }
                        }
                        0x2 -> {
                            observedBinaryFrames.add(frame.payload)
                            joinedRoom?.let { roomKey ->
                                val room = rooms[roomKey] ?: return@let
                                synchronized(room) {
                                    room.filter { it !== clientConn }.forEach { peer ->
                                        sendWsFrame(peer, 0x2, frame.payload)
                                    }
                                }
                            }
                        }
                    }
                }
            } catch (_: Throwable) {
            } finally {
                joinedRoom?.let { roomKey ->
                    rooms[roomKey]?.let { room ->
                        synchronized(room) { room.remove(clientConn) }
                    }
                }
                try { socket.close() } catch (_: Exception) {}
            }
        }

        private fun readHttpHeaders(input: BufferedInputStream): Map<String, String>? {
            val sb = StringBuilder()
            var prev = 0
            while (true) {
                val b = input.read()
                if (b == -1) return null
                sb.append(b.toChar())
                if (sb.endsWith("\r\n\r\n")) break
                if (sb.length > 16_384) return null
                prev = b
            }
            val map = mutableMapOf<String, String>()
            sb.toString().lines().forEach { line ->
                val idx = line.indexOf(':')
                if (idx > 0) {
                    map[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
                }
            }
            return map
        }

        private data class WsFrame(val opcode: Int, val payload: ByteArray)

        private fun readWsFrame(input: DataInputStream): WsFrame? {
            val b0 = try { input.readUnsignedByte() } catch (_: EOFException) { return null }
            val b1 = input.readUnsignedByte()
            val opcode = b0 and 0x0F
            val masked = (b1 and 0x80) != 0
            var len = (b1 and 0x7F).toLong()
            if (len == 126L) {
                len = input.readUnsignedShort().toLong()
            } else if (len == 127L) {
                len = input.readLong()
            }
            val mask = if (masked) ByteArray(4).also { input.readFully(it) } else null
            val data = ByteArray(len.toInt())
            input.readFully(data)
            if (mask != null) {
                for (i in data.indices) {
                    data[i] = (data[i].toInt() xor mask[i % 4].toInt()).toByte()
                }
            }
            return WsFrame(opcode, data)
        }

        private fun sendWsFrame(conn: ClientConn, opcode: Int, payload: ByteArray) {
            synchronized(conn.outLock) {
                if (conn.socket.isClosed) return
                val out = conn.socket.getOutputStream()
                out.write(0x80 or opcode)
                when {
                    payload.size < 126 -> out.write(payload.size)
                    payload.size <= 65535 -> {
                        out.write(126)
                        out.write((payload.size ushr 8) and 0xFF)
                        out.write(payload.size and 0xFF)
                    }
                    else -> {
                        out.write(127)
                        val len = payload.size.toLong()
                        for (shift in 56 downTo 0 step 8) {
                            out.write(((len ushr shift) and 0xFF).toInt())
                        }
                    }
                }
                out.write(payload)
                out.flush()
            }
        }
    }
}
