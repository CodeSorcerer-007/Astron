package com.astron.app

import android.content.Context
import android.content.ContextWrapper
import com.astron.app.core.storage.StorageManager
import com.astron.app.transport.bluetooth.BluetoothClassicTransport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer

class BluetoothClassicHardeningTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun createDummyContext(): Context = object : ContextWrapper(null) {
        override fun getSystemService(name: String): Any? = null
        override fun getApplicationContext(): Context = this
        override fun getPackageName(): String = "com.astron.app"
    }

    @Test
    fun testEcdhHandshakeExchangesNoSecretAndVerifiesStagingSha256() = runBlocking {
        val ctx = createDummyContext()
        val rxDir = tempFolder.newFolder("bt_rx")
        val rxStorage = StorageManager(ctx).apply { customDownloadDirectory = rxDir }
        val sender = BluetoothClassicTransport(ctx)
        val receiver = BluetoothClassicTransport(ctx)

        val payload = "Bluetooth v2 ECDH PFS payload ".repeat(250).toByteArray(Charsets.UTF_8)
        val server = ServerSocket(0)
        val firstFourWireBytes = CompletableDeferred<Int>()

        try {
            val rxJob = async(Dispatchers.IO) {
                server.accept().use { s ->
                    val sniffIn = s.getInputStream()
                    // Capture first 4 bytes while passing stream untouched via small wrapper
                    val wrappedIn = object : java.io.FilterInputStream(sniffIn) {
                        private var idx = 0
                        private val hdr = ByteArray(4)
                        override fun read(): Int {
                            val v = super.read()
                            if (v != -1 && idx < 4) {
                                hdr[idx++] = v.toByte()
                                if (idx == 4) firstFourWireBytes.complete(ByteBuffer.wrap(hdr).int)
                            }
                            return v
                        }
                        override fun read(b: ByteArray, off: Int, len: Int): Int {
                            val n = super.read(b, off, len)
                            if (n > 0 && idx < 4) {
                                val take = minOf(4 - idx, n)
                                System.arraycopy(b, off, hdr, idx, take)
                                idx += take
                                if (idx == 4) firstFourWireBytes.complete(ByteBuffer.wrap(hdr).int)
                            }
                            return n
                        }
                    }
                    receiver.receiveStreamToFilePair(
                        inRaw = wrappedIn,
                        outRaw = s.getOutputStream(),
                        storageManager = rxStorage
                    )
                }
            }

            val txJob = async(Dispatchers.IO) {
                Socket("127.0.0.1", server.localPort).use { client ->
                    sender.sendStreamPair(
                        outRaw = client.getOutputStream(),
                        inRaw = client.getInputStream(),
                        data = ByteArrayInputStream(payload),
                        totalBytes = payload.size.toLong(),
                        fileName = "bt_ecdh_test.txt"
                    )
                }
            }

            val txOk = withTimeout(10_000) { txJob.await() }
            val rxResult = withTimeout(10_000) { rxJob.await() }
            val protoVersion = withTimeout(5_000) { firstFourWireBytes.await() }

            assertEquals(BluetoothClassicTransport.PROTOCOL_VERSION, protoVersion)
            assertTrue(txOk)
            assertNotNull(rxResult)
            assertTrue(rxResult!!.verified)
            assertArrayEquals(payload, rxResult.file.readBytes())
            assertFalse(File(rxDir, ".astron_tmp").listFiles()?.isNotEmpty() == true)
        } finally {
            try { server.close() } catch (_: Exception) {}
        }
    }

    @Test
    fun testMultiFileBatchPairSendsAndVerifiesMultipleFilesInOneHandshake() = runBlocking {
        val ctx = createDummyContext()
        val rxDir = tempFolder.newFolder("bt_batch_rx")
        val rxStorage = StorageManager(ctx).apply { customDownloadDirectory = rxDir }
        val sender = BluetoothClassicTransport(ctx)
        val receiver = BluetoothClassicTransport(ctx)

        val fileA = "First Bluetooth Batch File!".toByteArray(Charsets.UTF_8)
        val fileB = ByteArray(12_345) { (it % 199).toByte() }
        val server = ServerSocket(0)

        try {
            val rxJob = async(Dispatchers.IO) {
                server.accept().use { s ->
                    receiver.receiveBatchToFilePair(
                        inRaw = s.getInputStream(),
                        outRaw = s.getOutputStream(),
                        storageManager = rxStorage
                    )
                }
            }

            val entries: List<Triple<String, Long, () -> InputStream?>> = listOf(
                Triple("batch_one.txt", fileA.size.toLong()) { ByteArrayInputStream(fileA) },
                Triple("batch_two.bin", fileB.size.toLong()) { ByteArrayInputStream(fileB) }
            )

            val txJob = async(Dispatchers.IO) {
                Socket("127.0.0.1", server.localPort).use { client ->
                    sender.sendBatchPair(
                        outRaw = client.getOutputStream(),
                        inRaw = client.getInputStream(),
                        entries = entries
                    )
                }
            }

            val txOk = withTimeout(10_000) { txJob.await() }
            val results = withTimeout(10_000) { rxJob.await() }

            assertTrue(txOk)
            assertEquals(2, results.size)
            assertArrayEquals(fileA, results[0].file.readBytes())
            assertArrayEquals(fileB, results[1].file.readBytes())
        } finally {
            try { server.close() } catch (_: Exception) {}
        }
    }

    @Test
    fun testTruncatedBluetoothStreamCleansStagingAndReturnsNull() = runBlocking {
        val ctx = createDummyContext()
        val rxDir = tempFolder.newFolder("bt_abort_rx")
        val rxStorage = StorageManager(ctx).apply { customDownloadDirectory = rxDir }
        val sender = BluetoothClassicTransport(ctx)
        val receiver = BluetoothClassicTransport(ctx)

        val payload = ByteArray(8192) { (it and 0xFF).toByte() }
        val server = ServerSocket(0)

        try {
            val rxJob = async(Dispatchers.IO) {
                server.accept().use { s ->
                    receiver.receiveStreamToFilePair(
                        inRaw = s.getInputStream(),
                        outRaw = s.getOutputStream(),
                        storageManager = rxStorage
                    )
                }
            }

            // Abort mid-stream so receiver never sees encrypted SHA trailer
            val txJob = async(Dispatchers.IO) {
                Socket("127.0.0.1", server.localPort).use { client ->
                    var chunks = 0
                    sender.sendStreamPair(
                        outRaw = client.getOutputStream(),
                        inRaw = client.getInputStream(),
                        data = ByteArrayInputStream(payload),
                        totalBytes = payload.size.toLong(),
                        fileName = "aborted.bin",
                        isActive = {
                            chunks++
                            chunks <= 1
                        }
                    )
                }
            }

            txJob.await()
            val rxResult = withTimeout(10_000) { rxJob.await() }
            assertNull("Aborted Bluetooth stream must never commit partial file", rxResult)
            assertFalse(File(rxDir, "aborted.bin").exists())
            assertFalse(File(rxDir, ".astron_tmp").listFiles()?.isNotEmpty() == true)
        } finally {
            try { server.close() } catch (_: Exception) {}
        }
    }
}
