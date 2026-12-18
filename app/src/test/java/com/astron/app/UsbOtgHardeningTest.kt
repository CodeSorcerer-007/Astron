package com.astron.app

import android.content.Context
import android.content.ContextWrapper
import com.astron.app.core.model.TransferItem
import com.astron.app.core.security.CryptoManager
import com.astron.app.transport.usb.UsbDriveInfo
import com.astron.app.transport.usb.UsbOtgManager
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class UsbOtgHardeningTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun createDummyContext(filesDir: File): Context = object : ContextWrapper(null) {
        override fun getSystemService(name: String): Any? = null
        override fun getApplicationContext(): Context = this
        override fun getPackageName(): String = "com.astron.app"
        override fun getFilesDir(): File = filesDir
    }

    @Test
    fun testScanDoesNotFabricateInternalStorageFallbackDrive() {
        val internalDir = tempFolder.newFolder("internal_files")
        val manager = UsbOtgManager(createDummyContext(internalDir))

        val drives = manager.scanMountedUsbDrives()
        assertTrue("Unmounted USB OTG must return empty drive list without fake fallback", drives.isEmpty())
        assertFalse(manager.isUsbDriveConnected())
    }

    @Test
    fun testExportFilesToUsbUsesStagingAndCommitsVerifiedFile() = runBlocking {
        val internalDir = tempFolder.newFolder("internal_files_2")
        val usbMountDir = tempFolder.newFolder("usb_mount")
        val srcFile = tempFolder.newFile("usb_doc.bin")
        val payload = "Direct USB OTG staged transfer".toByteArray(Charsets.UTF_8)
        srcFile.writeBytes(payload)
        val sha = srcFile.inputStream().use { CryptoManager.computeSha256(it) }

        val manager = UsbOtgManager(createDummyContext(internalDir))
        val drive = UsbDriveInfo(
            id = "usb-1",
            name = "Test Thumb Drive",
            path = usbMountDir.absolutePath,
            totalSpaceBytes = 1_000_000_000L,
            freeSpaceBytes = 500_000_000L,
            isWritable = true
        )
        val item = TransferItem(
            id = "u-1",
            name = "usb_doc.bin",
            size = payload.size.toLong(),
            mimeType = "application/octet-stream",
            realFilePath = srcFile.absolutePath,
            checksumSha256 = sha
        )

        val ok = manager.exportFilesToUsb(
            targetDrive = drive,
            items = listOf(item),
            onProgress = { _, _, _ -> },
            onFileCompleted = {},
            isCancelled = { false }
        )

        assertTrue(ok)
        val exported = File(usbMountDir, "Astron_Export/usb_doc.bin")
        assertTrue(exported.exists())
        assertArrayEquals(payload, exported.readBytes())
        assertFalse(File(usbMountDir, "Astron_Export/.astron_tmp").listFiles()?.isNotEmpty() == true)
    }
}
