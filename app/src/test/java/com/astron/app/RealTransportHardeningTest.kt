package com.astron.app

import android.content.Context
import android.content.ContextWrapper
import com.astron.app.core.model.ManifestItem
import com.astron.app.core.model.PeerDevice
import com.astron.app.core.model.TransferItem
import com.astron.app.core.model.TransferManifest
import com.astron.app.core.model.TransferPriority
import com.astron.app.core.security.CryptoManager
import com.astron.app.core.storage.StorageManager
import com.astron.app.transport.lan.LanTransport
import com.astron.app.transport.lightdrop.LightDropManager
import com.astron.app.transport.lightdrop.OpticalDensity
import com.astron.app.transport.multicast.MulticastGroupManager
import com.astron.app.transport.upnp.UpnpPortMapper
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.net.Socket
import java.util.Random
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

class RealTransportHardeningTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun createDummyContext(): Context = object : ContextWrapper(null) {
        override fun getSystemService(name: String): Any? = null
        override fun getApplicationContext(): Context = this
        override fun getPackageName(): String = "com.astron.app"
    }

    @Test
    fun testRealLanTransportLoopbackTransferWithSha256() = runBlocking {
        val ctx = createDummyContext()
        val rxDir = tempFolder.newFolder("lan_rx_single")
        val txDir = tempFolder.newFolder("lan_tx_single")

        val rxStorage = StorageManager(ctx).apply { customDownloadDirectory = rxDir }
        val txStorage = StorageManager(ctx).apply { customDownloadDirectory = txDir }

        val receiver = LanTransport(ctx, rxStorage)
        val sender = LanTransport(ctx, txStorage)

        val payloadBytes = ByteArray(280 * 1024).also { Random(101L).nextBytes(it) }
        val sourceFile = File(txDir, "verified_payload.bin").apply { writeBytes(payloadBytes) }
        val expectedSha = CryptoManager.computeSha256(ByteArrayInputStream(payloadBytes))

        val item = TransferItem(
            id = "real-item-1",
            name = "verified_payload.bin",
            size = sourceFile.length(),
            mimeType = "application/octet-stream",
            realFilePath = sourceFile.absolutePath,
            checksumSha256 = expectedSha
        )
        val manifest = TransferManifest(
            sessionId = "real-lan-session-1",
            senderDeviceId = "sender-dev",
            senderDeviceName = "Sender-Unit",
            totalFiles = 1,
            totalBytes = sourceFile.length(),
            items = listOf(
                ManifestItem(
                    id = item.id,
                    name = item.name,
                    size = item.size,
                    mimeType = item.mimeType,
                    checksumSha256 = expectedSha
                )
            )
        )

        val serverListening = CompletableDeferred<Int>()
        val transferDone = CompletableDeferred<Boolean>()
        val verifiedMap = ConcurrentHashMap<String, Boolean>()
        val receivedFiles = ConcurrentHashMap<String, File>()
        val cancelServer = AtomicBoolean(false)

        val serverJob = launch(Dispatchers.IO) {
            receiver.startReceiverServer(
                port = 0,
                priority = TransferPriority.BALANCED,
                onIncomingRequest = { true },
                onProgress = { _, _, _ -> },
                onFileCompleted = { fileId, file, isVerified ->
                    receivedFiles[fileId] = file
                    verifiedMap[fileId] = isVerified
                },
                onTransferCompleted = {
                    transferDone.complete(true)
                },
                onTransferFailed = { _, _ ->
                    transferDone.complete(false)
                },
                isCancelled = { cancelServer.get() },
                onServerListening = { port -> serverListening.complete(port) }
            )
        }

        try {
            val port = withTimeout(5_000) { serverListening.await() }
            assertTrue(port > 0)

            val peer = PeerDevice(id = "rx", name = "Receiver", hostAddress = "127.0.0.1", port = port)
            val sendOk = withTimeout(10_000) {
                sender.sendFiles(
                    peer = peer,
                    manifest = manifest,
                    items = listOf(item),
                    priority = TransferPriority.BALANCED,
                    onProgress = { _, _, _ -> },
                    onFileVerified = {},
                    isCancelled = { false }
                )
            }
            assertTrue("sendFiles must succeed", sendOk)
            assertTrue("Receiver completion callback must succeed", withTimeout(5_000) { transferDone.await() })
            assertEquals(true, verifiedMap[item.id])

            val destFile = receivedFiles[item.id]
            assertNotNull(destFile)
            assertArrayEquals(payloadBytes, destFile!!.readBytes())
        } finally {
            cancelServer.set(true)
            receiver.stopReceiverServer()
            serverJob.cancel()
        }
    }

    @Test
    fun testRealLanTransportMultiStreamMaxSpeedCompletesAllFiles() = runBlocking {
        val ctx = createDummyContext()
        val rxDir = tempFolder.newFolder("lan_rx_multi")
        val txDir = tempFolder.newFolder("lan_tx_multi")

        val rxStorage = StorageManager(ctx).apply { customDownloadDirectory = rxDir }
        val txStorage = StorageManager(ctx).apply { customDownloadDirectory = txDir }

        val receiver = LanTransport(ctx, rxStorage)
        val sender = LanTransport(ctx, txStorage)

        val sizes = listOf(96 * 1024, 160 * 1024, 128 * 1024)
        val items = sizes.mapIndexed { idx, sz ->
            val bytes = ByteArray(sz).also { Random(200L + idx).nextBytes(it) }
            val file = File(txDir, "chunk_$idx.dat").apply { writeBytes(bytes) }
            val sha = CryptoManager.computeSha256(ByteArrayInputStream(bytes))
            TransferItem(
                id = "multi-$idx",
                name = file.name,
                size = file.length(),
                mimeType = "application/octet-stream",
                realFilePath = file.absolutePath,
                checksumSha256 = sha
            )
        }
        val manifest = TransferManifest(
            sessionId = "real-multi-session",
            senderDeviceId = "sender-multi",
            senderDeviceName = "Sender-Multi",
            totalFiles = items.size,
            totalBytes = items.sumOf { it.size },
            items = items.map {
                ManifestItem(id = it.id, name = it.name, size = it.size, mimeType = it.mimeType, checksumSha256 = it.checksumSha256)
            }
        )

        val serverListening = CompletableDeferred<Int>()
        val transferDone = CompletableDeferred<Boolean>()
        val verifiedMap = ConcurrentHashMap<String, Boolean>()
        val receivedFiles = ConcurrentHashMap<String, File>()
        val cancelServer = AtomicBoolean(false)

        val serverJob = launch(Dispatchers.IO) {
            receiver.startReceiverServer(
                port = 0,
                priority = TransferPriority.MAX_SPEED,
                onIncomingRequest = { true },
                onProgress = { _, _, _ -> },
                onFileCompleted = { fileId, file, isVerified ->
                    receivedFiles[fileId] = file
                    verifiedMap[fileId] = isVerified
                },
                onTransferCompleted = { transferDone.complete(true) },
                onTransferFailed = { _, _ -> transferDone.complete(false) },
                isCancelled = { cancelServer.get() },
                onServerListening = { port -> serverListening.complete(port) }
            )
        }

        try {
            val port = withTimeout(5_000) { serverListening.await() }
            val peer = PeerDevice(id = "rx-multi", name = "Receiver", hostAddress = "127.0.0.1", port = port)
            val sendOk = withTimeout(15_000) {
                sender.sendFiles(
                    peer = peer,
                    manifest = manifest,
                    items = items,
                    priority = TransferPriority.MAX_SPEED,
                    onProgress = { _, _, _ -> },
                    onFileVerified = {},
                    isCancelled = { false }
                )
            }
            assertTrue("MAX_SPEED multi-stream sendFiles must succeed", sendOk)
            assertTrue("Receiver completion must wait for all streams", withTimeout(5_000) { transferDone.await() })
            assertEquals("All 3 files must finish", 3, receivedFiles.size)
            items.forEach { item ->
                assertEquals("File ${item.name} must pass SHA-256 verification", true, verifiedMap[item.id])
                val expectedBytes = File(item.realFilePath!!).readBytes()
                assertArrayEquals(expectedBytes, receivedFiles[item.id]!!.readBytes())
            }
        } finally {
            cancelServer.set(true)
            receiver.stopReceiverServer()
            serverJob.cancel()
        }
    }

    @Test
    fun testRealLanTransportMarksNullSha256AsUnverified() = runBlocking {
        val ctx = createDummyContext()
        val rxDir = tempFolder.newFolder("lan_rx_nosha")
        val txDir = tempFolder.newFolder("lan_tx_nosha")
        val rxStorage = StorageManager(ctx).apply { customDownloadDirectory = rxDir }
        val txStorage = StorageManager(ctx).apply { customDownloadDirectory = txDir }

        val receiver = LanTransport(ctx, rxStorage)
        val sender = LanTransport(ctx, txStorage)

        val file = File(txDir, "no_hash.txt").apply { writeText("missing checksum payload") }
        val item = TransferItem(
            id = "nosha-1",
            name = file.name,
            size = file.length(),
            mimeType = "text/plain",
            realFilePath = file.absolutePath,
            checksumSha256 = null
        )
        val manifest = TransferManifest(
            sessionId = "nosha-session",
            senderDeviceId = "sender",
            senderDeviceName = "Sender",
            totalFiles = 1,
            totalBytes = file.length(),
            items = listOf(ManifestItem(id = item.id, name = item.name, size = item.size, mimeType = item.mimeType, checksumSha256 = null))
        )

        val serverListening = CompletableDeferred<Int>()
        val transferDone = CompletableDeferred<Boolean>()
        val verifiedMap = ConcurrentHashMap<String, Boolean>()
        val cancelServer = AtomicBoolean(false)

        val serverJob = launch(Dispatchers.IO) {
            receiver.startReceiverServer(
                port = 0,
                onIncomingRequest = { true },
                onProgress = { _, _, _ -> },
                onFileCompleted = { fileId, _, isVerified -> verifiedMap[fileId] = isVerified },
                onTransferCompleted = { transferDone.complete(true) },
                isCancelled = { cancelServer.get() },
                onServerListening = { port -> serverListening.complete(port) }
            )
        }

        try {
            val port = withTimeout(5_000) { serverListening.await() }
            sender.sendFiles(
                peer = PeerDevice(id = "rx", name = "Rx", hostAddress = "127.0.0.1", port = port),
                manifest = manifest,
                items = listOf(item),
                onProgress = { _, _, _ -> },
                onFileVerified = {},
                isCancelled = { false }
            )
            withTimeout(5_000) { transferDone.await() }
            assertEquals("Missing SHA-256 must never falsely verify as true", false, verifiedMap[item.id])
        } finally {
            cancelServer.set(true)
            receiver.stopReceiverServer()
            serverJob.cancel()
        }
    }

    @Test
    fun testRealLanTransportRejectsLegacyPlaintextHandshake() = runBlocking {
        val ctx = createDummyContext()
        val rxDir = tempFolder.newFolder("lan_rx_legacy")
        val rxStorage = StorageManager(ctx).apply { customDownloadDirectory = rxDir }
        val receiver = LanTransport(ctx, rxStorage)

        val serverListening = CompletableDeferred<Int>()
        val cancelServer = AtomicBoolean(false)
        val serverJob = launch(Dispatchers.IO) {
            receiver.startReceiverServer(
                port = 0,
                onIncomingRequest = { true },
                onProgress = { _, _, _ -> },
                onFileCompleted = { _, _, _ -> },
                isCancelled = { cancelServer.get() },
                onServerListening = { port -> serverListening.complete(port) }
            )
        }

        try {
            val port = withTimeout(5_000) { serverListening.await() }
            val rejected = async(Dispatchers.IO) {
                Socket("127.0.0.1", port).use { socket ->
                    socket.soTimeout = 3000
                    val outStream = DataOutputStream(BufferedOutputStream(socket.getOutputStream()))
                    val inStream = DataInputStream(BufferedInputStream(socket.getInputStream()))
                    outStream.writeByte(LanTransport.OP_HANDSHAKE_REQ.toInt())
                    outStream.writeUTF("downgrade-session")
                    outStream.writeUTF("Legacy-Client")
                    outStream.writeUTF("forged-static-token")
                    outStream.flush()
                    try {
                        inStream.readByte()
                        false
                    } catch (_: EOFException) {
                        true
                    } catch (_: Exception) {
                        true
                    }
                }
            }
            assertTrue("Receiver must reject legacy OP_HANDSHAKE_REQ downgrade", withTimeout(5_000) { rejected.await() })
        } finally {
            cancelServer.set(true)
            receiver.stopReceiverServer()
            serverJob.cancel()
        }
    }

    @Test
    fun testMulticastZeroReceiversReturnsFailureInsteadOfFalseCompletion() = runBlocking {
        val ctx = createDummyContext()
        val dir = tempFolder.newFolder("multicast_tx")
        val storage = StorageManager(ctx).apply { customDownloadDirectory = dir }
        val manager = MulticastGroupManager(ctx, storage)

        val file = File(dir, "group_test.bin").apply { writeBytes(ByteArray(4096) { 0x5A }) }
        val item = TransferItem(
            id = "mc-1",
            name = file.name,
            size = file.length(),
            mimeType = "application/octet-stream",
            realFilePath = file.absolutePath
        )
        val manifest = TransferManifest(
            sessionId = "mc-zero-rx",
            senderDeviceId = "sender",
            senderDeviceName = "Sender",
            totalFiles = 1,
            totalBytes = file.length(),
            items = listOf(ManifestItem(id = item.id, name = item.name, size = item.size, mimeType = item.mimeType))
        )

        var result: Boolean? = null
        withTimeout(5_000) {
            manager.startGroupBroadcast(
                manifest = manifest,
                items = listOf(item),
                onProgress = { _, _, _ -> },
                onComplete = { ok -> result = ok }
            )
        }
        assertEquals("Broadcast with zero receivers must fail cleanly", false, result)
    }

    @Test
    fun testUpnpExtractWanControlUrlSelectsWanIpConnectionOverEarlierService() {
        val igdXml = """
            <root>
              <device>
                <serviceList>
                  <service>
                    <serviceType>urn:schemas-upnp-org:service:Layer3Forwarding:1</serviceType>
                    <controlURL>/ctl/L3F</controlURL>
                  </service>
                  <service>
                    <serviceType>urn:schemas-upnp-org:service:WANCommonInterfaceConfig:1</serviceType>
                    <controlURL>/ctl/CmnIfCfg</controlURL>
                  </service>
                  <service>
                    <serviceType>urn:schemas-upnp-org:service:WANIPConnection:1</serviceType>
                    <controlURL>/ctl/IPConn</controlURL>
                  </service>
                </serviceList>
              </device>
            </root>
        """.trimIndent()

        val selected = UpnpPortMapper.extractWanControlUrl(igdXml)
        assertEquals("/ctl/IPConn", selected)
    }

    @Test
    fun testLightDropSha256IntegrityVerificationAndCorruptionRejection() {
        val lightDrop = LightDropManager()
        val payload = "Zero-Radio Optical Transfer SHA-256 End-to-End Check!".toByteArray(Charsets.UTF_8)
        val frames = lightDrop.encodeBytesToFrames(
            bytes = payload,
            sessionId = 77,
            density = OpticalDensity.RESILIENT,
            fileName = "optical.txt"
        )
        val session = LightDropManager.ReceiverSession(77, frames.size)
        for (frame in frames) {
            val serialized = lightDrop.serializeFrame(frame)
            val parsed = lightDrop.parseFrame(serialized)
            assertNotNull(parsed)
            session.addFrame(parsed!!)
        }
        assertTrue(session.isComplete())
        val reconstructed = session.reconstructBytes()
        assertTrue(session.verifyReconstructedSha256(reconstructed))

        val tampered = reconstructed.copyOf().apply { this[0] = (this[0].toInt() xor 0xFF).toByte() }
        assertFalse(session.verifyReconstructedSha256(tampered))
    }

    @Test
    fun testRealLanTransportRejectsPlaintextManifestAfterEcdhHandshake() = runBlocking {
        val ctx = createDummyContext()
        val rxDir = tempFolder.newFolder("lan_rx_plain_manifest")
        val rxStorage = StorageManager(ctx).apply { customDownloadDirectory = rxDir }
        val receiver = LanTransport(ctx, rxStorage)

        val serverListening = CompletableDeferred<Int>()
        val cancelServer = AtomicBoolean(false)
        val serverJob = launch(Dispatchers.IO) {
            receiver.startReceiverServer(
                port = 0,
                onIncomingRequest = { true },
                onProgress = { _, _, _ -> },
                onFileCompleted = { _, _, _ -> },
                isCancelled = { cancelServer.get() },
                onServerListening = { port -> serverListening.complete(port) }
            )
        }

        try {
            val port = withTimeout(5_000) { serverListening.await() }
            val rejected = async(Dispatchers.IO) {
                Socket("127.0.0.1", port).use { socket ->
                    socket.soTimeout = 3000
                    val outStream = DataOutputStream(BufferedOutputStream(socket.getOutputStream()))
                    val inStream = DataInputStream(BufferedInputStream(socket.getInputStream()))
                    val senderKeys = CryptoManager.generateEcKeyPair()
                    val senderPub = CryptoManager.exportPublicKey(senderKeys.public)

                    outStream.writeByte(LanTransport.OP_HANDSHAKE_ECDH_REQ.toInt())
                    outStream.writeUTF("plain-manifest-session")
                    outStream.writeUTF("Attacker")
                    outStream.writeInt(senderPub.size)
                    outStream.write(senderPub)
                    outStream.flush()

                    assertEquals(LanTransport.OP_HANDSHAKE_ECDH_RESP, inStream.readByte())
                    val peerLen = inStream.readInt()
                    inStream.readFully(ByteArray(peerLen))

                    // Attempt plaintext OP_MANIFEST downgrade instead of OP_MANIFEST_ENC
                    val fakeManifest = "{\"sessionId\":\"plain-manifest-session\"}".toByteArray(Charsets.UTF_8)
                    outStream.writeByte(LanTransport.OP_MANIFEST.toInt())
                    outStream.writeInt(fakeManifest.size)
                    outStream.write(fakeManifest)
                    outStream.flush()

                    try {
                        inStream.readByte()
                        false
                    } catch (_: Exception) {
                        true
                    }
                }
            }
            assertTrue("Receiver must reject unencrypted OP_MANIFEST downgrade", withTimeout(5_000) { rejected.await() })
        } finally {
            cancelServer.set(true)
            receiver.stopReceiverServer()
            serverJob.cancel()
        }
    }

    @Test
    fun testRealLanTransportDeletesStagingAndSkipsCommitOnShaMismatch() = runBlocking {
        val ctx = createDummyContext()
        val rxDir = tempFolder.newFolder("lan_rx_bad_sha")
        val txDir = tempFolder.newFolder("lan_tx_bad_sha")
        val rxStorage = StorageManager(ctx).apply { customDownloadDirectory = rxDir }
        val txStorage = StorageManager(ctx).apply { customDownloadDirectory = txDir }

        val receiver = LanTransport(ctx, rxStorage)
        val sender = LanTransport(ctx, txStorage)

        val payloadBytes = ByteArray(32 * 1024).also { Random(44L).nextBytes(it) }
        val sourceFile = File(txDir, "tamper_check.bin").apply { writeBytes(payloadBytes) }
        val wrongSha = "0".repeat(64)

        val item = TransferItem(
            id = "badsha-1",
            name = sourceFile.name,
            size = sourceFile.length(),
            mimeType = "application/octet-stream",
            realFilePath = sourceFile.absolutePath,
            checksumSha256 = wrongSha
        )
        val manifest = TransferManifest(
            sessionId = "badsha-session",
            senderDeviceId = "sender",
            senderDeviceName = "Sender",
            totalFiles = 1,
            totalBytes = sourceFile.length(),
            items = listOf(ManifestItem(id = item.id, name = item.name, size = item.size, mimeType = item.mimeType, checksumSha256 = wrongSha))
        )

        val serverListening = CompletableDeferred<Int>()
        val transferDone = CompletableDeferred<Boolean>()
        val verifiedMap = ConcurrentHashMap<String, Boolean>()
        val reportedFiles = ConcurrentHashMap<String, File>()
        val cancelServer = AtomicBoolean(false)

        val serverJob = launch(Dispatchers.IO) {
            receiver.startReceiverServer(
                port = 0,
                onIncomingRequest = { true },
                onProgress = { _, _, _ -> },
                onFileCompleted = { fileId, file, isVerified ->
                    reportedFiles[fileId] = file
                    verifiedMap[fileId] = isVerified
                },
                onTransferCompleted = { transferDone.complete(true) },
                isCancelled = { cancelServer.get() },
                onServerListening = { port -> serverListening.complete(port) }
            )
        }

        try {
            val port = withTimeout(5_000) { serverListening.await() }
            sender.sendFiles(
                peer = PeerDevice(id = "rx", name = "Rx", hostAddress = "127.0.0.1", port = port),
                manifest = manifest,
                items = listOf(item),
                onProgress = { _, _, _ -> },
                onFileVerified = {},
                isCancelled = { false }
            )
            withTimeout(5_000) { transferDone.await() }
            assertEquals(false, verifiedMap[item.id])
            val finalFile = reportedFiles[item.id]!!
            assertFalse("Corrupted file must not be committed to final destination", finalFile.exists())
            assertFalse("Staging .astron_tmp must be deleted on checksum mismatch", rxStorage.getStagingFile(finalFile).exists())
        } finally {
            cancelServer.set(true)
            receiver.stopReceiverServer()
            serverJob.cancel()
        }
    }
}
