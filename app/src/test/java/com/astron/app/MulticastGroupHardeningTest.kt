package com.astron.app

import android.content.Context
import android.content.ContextWrapper
import com.astron.app.core.model.ManifestItem
import com.astron.app.core.model.TransferItem
import com.astron.app.core.model.TransferManifest
import com.astron.app.core.security.CryptoManager
import com.astron.app.core.storage.StorageManager
import com.astron.app.transport.multicast.MulticastGroupManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket

class MulticastGroupHardeningTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun createDummyContext(): Context = object : ContextWrapper(null) {
        override fun getSystemService(name: String): Any? = null
        override fun getApplicationContext(): Context = this
        override fun getPackageName(): String = "com.astron.app"
    }

    @Test
    fun testVerifySha256FailsClosedOnNullBlankOrWrongHash() {
        val file = tempFolder.newFile("sha_check.bin").apply { writeBytes("verify-me".toByteArray()) }
        val expectedSha = file.inputStream().use { CryptoManager.computeSha256(it) }

        assertTrue(MulticastGroupManager.verifySha256Matches(file, expectedSha))
        assertFalse(MulticastGroupManager.verifySha256Matches(file, null))
        assertFalse(MulticastGroupManager.verifySha256Matches(file, ""))
        assertFalse(MulticastGroupManager.verifySha256Matches(file, "   "))
        assertFalse(MulticastGroupManager.verifySha256Matches(file, "0000000000000000000000000000000000000000000000000000000000000000"))
    }

    @Test
    fun testEcdhGroupKeyWrapAndEncryptedRoundtripOverLoopback() = runBlocking {
        val ctx = createDummyContext()
        val rxDir = tempFolder.newFolder("mcast_rx")
        val txDir = tempFolder.newFolder("mcast_tx")
        val rxStorage = StorageManager(ctx).apply { customDownloadDirectory = rxDir }
        val txStorage = StorageManager(ctx).apply { customDownloadDirectory = txDir }

        val rxManager = MulticastGroupManager(ctx, rxStorage)
        val txManager = MulticastGroupManager(ctx, txStorage)

        // > 9 KB ensures multiple chunks AND multiple FEC parity blocks
        val payload = ByteArray(9500) { i -> ((i * 31) and 0xFF).toByte() }
        val srcFile = File(txDir, "group_broadcast.bin").apply { writeBytes(payload) }
        val expectedSha = srcFile.inputStream().use { CryptoManager.computeSha256(it) }

        val manifest = TransferManifest(
            sessionId = "mcast-session-hardened-1",
            senderDeviceId = "tx-mcast",
            senderDeviceName = "Broadcaster",
            totalFiles = 1,
            totalBytes = payload.size.toLong(),
            items = listOf(
                ManifestItem(
                    id = "m-file-1",
                    name = "group_broadcast.bin",
                    size = payload.size.toLong(),
                    mimeType = "application/octet-stream",
                    checksumSha256 = expectedSha
                )
            )
        )
        val item = TransferItem(
            id = "m-file-1",
            name = "group_broadcast.bin",
            size = payload.size.toLong(),
            mimeType = "application/octet-stream",
            realFilePath = srcFile.absolutePath,
            checksumSha256 = expectedSha
        )

        val listeningPort = CompletableDeferred<Int>()
        val receiverDone = CompletableDeferred<Boolean>()
        var committedFile: File? = null

        val rxJob = launch(Dispatchers.IO) {
            rxManager.startGroupReceiver(
                onManifestReceived = { },
                onProgress = { _, _, _ -> },
                onFileFinished = { _, file -> committedFile = file },
                onComplete = { ok -> receiverDone.complete(ok) },
                groupIp = "127.0.0.1",
                groupPort = 0,
                onReceiverListening = { port -> listeningPort.complete(port) }
            )
        }

        val port = withTimeout(5000) { listeningPort.await() }
        val senderDone = CompletableDeferred<Boolean>()

        val txJob = launch(Dispatchers.IO) {
            txManager.startGroupBroadcast(
                manifest = manifest,
                items = listOf(item),
                onProgress = { _, _, _ -> },
                onComplete = { ok -> senderDone.complete(ok) },
                groupIp = "127.0.0.1",
                groupPort = port
            )
        }

        val txOk = withTimeout(15_000) { senderDone.await() }
        val rxOk = withTimeout(15_000) { receiverDone.await() }
        txJob.cancel()
        rxJob.cancel()

        assertTrue("Sender broadcast must succeed", txOk)
        assertTrue("Receiver commit must succeed", rxOk)
        val committed = committedFile ?: throw AssertionError("Expected committed multicast file")
        assertTrue(committed.exists())
        assertArrayEquals(payload, committed.readBytes())
        assertFalse(File(rxDir, ".astron_tmp").listFiles()?.isNotEmpty() == true)
    }

    @Test
    fun testXorParityRecoveryIsCompatibleWithAesGcmEncryption() {
        val secretB64 = android.util.Base64.encodeToString(CryptoManager.generateRandomBytes(32), android.util.Base64.NO_WRAP)
        // Use pure CryptoManager key derivation + AES-GCM to verify parity recovery preserves exact block bytes
        val key = MulticastGroupManager.deriveGroupKeyFromSecret(
            com.astron.app.core.util.Base64Compat.encodeToString(CryptoManager.generateRandomBytes(32)),
            "fec-test"
        )
        val c0 = ByteArray(64) { (it + 1).toByte() }
        val c1 = ByteArray(64) { (it * 3).toByte() }
        val c2 = ByteArray(64) { (it xor 0x55).toByte() }
        val c3 = ByteArray(32) { (it + 9).toByte() } // short tail chunk padded inside XOR

        val parity = ByteArray(64)
        listOf(c0, c1, c2, c3).forEach { chunk ->
            for (i in chunk.indices) {
                parity[i] = (parity[i].toInt() xor chunk[i].toInt()).toByte()
            }
        }

        val encParity = CryptoManager.encryptAesGcm(parity, key)
        val decParity = CryptoManager.decryptAesGcm(encParity, key)

        // Simulate missing c2 -> XOR known [c0, c1, c3, decParity]
        val recovered = decParity.copyOf()
        listOf(c0, c1, c3).forEach { chunk ->
            for (i in chunk.indices) {
                recovered[i] = (recovered[i].toInt() xor chunk[i].toInt()).toByte()
            }
        }
        assertArrayEquals(c2, recovered)
    }
}
