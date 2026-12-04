package com.astron.app

import android.content.Context
import android.content.ContextWrapper
import com.astron.app.core.model.DuplicateAction
import com.astron.app.core.model.TransferDirection
import com.astron.app.core.model.TransferHistoryRecord
import com.astron.app.core.model.TransportType
import com.astron.app.core.nfc.Type4NdefTagEngine
import com.astron.app.core.storage.StorageManager
import com.astron.app.core.util.AppFileManager
import com.astron.app.transport.ble.BleBeaconManager
import com.astron.app.transport.ble.BleBeaconPayload
import com.astron.app.transport.internet.InternetRelayTransport
import com.astron.app.transport.lightdrop.Base64Compat
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipFile

class ProductionHardeningTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun dummyContext(): Context = object : ContextWrapper(null) {
        override fun getSystemService(name: String): Any? = null
        override fun getApplicationContext(): Context = this
        override fun getPackageName(): String = "com.astron.app"
    }

    @Test
    fun testType4NdefTagEngineFullIsoDepExchange() {
        val sampleNdef = "astron://pair?name=Pixel&ip=192.168.1.42&port=52737"
            .toByteArray(Charsets.UTF_8)

        // 1. SELECT AID D2760000850101
        val selectAid = byteArrayOf(
            0x00, 0xA4.toByte(), 0x04, 0x00, 0x07,
            0xD2.toByte(), 0x76, 0x00, 0x00, 0x85.toByte(), 0x01, 0x01,
            0x00
        )
        val aidStep = Type4NdefTagEngine.processRawNdefApdu(selectAid, sampleNdef, 0)
        assertArrayEquals(byteArrayOf(0x90.toByte(), 0x00), aidStep.apduResponse)

        // 2. SELECT CC file E103
        val selectCc = byteArrayOf(0x00, 0xA4.toByte(), 0x00, 0x0C, 0x02, 0xE1.toByte(), 0x03)
        val ccStep = Type4NdefTagEngine.processRawNdefApdu(selectCc, sampleNdef, aidStep.nextSelectedFile)
        assertEquals(1, ccStep.nextSelectedFile)
        assertArrayEquals(byteArrayOf(0x90.toByte(), 0x00), ccStep.apduResponse)

        // 3. READ BINARY CC file
        val readCc = byteArrayOf(0x00, 0xB0.toByte(), 0x00, 0x00, 0x0F)
        val readCcStep = Type4NdefTagEngine.processRawNdefApdu(readCc, sampleNdef, ccStep.nextSelectedFile)
        assertEquals(15 + 2, readCcStep.apduResponse.size)
        assertArrayEquals(
            Type4NdefTagEngine.CAPABILITY_CONTAINER,
            readCcStep.apduResponse.copyOfRange(0, 15)
        )

        // 4. SELECT NDEF file E104
        val selectNdef = byteArrayOf(0x00, 0xA4.toByte(), 0x00, 0x0C, 0x02, 0xE1.toByte(), 0x04)
        val ndefSelectStep = Type4NdefTagEngine.processRawNdefApdu(selectNdef, sampleNdef, ccStep.nextSelectedFile)
        assertEquals(2, ndefSelectStep.nextSelectedFile)

        // 5. READ BINARY NDEF length + payload
        val readLen = byteArrayOf(0x00, 0xB0.toByte(), 0x00, 0x00, 0x02)
        val lenStep = Type4NdefTagEngine.processRawNdefApdu(readLen, sampleNdef, ndefSelectStep.nextSelectedFile)
        val nlen = ((lenStep.apduResponse[0].toInt() and 0xFF) shl 8) or (lenStep.apduResponse[1].toInt() and 0xFF)
        assertEquals(sampleNdef.size, nlen)

        val readPayload = byteArrayOf(0x00, 0xB0.toByte(), 0x00, 0x02, nlen.toByte())
        val payloadStep = Type4NdefTagEngine.processRawNdefApdu(readPayload, sampleNdef, ndefSelectStep.nextSelectedFile)
        val reconstructed = payloadStep.apduResponse.copyOfRange(0, nlen)
        assertArrayEquals(sampleNdef, reconstructed)
    }

    @Test
    fun testType4NdefTagEngineRejectsUnknownAid() {
        val badAid = byteArrayOf(0x00, 0xA4.toByte(), 0x04, 0x00, 0x02, 0xAA.toByte(), 0xBB.toByte())
        val res = Type4NdefTagEngine.processRawNdefApdu(badAid, byteArrayOf(1, 2, 3), 0)
        assertArrayEquals(byteArrayOf(0x6A, 0x82.toByte()), res.apduResponse)
    }

    @Test
    fun testSplitApkBundlePacksBaseAndAllSplitsWithUniqueEntries() {
        val baseApk = File(tempFolder.root, "base.apk").apply { writeBytes(byteArrayOf(1, 2, 3, 4, 5)) }
        val splitArm = File(tempFolder.root, "split_config.arm64_v8a.apk").apply { writeBytes(byteArrayOf(10, 20, 30)) }
        val splitXhdpi = File(tempFolder.root, "split_config.xxhdpi.apk").apply { writeBytes(byteArrayOf(40, 50, 60, 70)) }
        val dupDir = tempFolder.newFolder("dup")
        val dupSplit = File(dupDir, "split_config.xxhdpi.apk").apply { writeBytes(byteArrayOf(80, 90)) }

        val bundleOut = File(tempFolder.root, "bundle.apks")
        AppFileManager.buildSplitApkBundle(bundleOut, baseApk, listOf(splitArm, splitXhdpi, dupSplit))

        assertTrue(bundleOut.exists())
        ZipFile(bundleOut).use { zip ->
            val names = zip.entries().toList().map { it.name }
            assertEquals(4, names.size)
            assertTrue("base.apk" in names)
            assertTrue("split_config.arm64_v8a.apk" in names)
            assertTrue("split_config.xxhdpi.apk" in names)
            assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5), zip.getInputStream(zip.getEntry("base.apk")).readBytes())
        }
    }

    @Test
    fun testStorageManagerPreventsCanonicalPathTraversal() = runBlocking {
        val rootDir = tempFolder.newFolder("downloads_root")
        val storage = StorageManager(dummyContext()).apply { customDownloadDirectory = rootDir }

        val evil = storage.prepareDestinationFile(
            rawName = "../../secret.txt",
            relativePath = "../../../etc/passwd/..%2f..",
            duplicateAction = DuplicateAction.REPLACE
        )
        assertTrue(
            "Resolved path ${evil.canonicalPath} must remain strictly inside ${rootDir.canonicalPath}",
            evil.canonicalPath.startsWith(rootDir.canonicalPath)
        )

        val directEvil = storage.createDestinationFile("payload.bin", "../../outside")
        assertTrue(
            "Created file ${directEvil.canonicalPath} must stay inside download root",
            directEvil.canonicalPath.startsWith(rootDir.canonicalPath)
        )
    }

    @Test
    fun testInternetRelayMultiFileIndexNeverDoubleIncrements() {
        val (afterSizeEnd, flagAfterSizeEnd) = InternetRelayTransport.advanceFileIndex(
            currentIndex = 1,
            alreadyFinishedCurrentFile = true
        )
        assertEquals(1, afterSizeEnd)
        assertFalse(flagAfterSizeEnd)

        val (afterControlOnly, flagAfterControl) = InternetRelayTransport.advanceFileIndex(
            currentIndex = 1,
            alreadyFinishedCurrentFile = false
        )
        assertEquals(2, afterControlOnly)
        assertFalse(flagAfterControl)
    }

    @Test
    fun testBleBeaconV2PayloadRoundtripWithIpv4Address() {
        val v2 = BleBeaconPayload(
            version = 2,
            flags = BleBeaconManager.FLAG_LAN_READY,
            port = 52737,
            deviceName = "Pixel3aXL",
            deviceId = "ble-01",
            ipv4Address = "192.168.1.42"
        )
        val encoded = BleBeaconManager.serializePayload(v2)
        assertTrue("BLE v2 packet must fit comfortably in 20 bytes", encoded.size <= 20)

        val decoded = BleBeaconManager.parsePayload(encoded, "ble-01")
        assertNotNull(decoded)
        assertEquals(2, decoded!!.version)
        assertEquals("192.168.1.42", decoded.ipv4Address)
        assertEquals("Pixel3aXL", decoded.deviceName)
        assertEquals(52737, decoded.port)
    }

    @Test
    fun testTransferHistoryRecordBackwardCompatibleFailureReason() {
        val legacyJson = """
            {"id":"1","peerName":"OldPeer","direction":"SEND","fileCount":1,"totalBytes":512,"timestamp":1000,"durationMs":50,"status":"Completed","transportType":"LOCAL_WIFI"}
        """.trimIndent()
        val json = Json { ignoreUnknownKeys = true }
        val legacy = json.decodeFromString<TransferHistoryRecord>(legacyJson)
        assertNull(legacy.failureReason)

        val failed = legacy.copy(status = "Failed", failureReason = "Connection timed out")
        val encoded = json.encodeToString(TransferHistoryRecord.serializer(), failed)
        val restored = json.decodeFromString<TransferHistoryRecord>(encoded)
        assertEquals("Connection timed out", restored.failureReason)
    }

    @Test
    fun testPureKotlinBase64CompatRoundtripAllByteValuesAndPadding() {
        assertEquals("", Base64Compat.encodeToString(byteArrayOf()))
        assertArrayEquals(byteArrayOf(), Base64Compat.decode(""))

        for (len in listOf(1, 2, 3, 4, 5, 17, 256)) {
            val payload = ByteArray(len) { idx -> ((idx * 37) and 0xFF).toByte() }
            val b64 = Base64Compat.encodeToString(payload)
            assertArrayEquals(payload, Base64Compat.decode(b64))
        }
        assertEquals("TWFu", Base64Compat.encodeToString("Man".toByteArray(Charsets.US_ASCII)))
        assertEquals("TWE=", Base64Compat.encodeToString("Ma".toByteArray(Charsets.US_ASCII)))
        assertEquals("TQ==", Base64Compat.encodeToString("M".toByteArray(Charsets.US_ASCII)))
    }

    @Test
    fun testStorageManagerStagingAtomicCommitAndNegativeOffsetRejection() {
        val rootDir = tempFolder.newFolder("staging_root")
        val storage = StorageManager(dummyContext()).apply { customDownloadDirectory = rootDir }

        val target = File(rootDir, "verified_bundle.bin")
        val staging = storage.getStagingFile(target)
        assertEquals("verified_bundle.bin.astron_tmp", staging.name)

        storage.openWriteSession(staging, 0L).use { session ->
            val data = "AtomicAstronPayload".toByteArray(Charsets.UTF_8)
            session.writeChunk(data, data.size)
        }
        assertTrue(staging.exists())
        assertFalse(target.exists())

        val committed = storage.commitStagingFile(staging, target)
        assertTrue(committed.exists())
        assertFalse(staging.exists())
        assertEquals("AtomicAstronPayload", target.readText(Charsets.UTF_8))

        val orphaned = File(rootDir, "stale.bin.astron_tmp").apply {
            writeText("stale")
            setLastModified(System.currentTimeMillis() - 48 * 60 * 60 * 1000L)
        }
        assertEquals(1, storage.cleanupOrphanedPartialFiles())
        assertFalse(orphaned.exists())

        var negRejected = false
        try {
            storage.openWriteSession(target, -1L)
        } catch (_: IllegalArgumentException) {
            negRejected = true
        }
        assertTrue("Negative offset must throw IllegalArgumentException", negRejected)
    }

    @Test
    fun testInternetRelaySchemeDecoupledFromPort443() {
        assertEquals("wss", InternetRelayTransport.resolveWebSocketScheme(useTls = true))
        assertEquals("ws", InternetRelayTransport.resolveWebSocketScheme(useTls = false))
    }
}
