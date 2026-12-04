package com.astron.app.core.nfc

import android.nfc.NdefMessage
import android.nfc.cardemulation.HostApduService
import android.os.Bundle
import android.util.Log
import java.nio.ByteBuffer
import java.util.Arrays

/**
 * Standards-compliant NFC Forum Type 4 Tag Host Card Emulation (HCE) service.
 *
 * Replaces deprecated Android Beam (`setNdefPushMessage`) on Android 10–16 so two
 * Android phones held back-to-back while one is on ReceiveScreen exchange Astron's
 * pairing NDEF record reliably via ISO-DEP APDU framing.
 */
class AstronNfcHceService : HostApduService() {

    private var selectedFile: SelectedFile = SelectedFile.NONE

    private enum class SelectedFile { NONE, CC, NDEF }

    override fun processCommandApdu(commandApdu: ByteArray?, extras: Bundle?): ByteArray {
        val activePayload = NfcManager.activeHcePayload ?: return STATUS_FILE_NOT_FOUND
        val response = Type4NdefTagEngine.processApdu(
            apdu = commandApdu,
            ndefMessage = activePayload.toNdefMessage(),
            selectedFile = selectedFile.ordinal
        )
        selectedFile = SelectedFile.entries.getOrElse(response.nextSelectedFile) { SelectedFile.NONE }
        return response.apduResponse
    }

    override fun onDeactivated(reason: Int) {
        selectedFile = SelectedFile.NONE
        Log.d(TAG, "NFC HCE deactivated (reason=$reason)")
    }

    companion object {
        private const val TAG = "AstronNfcHceService"
        val STATUS_SUCCESS = byteArrayOf(0x90.toByte(), 0x00.toByte())
        val STATUS_FILE_NOT_FOUND = byteArrayOf(0x6A.toByte(), 0x82.toByte())
        val STATUS_WRONG_PARAMS = byteArrayOf(0x6A.toByte(), 0x86.toByte())
    }
}

/**
 * Pure Kotlin ISO-DEP Type 4 Tag APDU state machine (fully JVM unit-testable).
 */
object Type4NdefTagEngine {
    // NFC Forum NDEF Type 4 Application AID: D2760000850101
    private val NDEF_AID = byteArrayOf(
        0xD2.toByte(), 0x76.toByte(), 0x00.toByte(), 0x00.toByte(),
        0x85.toByte(), 0x01.toByte(), 0x01.toByte()
    )
    private val FILE_CC = byteArrayOf(0xE1.toByte(), 0x03.toByte())
    private val FILE_NDEF = byteArrayOf(0xE1.toByte(), 0x04.toByte())

    // Capability Container (15 bytes): CCLEN=0x000F, Version=2.0, MLe=0x00FF, MLc=0x00FF, TLV(E104, 7FFF, RO=FF)
    val CAPABILITY_CONTAINER = byteArrayOf(
        0x00, 0x0F,
        0x20,
        0x00, 0xFF.toByte(),
        0x00, 0xFF.toByte(),
        0x04, 0x06,
        0xE1.toByte(), 0x04,
        0x7F, 0xFF.toByte(),
        0x00,
        0xFF.toByte() // read-only tag
    )

    private val STATUS_OK = byteArrayOf(0x90.toByte(), 0x00.toByte())
    private val STATUS_NOT_FOUND = byteArrayOf(0x6A.toByte(), 0x82.toByte())
    private val STATUS_WRONG_LEN = byteArrayOf(0x6C.toByte(), 0x00.toByte())
    private val STATUS_INS_NOT_SUPPORTED = byteArrayOf(0x6D.toByte(), 0x00.toByte())

    data class ApduStepResult(
        val apduResponse: ByteArray,
        val nextSelectedFile: Int
    )

    fun buildNdefFileBytes(ndefBytes: ByteArray): ByteArray {
        val buf = ByteBuffer.allocate(2 + ndefBytes.size)
        buf.putShort(ndefBytes.size.toShort())
        buf.put(ndefBytes)
        return buf.array()
    }

    fun processApdu(
        apdu: ByteArray?,
        ndefMessage: NdefMessage?,
        selectedFile: Int
    ): ApduStepResult {
        if (apdu == null || apdu.size < 4 || ndefMessage == null) {
            return ApduStepResult(STATUS_NOT_FOUND, 0)
        }
        return processRawNdefApdu(apdu, ndefMessage.toByteArray(), selectedFile)
    }

    fun processRawNdefApdu(
        apdu: ByteArray?,
        rawNdefBytes: ByteArray?,
        selectedFile: Int
    ): ApduStepResult {
        if (apdu == null || apdu.size < 4 || rawNdefBytes == null) {
            return ApduStepResult(STATUS_NOT_FOUND, 0)
        }

        val cla = apdu[0].toInt() and 0xFF
        val ins = apdu[1].toInt() and 0xFF
        val p1 = apdu[2].toInt() and 0xFF
        val p2 = apdu[3].toInt() and 0xFF

        if (cla != 0x00) return ApduStepResult(STATUS_INS_NOT_SUPPORTED, selectedFile)

        // SELECT command (INS = 0xA4)
        if (ins == 0xA4) {
            if (apdu.size < 5) return ApduStepResult(STATUS_NOT_FOUND, selectedFile)
            val lc = apdu[4].toInt() and 0xFF
            if (apdu.size < 5 + lc) return ApduStepResult(STATUS_WRONG_LEN, selectedFile)
            val data = apdu.copyOfRange(5, 5 + lc)

            // Select Application AID (P1 = 0x04)
            if (p1 == 0x04 && Arrays.equals(data, NDEF_AID)) {
                return ApduStepResult(STATUS_OK, 0)
            }
            // Select Elementary File (P1 = 0x00, P2 = 0x0C)
            if (p1 == 0x00) {
                return when {
                    Arrays.equals(data, FILE_CC) -> ApduStepResult(STATUS_OK, 1)
                    Arrays.equals(data, FILE_NDEF) -> ApduStepResult(STATUS_OK, 2)
                    else -> ApduStepResult(STATUS_NOT_FOUND, selectedFile)
                }
            }
            return ApduStepResult(STATUS_NOT_FOUND, selectedFile)
        }

        // READ BINARY command (INS = 0xB0)
        if (ins == 0xB0) {
            val fileBytes = when (selectedFile) {
                1 -> CAPABILITY_CONTAINER
                2 -> buildNdefFileBytes(rawNdefBytes)
                else -> return ApduStepResult(STATUS_NOT_FOUND, selectedFile)
            }
            val offset = (p1 shl 8) or p2
            val requestedLen = if (apdu.size >= 5) {
                val le = apdu[4].toInt() and 0xFF
                if (le == 0) 256 else le
            } else 0

            if (offset > fileBytes.size) {
                return ApduStepResult(STATUS_WRONG_LEN, selectedFile)
            }
            val available = (fileBytes.size - offset).coerceAtMost(requestedLen)
            val slice = fileBytes.copyOfRange(offset, offset + available)
            return ApduStepResult(slice + STATUS_OK, selectedFile)
        }

        return ApduStepResult(STATUS_INS_NOT_SUPPORTED, selectedFile)
    }
}
