package com.astron.app.transport.lightdrop

import android.graphics.Bitmap
import com.astron.app.core.security.CryptoManager
import com.astron.app.core.util.QrCodeGenerator
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.zip.CRC32

typealias Base64Compat = com.astron.app.core.util.Base64Compat

enum class OpticalDensity(val chunkSize: Int, val displayName: String, val description: String) {
    RESILIENT(128, "Resilient (128B)", "Maximum scanning stability for motion or low-light"),
    BALANCED(256, "Balanced (256B)", "Optimal speed and scanning reliability"),
    ULTRA(512, "Ultra-Dense (512B)", "Maximum throughput for high-resolution cameras")
}

data class OpticalFrame(
    val sessionId: Int,
    val frameIndex: Int,
    val totalFrames: Int,
    val payload: ByteArray,
    val checksumCrc32: Long,
    val fileName: String? = null,
    val fileSha256: String? = null
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is OpticalFrame) return false
        return sessionId == other.sessionId && frameIndex == other.frameIndex
    }

    override fun hashCode(): Int = 31 * sessionId + frameIndex
}

class LightDropManager {

    companion object {
        const val TAG = "LightDropManager"
        const val MAGIC = 0x4153544C // 'ASTL' in ASCII
        const val PROTOCOL_VERSION: Byte = 1
        const val DEFAULT_PAYLOAD_SIZE = 256 // Default 256 bytes
        const val MAX_OPTICAL_FILE_SIZE = 5L * 1024 * 1024 // 5 MB max for optical transfer
    }

    /**
     * SENDER: Streams a bounded InputStream into sequenced OpticalFrames with CRC32 checksums,
     * rejecting inputs exceeding [MAX_OPTICAL_FILE_SIZE] without unbounded memory allocation.
     */
    fun encodeStreamToFrames(
        inputStream: InputStream,
        sessionId: Int = (System.currentTimeMillis() and 0xFFFF).toInt(),
        density: OpticalDensity = OpticalDensity.BALANCED,
        fileName: String? = null
    ): List<OpticalFrame> {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var totalRead = 0L
        inputStream.use { stream ->
            while (true) {
                val n = stream.read(buf)
                if (n == -1) break
                totalRead += n
                require(totalRead <= MAX_OPTICAL_FILE_SIZE) {
                    "Stream size ($totalRead bytes) exceeds optical transfer limit (${MAX_OPTICAL_FILE_SIZE / (1024 * 1024)} MB)"
                }
                out.write(buf, 0, n)
            }
        }
        return encodeBytesToFrames(
            bytes = out.toByteArray(),
            sessionId = sessionId,
            density = density,
            fileName = fileName
        )
    }

    /**
     * SENDER: Streams a file into sequenced OpticalFrames with CRC32 checksums,
     * supporting adaptive density (128B, 256B, 512B) without buffering oversized files.
     */
    fun encodeFileToFrames(
        file: File,
        sessionId: Int = (System.currentTimeMillis() and 0xFFFF).toInt(),
        density: OpticalDensity = OpticalDensity.BALANCED,
        fileName: String? = file.name
    ): List<OpticalFrame> {
        require(file.length() <= MAX_OPTICAL_FILE_SIZE) {
            "File size (${file.length()} bytes) exceeds optical transfer limit (${MAX_OPTICAL_FILE_SIZE / (1024 * 1024)} MB)"
        }
        val chunkSize = density.chunkSize
        val fileSize = file.length()
        val totalFrames = ((fileSize + chunkSize - 1) / chunkSize).toInt().coerceAtLeast(1)
        val fileSha = file.inputStream().use { CryptoManager.computeSha256(it) }
        val frames = mutableListOf<OpticalFrame>()

        file.inputStream().buffered().use { stream ->
            val buffer = ByteArray(chunkSize)
            var frameIndex = 0
            var bytesRead: Int
            while (stream.read(buffer).also { bytesRead = it } != -1) {
                val chunk = if (bytesRead == buffer.size) buffer.copyOf() else buffer.copyOfRange(0, bytesRead)
                val crc = CRC32().also { it.update(chunk) }
                frames.add(
                    OpticalFrame(
                        sessionId = sessionId,
                        frameIndex = frameIndex,
                        totalFrames = totalFrames,
                        payload = chunk,
                        checksumCrc32 = crc.value,
                        fileName = fileName,
                        fileSha256 = if (frameIndex == 0) fileSha else null
                    )
                )
                frameIndex++
            }
        }
        if (frames.isEmpty()) {
            frames.add(
                OpticalFrame(
                    sessionId = sessionId,
                    frameIndex = 0,
                    totalFrames = 1,
                    payload = ByteArray(0),
                    checksumCrc32 = 0L,
                    fileName = fileName,
                    fileSha256 = fileSha
                )
            )
        }
        return frames
    }

    fun encodeBytesToFrames(
        bytes: ByteArray,
        sessionId: Int = (System.currentTimeMillis() and 0xFFFF).toInt(),
        density: OpticalDensity = OpticalDensity.BALANCED,
        fileName: String? = null
    ): List<OpticalFrame> {
        require(bytes.size.toLong() <= MAX_OPTICAL_FILE_SIZE) {
            "Payload size (${bytes.size} bytes) exceeds optical transfer limit (${MAX_OPTICAL_FILE_SIZE / (1024 * 1024)} MB)"
        }
        val chunkSize = density.chunkSize
        val totalFrames = ((bytes.size + chunkSize - 1) / chunkSize).coerceAtLeast(1)
        val dataSha = CryptoManager.computeSha256(ByteArrayInputStream(bytes))
        val frames = mutableListOf<OpticalFrame>()

        for (i in 0 until totalFrames) {
            val start = i * chunkSize
            val end = minOf(start + chunkSize, bytes.size)
            val chunkPayload = bytes.copyOfRange(start, end)

            val crc = CRC32()
            crc.update(chunkPayload)

            frames.add(
                OpticalFrame(
                    sessionId = sessionId,
                    frameIndex = i,
                    totalFrames = totalFrames,
                    payload = chunkPayload,
                    checksumCrc32 = crc.value,
                    fileName = fileName,
                    fileSha256 = if (i == 0) dataSha else null
                )
            )
        }
        return frames
    }

