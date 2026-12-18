package com.astron.app.transport.webdrop

import android.content.Context
import android.util.Log
import androidx.core.net.toUri
import com.astron.app.core.model.TransferItem
import com.astron.app.core.security.CryptoManager
import com.astron.app.core.storage.StorageManager
import com.astron.app.core.util.AstronLog
import com.astron.app.core.util.NetworkUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.BindException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec

class WebDropServer(
    context: Context,
    private val storageManager: StorageManager
) {
    private val appContext: Context = context.applicationContext ?: context

    @Serializable
    private data class WebDropStatusPayload(
        val deviceName: String,
        val filesCount: Int
    )

    @Serializable
    private data class WebDropUploadAck(
        val status: String,
        val file: String
    )

    companion object {
        const val TAG = "WebDropServer"
        const val DEFAULT_PORT = 8080
        const val MAX_PORT_FALLBACK_OFFSET = 15
        const val MAX_UPLOAD_BYTES = 10L * 1024 * 1024 * 1024 // 10 GB

        private val jsonSerializer = Json

        @Volatile
        var activeDisplayUrl: String? = null
            private set

        @Volatile
        private var stopActiveCallback: (() -> Unit)? = null

        fun stopActiveServer() {
            stopActiveCallback?.invoke()
        }

        fun htmlEscape(s: String): String =
            s.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&#39;")
    }

    private var serverSocket: ServerSocket? = null
    private var isRunning = false
    private var executor: java.util.concurrent.ExecutorService? = null

    private var sharedFiles: List<TransferItem> = emptyList()
    private var sessionToken: String = ""
    private var deviceName: String = ""

    val currentSessionToken: String
        get() = sessionToken

    val actualPort: Int
        get() = serverSocket?.localPort ?: DEFAULT_PORT

    val webDropUrl: String?
        get() {
            val ip = NetworkUtils.getLocalIpAddress() ?: return null
            val port = actualPort
            return "http://$ip:$port?token=$sessionToken"
        }

    val displayUrl: String?
        get() {
            val ip = NetworkUtils.getLocalIpAddress() ?: return null
            val port = actualPort
            return "http://$ip:$port"
        }

    /**
     * Starts the embedded Web Drop HTTP server.
     */
    suspend fun startServer(
        deviceName: String,
        filesToShare: List<TransferItem>,
        port: Int = DEFAULT_PORT,
        customToken: String? = null,
        onServerReady: () -> Unit = {},
        onFileUploaded: (uploadedFile: File) -> Unit
    ) = withContext(Dispatchers.IO) {
        if (isRunning) stopServer()

        this@WebDropServer.deviceName = deviceName
        this@WebDropServer.sharedFiles = filesToShare
        this@WebDropServer.sessionToken = customToken ?: CryptoManager.generateSessionToken(16)
        this@WebDropServer.executor = java.util.concurrent.Executors.newFixedThreadPool(4) { runnable ->
            Thread(runnable, "WebDrop-Worker").apply { isDaemon = true }
        }

        try {
            serverSocket = bindWithPortFallback(port)
            isRunning = true
            activeDisplayUrl = displayUrl
            stopActiveCallback = { stopServer() }
            onServerReady()
            AstronLog.d(TAG, "WebDrop server listening on port $actualPort")

            while (isRunning) {
                val client = try {
                    serverSocket?.accept() ?: break
                } catch (_: Exception) {
                    break
                }

                // Handle HTTP request with bounded thread pool
                executor?.execute {
                    handleClientRequest(client, onFileUploaded)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "WebDrop server error", e)
        } finally {
            stopServer()
        }
    }

    internal fun bindWithPortFallback(requestedPort: Int): ServerSocket {
        if (requestedPort == 0) {
            return ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(0))
            }
        }
        val maxPort = minOf(requestedPort + MAX_PORT_FALLBACK_OFFSET, 65535)
        var lastError: BindException? = null
        for (candidate in requestedPort..maxPort) {
            val socket = ServerSocket()
            try {
                socket.reuseAddress = true
                socket.bind(InetSocketAddress(candidate))
                return socket
            } catch (e: BindException) {
                lastError = e
                try {
                    socket.close()
                } catch (_: Exception) {
                }
            }
        }
        throw lastError ?: BindException("No available WebDrop port in range $requestedPort..$maxPort")
    }

    fun stopServer() {
        isRunning = false
        if (activeDisplayUrl != null) {
            activeDisplayUrl = null
            stopActiveCallback = null
        }
        try {
            executor?.shutdownNow()
        } catch (_: Exception) {}
        executor = null
        try {
            serverSocket?.close()
        } catch (_: Exception) {}
        serverSocket = null
    }

    private fun readLineRaw(inStream: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = inStream.read()
            if (b == -1) {
                return if (sb.isEmpty()) null else sb.toString()
            }
            if (b == '\n'.code) {
                if (sb.isNotEmpty() && sb.last() == '\r') {
                    sb.setLength(sb.length - 1)
                }
                return sb.toString()
            }
            sb.append(b.toChar())
            if (sb.length > 4096) break
        }
        return sb.toString()
    }

    private fun handleClientRequest(client: Socket, onFileUploaded: (File) -> Unit) {
        try {
            client.soTimeout = 5_000
            val inStream = BufferedInputStream(client.getInputStream())
            val outStream = BufferedOutputStream(client.getOutputStream())

            val requestLine = readLineRaw(inStream) ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) return

            val method = parts[0].uppercase()
            val rawPath = parts[1]
            val path = URLDecoder.decode(rawPath.substringBefore('?'), "UTF-8")

            // Read HTTP headers (bounded to prevent header flooding)
            val headers = mutableMapOf<String, String>()
            var headerCount = 0
            while (true) {
                val line = readLineRaw(inStream)
                if (line.isNullOrBlank()) break
                headerCount++
                if (headerCount > 100) break
                val separator = line.indexOf(':')
                if (separator > 0) {
                    val key = line.substring(0, separator).trim().lowercase()
                    val value = line.substring(separator + 1).trim()
                    headers[key] = value
                }
            }

            val requestOrigin = headers["origin"]
            if (method == "OPTIONS") {
                send204NoContent(outStream, requestOrigin)
                return
            }

            // Session token verification (exempt public assets)
            if (sessionToken.isNotBlank() && path != "/favicon.ico" && path != "/logo.png") {
                val queryToken = if (rawPath.contains("token=")) {
                    rawPath.substringAfter("token=").substringBefore('&')
                } else ""
                val headerToken = headers["x-session-token"] ?: ""
                val cookieToken = headers["cookie"]?.split(';')
                    ?.find { it.trim().startsWith("astron_token=") }
                    ?.substringAfter('=')?.trim() ?: ""
                val providedToken = when {
                    queryToken.isNotBlank() -> queryToken
                    headerToken.isNotBlank() -> headerToken
                    cookieToken.isNotBlank() -> cookieToken
                    else -> ""
                }
                if (!CryptoManager.constantTimeEquals(providedToken, sessionToken)) {
                    send403(outStream, "Invalid or missing session token", requestOrigin)
                    return
                }
            }

            if (method == "GET") {
                when {
                    path == "/" -> serveWebClientHtml(outStream, requestOrigin)
                    path == "/logo.png" || path == "/favicon.ico" -> serveLogo(outStream, requestOrigin)
                    path == "/api/status" || path == "/api/info" -> {
                        val json = jsonSerializer.encodeToString(
                            WebDropStatusPayload(
                                deviceName = deviceName,
                                filesCount = sharedFiles.size
                            )
                        )
                        send200Json(outStream, json, requestOrigin)
                    }
                    path.startsWith("/download/") -> {
                        val fileId = path.removePrefix("/download/")
                        val item = sharedFiles.find { it.id == fileId }
                        if (item != null) {
                            try { client.soTimeout = 60_000 } catch (_: Exception) {}
                            serveFileDownload(item, outStream, requestOrigin)
                        } else {
                            send404(outStream, requestOrigin)
                        }
                    }
                    else -> send404(outStream, requestOrigin)
                }
            } else if (method == "POST" && (path == "/upload" || path == "/api/upload")) {
                try { client.soTimeout = 60_000 } catch (_: Exception) {}
                val contentLength = headers["content-length"]?.toLongOrNull() ?: 0L
                if (contentLength <= 0L) {
                    send400(outStream, "Missing or invalid Content-Length header", requestOrigin)
                    return
                }
                if (contentLength > MAX_UPLOAD_BYTES) {
                    send413(outStream, "File exceeds 10 GB limit", requestOrigin)
                    return
                }

                val isEncrypted = headers["x-encrypted"]?.lowercase() == "aes-256-gcm"
                val rawHeaderFileName = headers["x-filename"]
                if (rawHeaderFileName != null && rawHeaderFileName.length > 500) {
                    send400(outStream, "Filename too long", requestOrigin)
                    return
                }
                val multipartBoundary = if (!isEncrypted) {
                    extractMultipartBoundary(headers["content-type"])
                } else {
                    null
                }

                if (headers["expect"]?.equals("100-continue", ignoreCase = true) == true) {
                    outStream.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray(Charsets.UTF_8))
                    outStream.flush()
                }

                val stagingDir = storageManager.getAstronDownloadDirectory()
                stagingDir.mkdirs()

                val targetFile: File
                if (isEncrypted) {
                    val rawFileName = rawHeaderFileName ?: "upload_${System.currentTimeMillis()}"
                    val fileName = CryptoManager.sanitizeFilename(
                        try { URLDecoder.decode(rawFileName, "UTF-8") } catch (_: Exception) { rawFileName }
                    )
                    targetFile = storageManager.createDestinationFile(fileName)
                    targetFile.parentFile?.mkdirs()

                    if (contentLength > 50 * 1024 * 1024L) {
                        send413(outStream, "Encrypted upload exceeds browser memory safe limit of 50 MB", requestOrigin)
                        return
                    }
                    if (contentLength < 28L) { // 12-byte IV + 16-byte GCM tag minimum
                        send400(outStream, "Payload too small for encrypted stream", requestOrigin)
                        return
                    }
                    val tempEncFile = File.createTempFile("wb_enc_", ".astron_tmp", targetFile.parentFile)
                    val tempDecFile = File.createTempFile("wb_dec_", ".astron_tmp", targetFile.parentFile)
                    try {
                        tempEncFile.outputStream().use { fos ->
                            val buffer = ByteArray(64 * 1024)
                            var bytesRemaining = contentLength
                            while (bytesRemaining > 0) {
                                val toRead = minOf(buffer.size.toLong(), bytesRemaining).toInt()
                                val read = inStream.read(buffer, 0, toRead)
                                if (read == -1) break
                                fos.write(buffer, 0, read)
                                bytesRemaining -= read
                            }
                            if (bytesRemaining > 0) {
                                send400(outStream, "Premature end of upload stream", requestOrigin)
                                return
                            }
                        }

                        // Stream decrypt from tempEncFile to tempDecFile using AES-GCM
                        val secretKey = CryptoManager.deriveKeyFromToken(sessionToken)
                        tempEncFile.inputStream().use { fis ->
                            val iv = ByteArray(12)
                            var ivRead = 0
                            while (ivRead < 12) {
                                val r = fis.read(iv, ivRead, 12 - ivRead)
                                if (r == -1) break
                                ivRead += r
                            }
                            if (ivRead < 12) {
                                send400(outStream, "Failed reading IV", requestOrigin)
                                return
                            }

                            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                            cipher.init(
                                Cipher.DECRYPT_MODE,
                                secretKey,
                                GCMParameterSpec(128, iv)
                            )

                            tempDecFile.outputStream().use { fos ->
                                val encBuffer = ByteArray(64 * 1024)
                                var r: Int
                                while (fis.read(encBuffer).also { r = it } != -1) {
                                    val out = cipher.update(encBuffer, 0, r)
                                    if (out != null && out.isNotEmpty()) {
                                        fos.write(out)
                                    }
                                }
                                val finalBlock = cipher.doFinal()
                                if (finalBlock != null && finalBlock.isNotEmpty()) {
                                    fos.write(finalBlock)
                                }
                                fos.flush()
                            }
                        }

                        storageManager.commitStagingFile(tempDecFile, targetFile)
                    } catch (t: Throwable) {
                        tempDecFile.delete()
                        send400(outStream, "Failed to decrypt upload payload: invalid key or corrupted stream", requestOrigin)
                        return
                    } finally {
                        tempEncFile.delete()
                        tempDecFile.delete()
                    }
                } else if (multipartBoundary != null) {
                    val tempUploadFile = File.createTempFile("wb_mp_", ".astron_tmp", stagingDir)
                    try {
                        val mpResult = tempUploadFile.outputStream().use { fos ->
                            extractMultipartFilePayload(
                                inStream = inStream,
                                contentLength = contentLength,
                                boundary = multipartBoundary,
                                out = fos
                            )
                        }
                        if (!mpResult.success) {
                            send400(outStream, mpResult.errorMessage ?: "Invalid multipart upload stream", requestOrigin)
                            return
                        }
                        val resolvedRawName = rawHeaderFileName
                            ?: mpResult.fileName
                            ?: "upload_${System.currentTimeMillis()}"
                        if (resolvedRawName.length > 500) {
                            send400(outStream, "Filename too long", requestOrigin)
                            return
                        }
                        val fileName = CryptoManager.sanitizeFilename(
                            try { URLDecoder.decode(resolvedRawName, "UTF-8") } catch (_: Exception) { resolvedRawName }
                        )
                        targetFile = storageManager.createDestinationFile(fileName)
                        targetFile.parentFile?.mkdirs()
                        storageManager.commitStagingFile(tempUploadFile, targetFile)
                    } finally {
                        tempUploadFile.delete()
                    }
                } else {
                    val rawFileName = rawHeaderFileName ?: "upload_${System.currentTimeMillis()}"
                    val fileName = CryptoManager.sanitizeFilename(
                        try { URLDecoder.decode(rawFileName, "UTF-8") } catch (_: Exception) { rawFileName }
                    )
                    targetFile = storageManager.createDestinationFile(fileName)
                    targetFile.parentFile?.mkdirs()

                    val tempUploadFile = File.createTempFile("wb_plain_", ".astron_tmp", targetFile.parentFile)
                    try {
                        tempUploadFile.outputStream().use { fos ->
                            val buffer = ByteArray(64 * 1024)
                            var bytesRemaining = contentLength
                            while (bytesRemaining > 0) {
                                val toRead = minOf(buffer.size.toLong(), bytesRemaining).toInt()
                                val read = inStream.read(buffer, 0, toRead)
                                if (read == -1) break
                                fos.write(buffer, 0, read)
                                bytesRemaining -= read
                            }
                            fos.flush()
                            if (bytesRemaining > 0) {
                                send400(outStream, "Premature end of upload stream", requestOrigin)
                                return
                            }
                        }
                        storageManager.commitStagingFile(tempUploadFile, targetFile)
                    } finally {
                        tempUploadFile.delete()
                    }
                }

                onFileUploaded(targetFile)
                val ackJson = jsonSerializer.encodeToString(WebDropUploadAck(status = "ok", file = targetFile.name))
                send200Json(outStream, ackJson, requestOrigin)
            } else {
                send404(outStream, requestOrigin)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error handling WebDrop HTTP request", e)
        } finally {
            try { client.close() } catch (_: Exception) {}
        }
    }

    internal data class MultipartUploadResult(
        val fileName: String?,
        val success: Boolean,
        val errorMessage: String? = null
    )

    internal fun extractMultipartBoundary(contentType: String?): String? {
        if (contentType.isNullOrBlank()) return null
        val lower = contentType.lowercase()
        if (!lower.startsWith("multipart/form-data")) return null
        val parts = contentType.split(';')
        for (part in parts) {
            val trimmed = part.trim()
            if (trimmed.lowercase().startsWith("boundary=")) {
                val raw = trimmed.substringAfter('=').trim().trim('"')
                if (raw.isNotEmpty() && raw.length <= 200) return raw
            }
        }
        return null
    }

    private fun extractMultipartFilename(partHeaders: String): String? {
        for (line in partHeaders.split("\r\n")) {
            if (!line.lowercase().startsWith("content-disposition:")) continue
            val quotedMatch = Regex("""filename\s*=\s*"([^"\r\n]*)"""", RegexOption.IGNORE_CASE).find(line)
            if (quotedMatch != null) {
                val name = quotedMatch.groupValues[1].trim()
                if (name.isNotEmpty()) return name
            }
            val unquotedMatch = Regex("""filename\s*=\s*([^;\r\n]+)""", RegexOption.IGNORE_CASE).find(line)
            if (unquotedMatch != null) {
                val name = unquotedMatch.groupValues[1].trim().trim('"')
                if (name.isNotEmpty()) return name
            }
        }
        return null
    }

    private fun indexOfBytes(haystack: ByteArray, length: Int, needle: ByteArray, startAt: Int = 0): Int {
        if (needle.isEmpty() || length < needle.size || startAt < 0) return -1
        val limit = length - needle.size
        val first = needle[0]
        var i = startAt
        while (i <= limit) {
            if (haystack[i] == first) {
                var matched = true
                for (j in 1 until needle.size) {
                    if (haystack[i + j] != needle[j]) {
                        matched = false
                        break
                    }
                }
                if (matched) return i
            }
            i++
        }
        return -1
    }

    private fun extractMultipartFilePayload(
        inStream: java.io.InputStream,
        contentLength: Long,
        boundary: String,
        out: OutputStream
    ): MultipartUploadResult {
        val boundaryLine = "--$boundary".toByteArray(Charsets.US_ASCII)
        val closingMarker = "\r\n--$boundary".toByteArray(Charsets.US_ASCII)
        val crlfcrlf = "\r\n\r\n".toByteArray(Charsets.US_ASCII)
        val window = ByteArray(64 * 1024 + closingMarker.size + 64)
        var winLen = 0
        var streamRemaining = contentLength

        fun fillWindow(minNeeded: Int = 1) {
            while (winLen < minNeeded && streamRemaining > 0 && winLen < window.size) {
                val toRead = minOf((window.size - winLen).toLong(), streamRemaining).toInt()
                val n = inStream.read(window, winLen, toRead)
                if (n <= 0) break
                winLen += n
                streamRemaining -= n
            }
        }

        fun consumePrefix(count: Int) {
            if (count <= 0) return
            if (count >= winLen) {
                winLen = 0
            } else {
                System.arraycopy(window, count, window, 0, winLen - count)
                winLen -= count
            }
        }

        fun drainStreamRemainder() {
            val sink = ByteArray(16 * 1024)
            while (streamRemaining > 0) {
                val toRead = minOf(sink.size.toLong(), streamRemaining).toInt()
                val n = inStream.read(sink, 0, toRead)
                if (n <= 0) break
                streamRemaining -= n
            }
        }

        // Align to opening "--<boundary>"
        fillWindow(boundaryLine.size + 4)
        val firstBoundaryIdx = indexOfBytes(window, winLen, boundaryLine)
        if (firstBoundaryIdx < 0) {
            drainStreamRemainder()
            return MultipartUploadResult(null, false, "Missing multipart boundary")
        }
        consumePrefix(firstBoundaryIdx + boundaryLine.size)

        repeat(20) {
            fillWindow(4)
            // Closing "--" indicates end of multipart body with no file part found
            if (winLen >= 2 && window[0] == '-'.code.toByte() && window[1] == '-'.code.toByte()) {
                drainStreamRemainder()
                return MultipartUploadResult(null, false, "No file part in multipart upload")
            }
            if (winLen >= 2 && window[0] == '\r'.code.toByte() && window[1] == '\n'.code.toByte()) {
                consumePrefix(2)
            }

            // Read headers for this part (up to 16 KB)
            var headerEnd = -1
            while (headerEnd < 0) {
                headerEnd = indexOfBytes(window, winLen, crlfcrlf)
                if (headerEnd >= 0) break
                if (winLen >= 16 * 1024 || streamRemaining <= 0) {
                    drainStreamRemainder()
                    return MultipartUploadResult(null, false, "Malformed multipart part headers")
                }
                val prevLen = winLen
                fillWindow(minOf(window.size, winLen + 4096))
                if (winLen == prevLen) break
            }
            if (headerEnd < 0) {
                drainStreamRemainder()
                return MultipartUploadResult(null, false, "Truncated multipart part headers")
            }

            val partHeaders = String(window, 0, headerEnd, Charsets.UTF_8)
            consumePrefix(headerEnd + 4)
            val partFilename = extractMultipartFilename(partHeaders)

            if (partFilename != null) {
                while (true) {
                    val markerIdx = indexOfBytes(window, winLen, closingMarker)
                    if (markerIdx >= 0) {
                        if (markerIdx > 0) {
                            out.write(window, 0, markerIdx)
                        }
                        out.flush()
                        drainStreamRemainder()
                        return MultipartUploadResult(partFilename, true)
                    }
                    if (streamRemaining <= 0) {
                        drainStreamRemainder()
                        return MultipartUploadResult(partFilename, false, "Premature end of multipart upload stream")
                    }
                    val keepTail = minOf(winLen, closingMarker.size - 1)
                    val flushCount = winLen - keepTail
                    if (flushCount > 0) {
                        out.write(window, 0, flushCount)
                        consumePrefix(flushCount)
                    }
                    val prevLen = winLen
                    fillWindow(window.size)
                    if (winLen == prevLen) {
                        drainStreamRemainder()
                        return MultipartUploadResult(partFilename, false, "Premature EOF during multipart upload")
                    }
                }
            } else {
                // Non-file form field: advance cleanly to closingMarker
                while (true) {
                    val markerIdx = indexOfBytes(window, winLen, closingMarker)
                    if (markerIdx >= 0) {
                        consumePrefix(markerIdx + closingMarker.size)
                        break
                    }
                    if (streamRemaining <= 0) {
                        drainStreamRemainder()
                        return MultipartUploadResult(null, false, "Premature end of multipart upload stream")
                    }
                    val keepTail = minOf(winLen, closingMarker.size - 1)
                    val discardCount = winLen - keepTail
                    if (discardCount > 0) consumePrefix(discardCount)
                    val prevLen = winLen
                    fillWindow(window.size)
                    if (winLen == prevLen) {
                        drainStreamRemainder()
                        return MultipartUploadResult(null, false, "Malformed multipart field")
                    }
                }
            }
        }
        drainStreamRemainder()
        return MultipartUploadResult(null, false, "Too many multipart parts")
    }

    private fun isAllowedOrigin(origin: String?): Boolean {
        if (origin.isNullOrBlank()) return false
        return try {
            val uri = java.net.URI(origin)
            val host = uri.host ?: return false
            val scheme = uri.scheme?.lowercase() ?: return false
            if (scheme != "http" && scheme != "https") return false
            val localIp = NetworkUtils.getLocalIpAddress()
            host == "127.0.0.1" || host == "localhost" || (localIp != null && host == localIp)
        } catch (_: Throwable) {
            false
        }
    }

    private fun corsHeaders(origin: String? = null): String {
        val securityHeaders = "Vary: Origin\r\n" +
            "X-Content-Type-Options: nosniff\r\n" +
            "X-Frame-Options: SAMEORIGIN\r\n" +
            "Cache-Control: no-store\r\n"
        return if (isAllowedOrigin(origin)) {
            "Access-Control-Allow-Origin: $origin\r\n" +
            "Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n" +
            "Access-Control-Allow-Headers: X-Filename, Content-Type, Content-Length, X-Session-Token, X-Encrypted\r\n" +
            securityHeaders
        } else {
            securityHeaders
        }
    }

    private fun serveWebClientHtml(out: OutputStream, origin: String? = null) {
        val safeDeviceName = htmlEscape(deviceName)
        val encodedTokenJson = jsonSerializer.encodeToString(sessionToken)
        val encodedDeviceNameJson = jsonSerializer.encodeToString(deviceName)
        val fileCards = sharedFiles.joinToString("\n") { file ->
            val safeFileName = htmlEscape(file.name)
            val safeMime = htmlEscape(file.mimeType)
            """
            <div class="card">
                <div class="file-info">
                    <div class="file-name">$safeFileName</div>
                    <div class="file-meta">${NetworkUtils.formatBytes(file.size)} • $safeMime</div>
                </div>
                <div style="display:flex;gap:8px;align-items:center;">
                    <a href="/download/${file.id}?token=$sessionToken" class="btn-download" download="$safeFileName">Download</a>
                </div>
            </div>
            """.trimIndent()
        }

        val html = """
        <!DOCTYPE html>
        <html lang="en">
        <head>
            <meta charset="UTF-8">
            <meta name="viewport" content="width=device-width, initial-scale=1.0">
            <title>Astron Web Drop — $safeDeviceName</title>
            <link rel="icon" type="image/png" href="/logo.png">
            <style>
                :root {
                    --bg-dark: #070A12;
                    --surface: #0E1424;
                    --surface-hover: #162038;
                    --cyan: #00E5FF;
                    --blue: #3B82F6;
                    --violet: #8B5CF6;
                    --text: #F1F5F9;
                    --text-muted: #94A3B8;
                    --border: rgba(0, 229, 255, 0.18);
                    --success: #10B981;
                }
                * { box-sizing: border-box; margin: 0; padding: 0; font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif; }
                body { background: var(--bg-dark); color: var(--text); padding: 24px 16px; min-height: 100vh; display: flex; flex-direction: column; align-items: center; position: relative; overflow-x: hidden; }
                #spaceCanvas { position: fixed; top: 0; left: 0; width: 100vw; height: 100vh; pointer-events: none; z-index: 0; }
                .container { width: 100%; max-width: 680px; position: relative; z-index: 1; }
                header { text-align: center; margin-bottom: 28px; }
                .brand-logo-wrap { display: inline-flex; align-items: center; justify-content: center; margin-bottom: 12px; }
                .brand-logo { width: 76px; height: 76px; object-fit: contain; filter: drop-shadow(0 0 25px rgba(0,229,255,0.7)); }
                h1 { font-size: 26px; font-weight: 800; letter-spacing: -0.5px; background: linear-gradient(135deg, #FFF, var(--cyan)); -webkit-background-clip: text; -webkit-text-fill-color: transparent; }
                p.sub { color: var(--text-muted); font-size: 14px; margin-top: 6px; }
                .chips-row { display: flex; gap: 8px; justify-content: center; align-items: center; flex-wrap: wrap; margin-top: 10px; }
                .badge { display: inline-flex; align-items: center; gap: 6px; padding: 5px 14px; border-radius: 999px; background: rgba(0,229,255,0.1); border: 1px solid var(--border); color: var(--cyan); font-size: 12px; font-weight: 600; }
                .badge-e2ee { background: rgba(16,185,129,0.12); border-color: rgba(16,185,129,0.3); color: var(--success); }
                .section-title { font-size: 13px; font-weight: 700; text-transform: uppercase; letter-spacing: 1.2px; color: var(--cyan); margin: 24px 0 12px 0; }
                .card { background: rgba(14,20,36,0.85); backdrop-filter: blur(12px); border: 1px solid var(--border); border-radius: 16px; padding: 16px 20px; display: flex; align-items: center; justify-content: space-between; margin-bottom: 12px; transition: all 0.2s ease; }
                .card:hover { border-color: rgba(0,229,255,0.45); transform: translateY(-2px); box-shadow: 0 8px 24px rgba(0,229,255,0.12); }
                .file-info { flex: 1; min-width: 0; padding-right: 16px; }
                .file-name { font-weight: 600; font-size: 15px; word-break: break-all; }
                .file-meta { color: var(--text-muted); font-size: 13px; margin-top: 4px; }
                .btn-download { background: linear-gradient(135deg, var(--cyan), var(--blue)); color: #070A12; text-decoration: none; padding: 10px 18px; border-radius: 12px; font-weight: 700; font-size: 13px; white-space: nowrap; transition: opacity 0.15s ease; border: none; cursor: pointer; }
                .btn-download:hover { opacity: 0.9; }
                .upload-box { background: rgba(14,20,36,0.85); backdrop-filter: blur(12px); border: 2px dashed var(--border); border-radius: 20px; padding: 36px 20px; text-align: center; cursor: pointer; transition: all 0.2s ease; margin-top: 12px; }
                .upload-box:hover { border-color: var(--cyan); background: var(--surface-hover); }
                .upload-icon { font-size: 40px; margin-bottom: 8px; color: var(--cyan); }
                .upload-text { font-size: 16px; font-weight: 700; }
                .upload-sub { color: var(--text-muted); font-size: 13px; margin-top: 6px; }
                .security-toggle-wrap { display: flex; align-items: center; justify-content: space-between; padding: 12px 18px; background: rgba(14,20,36,0.6); border: 1px solid var(--border); border-radius: 12px; margin-top: 14px; font-size: 13px; }
                #fileInput { display: none; }
                .progress-bar { width: 100%; height: 8px; background: rgba(255,255,255,0.1); border-radius: 4px; overflow: hidden; margin-top: 16px; display: none; }
                .progress-fill { width: 0%; height: 100%; background: linear-gradient(90deg, var(--cyan), var(--blue)); transition: width 0.1s linear; }
                .telemetry-row { display: flex; justify-content: space-between; font-size: 12px; color: var(--text-muted); margin-top: 8px; display: none; }
            </style>
        </head>
        <body>
            <canvas id="spaceCanvas"></canvas>
            <div class="container">
                <header>
                    <div class="brand-logo-wrap">
                        <img src="/logo.png" alt="Astron Logo" class="brand-logo" />
                    </div>
                    <h1>Astron Web Drop</h1>
                    <p class="sub">Connected to <strong>$safeDeviceName</strong></p>
                    <div class="chips-row">
                        <div class="badge">🪐 Direct P2P Session</div>
                        <div class="badge" id="securityBadge">🛡️ Token-Authenticated LAN Stream</div>
                    </div>
                </header>

                <div class="section-title">Files Shared by Sender</div>
                ${if (sharedFiles.isEmpty()) "<p style='color:var(--text-muted);font-size:14px;background:rgba(14,20,36,0.6);padding:18px;border-radius:14px;border:1px solid var(--border);'>No files queued for download right now. You can send files to the phone below.</p>" else fileCards}

                <div class="section-title">Send Files to Phone</div>
                <div class="upload-box" id="uploadBox" onclick="document.getElementById('fileInput').click()">
                    <div class="upload-icon">↑</div>
                    <div class="upload-text">Click or drag files here to send</div>
                    <div class="upload-sub" id="uploadSub">Files will be sent &amp; saved to $safeDeviceName</div>
                    <input type="file" id="fileInput" multiple onchange="handleFiles(this.files)">
                    <div class="progress-bar" id="progressBar"><div class="progress-fill" id="progressFill"></div></div>
                    <div class="telemetry-row" id="telemetryRow">
                        <span id="telemetrySpeed">0 MB/s</span>
                        <span id="telemetryPercent">0%</span>
                    </div>
                </div>

                <div class="security-toggle-wrap">
                    <span id="securityToggleLabel">🔒 Client-Side AES-256-GCM Pre-Encryption (&lt; 50 MB)</span>
                    <input type="checkbox" id="e2eeCheckbox" checked style="accent-color:var(--cyan);width:18px;height:18px;cursor:pointer;">
                </div>
            </div>

            <script>
                // 1. Procedural Cosmic Twinkling Stars Canvas
                (function() {
                    const canvas = document.getElementById('spaceCanvas');
                    if (!canvas) return;
                    const ctx = canvas.getContext('2d');
                    let stars = [];
                    function resize() {
                        canvas.width = window.innerWidth;
                        canvas.height = window.innerHeight;
                        initStars();
                    }
                    function initStars() {
                        stars = [];
                        const count = Math.floor((canvas.width * canvas.height) / 8000);
                        const colors = ['rgba(0,229,255,', 'rgba(59,130,246,', 'rgba(139,92,246,', 'rgba(255,255,255,'];
                        for (let i = 0; i < count; i++) {
                            stars.push({
                                x: Math.random() * canvas.width,
                                y: Math.random() * canvas.height,
                                r: Math.random() * 1.5 + 0.6,
                                color: colors[Math.floor(Math.random() * colors.length)],
                                alpha: Math.random() * 0.8 + 0.2,
                                speed: Math.random() * 0.02 + 0.008
                            });
                        }
                    }
                    function render() {
                        ctx.clearRect(0, 0, canvas.width, canvas.height);
                        for (let s of stars) {
                            s.alpha += s.speed;
                            if (s.alpha > 1 || s.alpha < 0.2) s.speed = -s.speed;
                            ctx.fillStyle = s.color + Math.max(0.1, Math.min(1, s.alpha)) + ')';
                            ctx.beginPath();
                            ctx.arc(s.x, s.y, s.r, 0, Math.PI * 2);
                            ctx.fill();
                        }
                        requestAnimationFrame(render);
                    }
                    window.addEventListener('resize', resize);
                    resize();
                    requestAnimationFrame(render);
                })();

                // 2. Client-Side Web Cryptography / SubtleCrypto Capability Check
                const sessionToken = $encodedTokenJson;
                const targetDeviceName = $encodedDeviceNameJson;
                const webCryptoSupported = Boolean(window.crypto && window.crypto.subtle);
                (function initSecurityBadge() {
                    const badge = document.getElementById('securityBadge');
                    const checkbox = document.getElementById('e2eeCheckbox');
                    const toggleLabel = document.getElementById('securityToggleLabel');
                    const uploadSub = document.getElementById('uploadSub');
                    if (webCryptoSupported) {
                        if (badge) {
                            badge.classList.add('badge-e2ee');
                            badge.textContent = '🔐 Client AES-GCM Ready (< 50 MB)';
                        }
                        if (uploadSub) {
                            uploadSub.textContent = 'Files < 50 MB use AES-256-GCM pre-encryption; larger files stream over LAN to ' + targetDeviceName;
                        }
                    } else {
                        if (badge) {
                            badge.textContent = '🛡️ Token-Gated LAN Stream (Browser Crypto requires HTTPS)';
                        }
                        if (checkbox) {
                            checkbox.checked = false;
                            checkbox.disabled = true;
                        }
                        if (toggleLabel) {
                            toggleLabel.textContent = 'ℹ️ Client Pre-Encryption unavailable over plain HTTP LAN';
                        }
                        if (uploadSub) {
                            uploadSub.textContent = 'Files stream over token-authenticated local Wi-Fi to ' + targetDeviceName;
                        }
                    }
                })();
                try {
                    document.cookie = "astron_token=" + encodeURIComponent(sessionToken) + "; path=/; max-age=86400";
                    sessionStorage.setItem('astron_token', sessionToken);
                } catch (_) {}
                async function deriveAesKey(token) {
                    const enc = new TextEncoder();
                    const keyMaterial = await window.crypto.subtle.importKey(
                        'raw',
                        enc.encode(token),
                        { name: 'HKDF' },
                        false,
                        ['deriveKey']
                    );
                    return await window.crypto.subtle.deriveKey(
                        {
                            name: 'HKDF',
                            hash: 'SHA-256',
                            salt: enc.encode('Astron-Wire-Salt-v1'),
                            info: enc.encode('Astron-v1-Transport')
                        },
                        keyMaterial,
                        { name: 'AES-GCM', length: 256 },
                        false,
                        ['encrypt', 'decrypt']
                    );
                }

                // 3. Drag and Drop & Upload Management
                const uploadBox = document.getElementById('uploadBox');
                if (uploadBox) {
                    ['dragenter', 'dragover'].forEach(name => {
                        uploadBox.addEventListener(name, (e) => {
                            e.preventDefault();
                            e.stopPropagation();
                            uploadBox.style.borderColor = 'var(--cyan)';
                            uploadBox.style.background = 'var(--surface-hover)';
                        }, false);
                    });
                    ['dragleave', 'drop'].forEach(name => {
                        uploadBox.addEventListener(name, (e) => {
                            e.preventDefault();
                            e.stopPropagation();
                            uploadBox.style.borderColor = 'var(--border)';
                            uploadBox.style.background = 'rgba(14,20,36,0.85)';
                        }, false);
                    });
                    uploadBox.addEventListener('drop', (e) => {
                        const dt = e.dataTransfer;
                        if (dt && dt.files && dt.files.length > 0) {
                            handleFiles(dt.files);
                        }
                    }, false);
                }

                async function handleFiles(files) {
                    if (!files || files.length === 0) return;
                    const bar = document.getElementById('progressBar');
                    const fill = document.getElementById('progressFill');
                    const telemetryRow = document.getElementById('telemetryRow');
                    const telemetrySpeed = document.getElementById('telemetrySpeed');
                    const telemetryPercent = document.getElementById('telemetryPercent');
                    const e2eeEnabled = document.getElementById('e2eeCheckbox')?.checked ?? true;

                    bar.style.display = 'block';
                    telemetryRow.style.display = 'flex';

                    let totalBytes = 0;
                    Array.from(files).forEach(f => totalBytes += f.size);
                    const fileLoaded = new Array(files.length).fill(0);

                    let audioCtx = null;
                    function playWebChime(frequency, durationMs, type = 'sine') {
                        try {
                            if (!audioCtx) audioCtx = new (window.AudioContext || window.webkitAudioContext)();
                            if (audioCtx.state === 'suspended') audioCtx.resume();
                            const osc = audioCtx.createOscillator();
                            const gain = audioCtx.createGain();
                            osc.type = type;
                            osc.frequency.setValueAtTime(frequency, audioCtx.currentTime);
                            gain.gain.setValueAtTime(0.12, audioCtx.currentTime);
                            gain.gain.exponentialRampToValueAtTime(0.0001, audioCtx.currentTime + (durationMs / 1000));
                            osc.connect(gain);
                            gain.connect(audioCtx.destination);
                            osc.start();
                            osc.stop(audioCtx.currentTime + (durationMs / 1000));
                        } catch (_) {}
                    }
                    function playSuccessChord() {
                        playWebChime(523.25, 180, 'sine');
                        setTimeout(() => playWebChime(659.25, 200, 'sine'), 80);
                        setTimeout(() => playWebChime(783.99, 360, 'sine'), 160);
                    }

                    playWebChime(440, 100, 'sine');
                    let startTime = Date.now();
                    let uploaded = 0;

                    try {
                        for (let i = 0; i < files.length; i++) {
                        const file = files[i];
                        let payload = file;
                        let isEncrypted = false;

                        if (e2eeEnabled && webCryptoSupported && file.size < 50 * 1024 * 1024) {
                            try {
                                const key = await deriveAesKey(sessionToken);
                                const iv = window.crypto.getRandomValues(new Uint8Array(12));
                                const fileData = await file.arrayBuffer();
                                const cipherBuffer = await window.crypto.subtle.encrypt(
                                    { name: 'AES-GCM', iv: iv, tagLength: 128 },
                                    key,
                                    fileData
                                );
                                const combined = new Uint8Array(iv.length + cipherBuffer.byteLength);
                                combined.set(iv, 0);
                                combined.set(new Uint8Array(cipherBuffer), iv.length);
                                payload = new Blob([combined]);
                                isEncrypted = true;
                            } catch (e) {
                                console.warn('Pre-encryption failed; streaming via token-authenticated LAN channel', e);
                            }
                        } else if (e2eeEnabled && webCryptoSupported && file.size >= 50 * 1024 * 1024) {
                            console.info('File >= 50 MB: streaming directly via token-authenticated LAN channel');
                        }

                        await new Promise((resolve, reject) => {
                            const xhr = new XMLHttpRequest();
                            xhr.open('POST', '/upload?token=' + encodeURIComponent(sessionToken), true);
                            xhr.setRequestHeader('X-Filename', encodeURIComponent(file.name));
                            xhr.setRequestHeader('X-Session-Token', sessionToken);
                            if (isEncrypted) {
                                xhr.setRequestHeader('X-Encrypted', 'aes-256-gcm');
                            }
                            xhr.upload.onprogress = (e) => {
                                if (e.lengthComputable && totalBytes > 0) {
                                    fileLoaded[i] = e.loaded;
                                    const currentTotal = fileLoaded.reduce((a, b) => a + b, 0);
                                    const percent = Math.min(100, Math.round((currentTotal / totalBytes) * 100));
                                    fill.style.width = percent + '%';
                                    telemetryPercent.textContent = percent + '%';

                                    const elapsed = (Date.now() - startTime) / 1000;
                                    if (elapsed > 0.5) {
                                        const mbps = (currentTotal / (1024 * 1024)) / elapsed;
                                        telemetrySpeed.textContent = mbps.toFixed(1) + ' MB/s';
                                    }
                                }
                            };
                            xhr.onload = () => {
                                if (xhr.status >= 200 && xhr.status < 300) {
                                    uploaded++;
                                    playWebChime(659.25, 80, 'sine');
                                    resolve();
                                } else {
                                    reject(new Error('HTTP ' + xhr.status + (xhr.responseText ? ': ' + xhr.responseText : '')));
                                }
                            };
                            xhr.onerror = () => reject(new Error('Network upload failed'));
                            xhr.onabort = () => reject(new Error('Upload aborted'));
                            xhr.send(payload);
                        });
                    }

                    fill.style.width = '100%';
                    telemetryPercent.textContent = '100% (Completed)';
                    playSuccessChord();

                    setTimeout(() => {
                        bar.style.display = 'none';
                        telemetryRow.style.display = 'none';
                        fill.style.width = '0%';
                        const toast = document.createElement('div');
                        toast.textContent = '⚡ ' + files.length + ' file(s) delivered to ' + targetDeviceName + '!';
                        toast.style.cssText = 'position:fixed;bottom:24px;left:50%;transform:translateX(-50%);background:#00E5FF;color:#070A12;padding:12px 24px;border-radius:999px;font-weight:700;font-size:14px;box-shadow:0 8px 30px rgba(0,229,255,0.4);z-index:9999;transition:all 0.3s ease;';
                        document.body.appendChild(toast);
                        setTimeout(() => { toast.style.opacity = '0'; setTimeout(() => toast.remove(), 400); }, 3500);
                    }, 400);
                    } catch (err) {
                        telemetryPercent.textContent = 'Upload failed';
                        fill.style.width = '0%';
                        setTimeout(() => {
                            bar.style.display = 'none';
                            telemetryRow.style.display = 'none';
                        }, 1500);
                        const toast = document.createElement('div');
                        toast.textContent = '⚠️ ' + (err && err.message ? err.message : 'Upload failed');
                        toast.style.cssText = 'position:fixed;bottom:24px;left:50%;transform:translateX(-50%);background:#FF4D6D;color:#FFFFFF;padding:12px 24px;border-radius:999px;font-weight:700;font-size:14px;box-shadow:0 8px 30px rgba(255,77,109,0.4);z-index:9999;transition:all 0.3s ease;';
                        document.body.appendChild(toast);
                        setTimeout(() => { toast.style.opacity = '0'; setTimeout(() => toast.remove(), 400); }, 4500);
                    }
                }
            </script>
        </body>
        </html>
        """.trimIndent()

        val bytes = html.toByteArray(Charsets.UTF_8)
        val header = "HTTP/1.1 200 OK\r\n" +
                corsHeaders(origin) +
                "Content-Type: text/html; charset=UTF-8\r\n" +
                "Content-Length: ${bytes.size}\r\n" +
                "Connection: close\r\n\r\n"
        out.write(header.toByteArray(Charsets.UTF_8))
        out.write(bytes)
        out.flush()
    }

    private fun serveFileDownload(item: TransferItem, out: OutputStream, origin: String? = null) {
        try {
            val uri = item.uriString.toUri()
            val stream = try {
                storageManager.openInputStreamAtOffset(uri, 0L)
            } catch (t: Throwable) {
                send404(out, origin)
                return
            }
            val safeName = item.name.replace("\"", "_").replace("\r", "").replace("\n", "")
            val header = "HTTP/1.1 200 OK\r\n" +
                    corsHeaders(origin) +
                    "Content-Type: ${item.mimeType}\r\n" +
                    "Content-Length: ${item.size}\r\n" +
                    "Content-Disposition: attachment; filename=\"$safeName\"\r\n" +
                    "Connection: close\r\n\r\n"
            out.write(header.toByteArray(Charsets.UTF_8))

            val buffer = ByteArray(64 * 1024)
            var read: Int
            stream.use { input ->
                while (input.read(buffer).also { read = it } != -1) {
                    out.write(buffer, 0, read)
                }
            }
            out.flush()
        } catch (e: Exception) {
            Log.e(TAG, "Error streaming file download", e)
        }
    }

    private fun send400(out: OutputStream, message: String, origin: String? = null) {
        val body = "400 Bad Request: $message"
        val header = "HTTP/1.1 400 Bad Request\r\n" +
                corsHeaders(origin) +
                "Content-Type: text/plain; charset=UTF-8\r\n" +
                "Content-Length: ${body.toByteArray(Charsets.UTF_8).size}\r\n" +
                "Connection: close\r\n\r\n"
        out.write((header + body).toByteArray(Charsets.UTF_8))
        out.flush()
    }

    private fun send403(out: OutputStream, message: String, origin: String? = null) {
        val safeDevice = htmlEscape(deviceName)
        val htmlBody = """
            <!DOCTYPE html>
            <html lang="en">
            <head>
                <meta charset="UTF-8">
                <meta name="viewport" content="width=device-width, initial-scale=1.0">
                <title>Astron Web Drop — PIN Required</title>
                <link rel="icon" type="image/png" href="/logo.png">
                <style>
                    :root { --bg: #070A12; --card: #0E1424; --cyan: #00E5FF; --text: #F1F5F9; --muted: #94A3B8; --border: rgba(0,229,255,0.25); }
                    * { box-sizing: border-box; margin: 0; padding: 0; font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif; }
                    body { background: var(--bg); color: var(--text); display: flex; align-items: center; justify-content: center; min-height: 100vh; padding: 20px; }
                    .card { background: var(--card); border: 1px solid var(--border); border-radius: 20px; padding: 32px 24px; max-width: 420px; width: 100%; text-align: center; box-shadow: 0 10px 40px rgba(0,0,0,0.6); }
                    .logo { width: 56px; height: 56px; margin: 0 auto 16px; border-radius: 14px; background: rgba(0,229,255,0.1); display: flex; align-items: center; justify-content: center; }
                    h2 { font-size: 20px; font-weight: 700; margin-bottom: 8px; }
                    p { font-size: 13px; color: var(--muted); margin-bottom: 24px; line-height: 1.5; }
                    input { width: 100%; padding: 14px 16px; border-radius: 12px; background: rgba(255,255,255,0.06); border: 1px solid var(--border); color: var(--text); font-size: 16px; font-weight: 600; text-align: center; letter-spacing: 2px; text-transform: uppercase; margin-bottom: 16px; outline: none; }
                    input:focus { border-color: var(--cyan); }
                    button { width: 100%; padding: 14px; border-radius: 12px; border: none; background: linear-gradient(135deg, #00E5FF 0%, #3B82F6 100%); color: #070A12; font-weight: 700; font-size: 15px; cursor: pointer; }
                </style>
            </head>
            <body>
                <div class="card">
                    <div class="logo">
                        <svg width="28" height="28" viewBox="0 0 24 24" fill="none" stroke="#00E5FF" stroke-width="2"><rect x="3" y="11" width="18" height="11" rx="2" ry="2"/><path d="M7 11V7a5 5 0 0 1 10 0v4"/></svg>
                    </div>
                    <h2>Session PIN Required</h2>
                    <p>Enter the session PIN or token displayed on <strong>$safeDevice</strong> to connect to Web Drop.</p>
                    <input id="pinInput" maxlength="64" placeholder="Enter Session PIN" autofocus autocomplete="off" onkeydown="if(event.key==='Enter') unlock();">
                    <button onclick="unlock()">Connect to Web Drop</button>
                    <script>
                        function unlock() {
                            const pin = document.getElementById('pinInput').value.trim();
                            if (!pin) return;
                            document.cookie = "astron_token=" + encodeURIComponent(pin) + "; path=/; max-age=86400";
                            window.location.href = "/?token=" + encodeURIComponent(pin);
                        }
                    </script>
                </div>
            </body>
            </html>
        """.trimIndent()
        val bytes = htmlBody.toByteArray(Charsets.UTF_8)
        val header = "HTTP/1.1 403 Forbidden\r\n" +
                corsHeaders(origin) +
                "Content-Type: text/html; charset=UTF-8\r\n" +
                "Content-Length: ${bytes.size}\r\n" +
                "Connection: close\r\n\r\n"
        out.write(header.toByteArray(Charsets.UTF_8))
        out.write(bytes)
        out.flush()
    }

    private fun send204NoContent(out: OutputStream, origin: String? = null) {
        val header = "HTTP/1.1 204 No Content\r\n" +
                corsHeaders(origin) +
                "Content-Length: 0\r\n" +
                "Connection: close\r\n\r\n"
        out.write(header.toByteArray(Charsets.UTF_8))
        out.flush()
    }

    private fun send413(out: OutputStream, message: String, origin: String? = null) {
        val body = "413 Payload Too Large: $message"
        val header = "HTTP/1.1 413 Payload Too Large\r\n" +
                corsHeaders(origin) +
                "Content-Type: text/plain; charset=UTF-8\r\n" +
                "Content-Length: ${body.toByteArray(Charsets.UTF_8).size}\r\n" +
                "Connection: close\r\n\r\n"
        out.write((header + body).toByteArray(Charsets.UTF_8))
        out.flush()
    }

    private fun send404(out: OutputStream, origin: String? = null) {
        val body = "404 Not Found"
        val header = "HTTP/1.1 404 Not Found\r\n" +
                corsHeaders(origin) +
                "Content-Length: ${body.toByteArray(Charsets.UTF_8).size}\r\n" +
                "Connection: close\r\n\r\n"
        out.write((header + body).toByteArray(Charsets.UTF_8))
        out.flush()
    }

    private fun send200Json(out: OutputStream, json: String, origin: String? = null) {
        val bytes = json.toByteArray(Charsets.UTF_8)
        val header = "HTTP/1.1 200 OK\r\n" +
                corsHeaders(origin) +
                "Content-Type: application/json\r\n" +
                "Content-Length: ${bytes.size}\r\n" +
                "Connection: close\r\n\r\n"
        out.write(header.toByteArray(Charsets.UTF_8))
        out.write(bytes)
        out.flush()
    }

    private fun serveLogo(out: OutputStream, origin: String? = null) {
        try {
            val bytes = runCatching {
                val tv = android.util.TypedValue()
                appContext.resources.getValue(com.astron.app.R.drawable.astron_logo, tv, true)
                val path = tv.string?.toString()
                if (!path.isNullOrBlank()) {
                    appContext.assets.openNonAssetFd(tv.assetCookie, path).createInputStream().use { it.readBytes() }
                } else {
                    null
                }
            }.getOrNull() ?: ByteArrayOutputStream().use { baos ->
                val bmp = android.graphics.BitmapFactory.decodeResource(
                    appContext.resources,
                    com.astron.app.R.drawable.astron_logo
                ) ?: throw IllegalStateException("Logo bitmap unavailable")
                bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, baos)
                bmp.recycle()
                baos.toByteArray()
            }
            val header = "HTTP/1.1 200 OK\r\n" +
                    corsHeaders(origin) +
                    "Content-Type: image/png\r\n" +
                    "Content-Length: ${bytes.size}\r\n" +
                    "Cache-Control: public, max-age=86400\r\n" +
                    "Connection: close\r\n\r\n"
            out.write(header.toByteArray(Charsets.UTF_8))
            out.write(bytes)
            out.flush()
        } catch (_: Throwable) {
            send404(out, origin)
        }
    }
}