    /**
     * Formats an OpticalFrame into a compact visual transmission string.
     * Format: ASTL:version:sessionId:frameIdx:totalFrames:crc32:base64Payload[:urlEncodedFileName[:fileSha256]]
     */
    fun serializeFrame(frame: OpticalFrame): String {
        val b64 = Base64Compat.encodeToString(frame.payload)
        val base = "ASTL:$PROTOCOL_VERSION:${frame.sessionId}:${frame.frameIndex}:${frame.totalFrames}:${frame.checksumCrc32}:$b64"
        val encName = if (!frame.fileName.isNullOrBlank()) {
            try { java.net.URLEncoder.encode(frame.fileName, "UTF-8") } catch (_: Throwable) { frame.fileName }
        } else ""
        return when {
            !frame.fileSha256.isNullOrBlank() -> "$base:$encName:${frame.fileSha256}"
            encName.isNotEmpty() -> "$base:$encName"
            else -> base
        }
    }

    /**
     * SENDER: Renders an optical frame into a high-contrast QR code bitmap for screen presentation.
     */
    fun renderFrameBitmap(frame: OpticalFrame, size: Int = 512): Bitmap? {
        val payloadStr = serializeFrame(frame)
        return QrCodeGenerator.generateQrBitmap(payloadStr, size)
    }

    /**
     * RECEIVER: Parses a raw QR code string into a validated OpticalFrame,
     * rejecting out-of-range frameIndex / totalFrames or mismatched CRC32.
     */
    fun parseFrame(rawString: String): OpticalFrame? {
        try {
            if (!rawString.startsWith("ASTL:")) return null
            val parts = rawString.split(":")
            if (parts.size < 7) return null

            val version = parts[1].toByteOrNull() ?: return null
            if (version != PROTOCOL_VERSION) return null

            val sessionId = parts[2].toIntOrNull() ?: return null
            val frameIndex = parts[3].toIntOrNull() ?: return null
            val totalFrames = parts[4].toIntOrNull() ?: return null
            if (totalFrames <= 0 || frameIndex !in 0 until totalFrames) return null

            val expectedCrc = parts[5].toLongOrNull() ?: return null
            val b64Payload = parts[6]
            val fileName = if (parts.size >= 8 && parts[7].isNotBlank()) {
                try { java.net.URLDecoder.decode(parts[7], "UTF-8") } catch (_: Throwable) { parts[7] }
            } else null
            val fileSha256 = if (parts.size >= 9 && parts[8].isNotBlank()) parts[8] else null

            val payload = Base64Compat.decode(b64Payload)

            // Validate CRC32
            val crc = CRC32()
            crc.update(payload)
            if (crc.value != expectedCrc) {
                return null
            }

            return OpticalFrame(sessionId, frameIndex, totalFrames, payload, expectedCrc, fileName, fileSha256)
        } catch (_: Exception) {
            return null
        }
    }

    /**
     * RECEIVER: Accumulator session that collects incoming frames, validates session/bounds,
     * deduplicates, tracks missing frames, and reconstructs the completed file.
     */
    class ReceiverSession(val sessionId: Int, val totalFrames: Int) {
        private val collectedFrames = mutableMapOf<Int, ByteArray>()
        var detectedFileName: String? = null
            private set
        var expectedSha256: String? = null
            private set

        fun addFrame(frame: OpticalFrame): Boolean {
            if (frame.sessionId != sessionId) return false
            if (totalFrames <= 0 || frame.totalFrames != totalFrames) return false
            if (frame.frameIndex !in 0 until totalFrames) return false

            if (!frame.fileName.isNullOrBlank() && detectedFileName == null) {
                detectedFileName = frame.fileName
            }
            if (!frame.fileSha256.isNullOrBlank() && expectedSha256 == null) {
                expectedSha256 = frame.fileSha256
            }
            collectedFrames[frame.frameIndex] = frame.payload
            return isComplete()
        }

        fun verifyReconstructedSha256(bytes: ByteArray): Boolean {
            val expected = expectedSha256 ?: return false
            val actual = CryptoManager.computeSha256(ByteArrayInputStream(bytes))
            return CryptoManager.constantTimeEquals(actual.lowercase(), expected.lowercase())
        }

        fun isComplete(): Boolean = totalFrames > 0 && collectedFrames.size == totalFrames

        val progress: Float
            get() = if (totalFrames > 0) collectedFrames.size.toFloat() / totalFrames else 0f

        val receivedCount: Int
            get() = collectedFrames.size

        fun getMissingFrameIndices(): List<Int> {
            if (totalFrames <= 0) return emptyList()
            return (0 until totalFrames).filter { !collectedFrames.containsKey(it) }
        }

        fun getReceivedFrameIndices(): Set<Int> = collectedFrames.keys.toSet()

        fun reconstructBytes(): ByteArray {
            val bos = ByteArrayOutputStream()
            for (i in 0 until totalFrames) {
                val chunk = collectedFrames[i] ?: error("Missing frame $i")
                bos.write(chunk)
            }
            return bos.toByteArray()
        }
    }
}
