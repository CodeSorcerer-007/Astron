package com.astron.app

import android.content.ContextWrapper
import com.astron.app.core.model.TransferItem
import com.astron.app.core.storage.StorageManager
import com.astron.app.transport.webdrop.WebDropServer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

class WebDropIntegrationTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun testWebDropServerHttpEndpoints() = runBlocking {
        val dummyContext = object : ContextWrapper(null) {
            override fun getSystemService(name: String): Any? = null
            override fun getApplicationContext(): android.content.Context = this
            override fun getPackageName(): String = "com.astron.app"
        }
        val storageManager = StorageManager(dummyContext).apply {
            customDownloadDirectory = tempFolder.newFolder("downloads")
        }
        val server = WebDropServer(dummyContext, storageManager)

        val serverReady = CompletableDeferred<Unit>()

        val serverJob = launch(Dispatchers.IO) {
            server.startServer(
                deviceName = "Astron-Test-Device",
                filesToShare = listOf(
                    TransferItem(
                        id = "test-item-1",
                        name = "sample.pdf",
                        size = 1024,
                        mimeType = "application/pdf",
                        uriString = "file:///sample.pdf"
                    )
                ),
                port = 0,
                onServerReady = { serverReady.complete(Unit) },
                onFileUploaded = {}
            )
        }

        serverReady.await()
        val testPort = server.actualPort

        try {
            withTimeout(10_000) {
                val token = server.currentSessionToken

                // 0. Test unauthorized request without token (Should be 403 Forbidden)
                Socket("127.0.0.1", testPort).use { socket ->
                    val out = OutputStreamWriter(socket.getOutputStream())
                    val reader = BufferedReader(InputStreamReader(socket.getInputStream()))

                    out.write("GET / HTTP/1.1\r\nHost: 127.0.0.1:$testPort\r\n\r\n")
                    out.flush()

                    val statusLine = reader.readLine()
                    assertTrue("Status without token must be 403 Forbidden: $statusLine", statusLine?.contains("403") == true)
                }

                // 1. Test GET / with valid token (Should be 200 OK)
                Socket("127.0.0.1", testPort).use { socket ->
                    val out = OutputStreamWriter(socket.getOutputStream())
                    val reader = BufferedReader(InputStreamReader(socket.getInputStream()))

                    out.write("GET /?token=$token HTTP/1.1\r\nHost: 127.0.0.1:$testPort\r\n\r\n")
                    out.flush()

                    val statusLine = reader.readLine()
                    assertTrue("Status must be 200 OK: $statusLine", statusLine?.contains("200 OK") == true)

                    val responseLines = mutableListOf<String>()
                    var line: String?
                    while (reader.readLine().also { line = it } != null) {
                        responseLines.add(line!!)
                    }
                    val body = responseLines.joinToString("\n")
                    assertTrue("Response must contain device name", body.contains("Astron-Test-Device"))
                    assertFalse("Response must not expose wildcard CORS", body.contains("Access-Control-Allow-Origin: *"))
                    assertTrue("Response must contain sample.pdf", body.contains("sample.pdf"))
                }

                // 2. Test GET /api/status with token
                Socket("127.0.0.1", testPort).use { socket ->
                    val out = OutputStreamWriter(socket.getOutputStream())
                    val reader = BufferedReader(InputStreamReader(socket.getInputStream()))

                    out.write("GET /api/status?token=$token HTTP/1.1\r\nHost: 127.0.0.1:$testPort\r\n\r\n")
                    out.flush()

                    val statusLine = reader.readLine()
                    assertTrue("Status must be 200 OK: $statusLine", statusLine?.contains("200 OK") == true)

                    val responseLines = mutableListOf<String>()
                    var line: String?
                    while (reader.readLine().also { line = it } != null) {
                        responseLines.add(line!!)
                    }
                    val body = responseLines.joinToString("\n")
                    assertTrue("JSON must contain deviceName", body.contains("\"deviceName\""))
                    assertTrue("JSON must contain Astron-Test-Device", body.contains("Astron-Test-Device"))
                }

                // 3. Test OPTIONS /api/upload (CORS preflight strict origin check)
                Socket("127.0.0.1", testPort).use { socket ->
                    val out = OutputStreamWriter(socket.getOutputStream())
                    val reader = BufferedReader(InputStreamReader(socket.getInputStream()))

                    out.write("OPTIONS /api/upload HTTP/1.1\r\nHost: 127.0.0.1:$testPort\r\nOrigin: https://evil.example\r\n\r\n")
                    out.flush()

                    val statusLine = reader.readLine()
                    assertTrue("Status must be 204 No Content: $statusLine", statusLine?.contains("204 No Content") == true)

                    val responseLines = mutableListOf<String>()
                    var line: String?
                    while (reader.readLine().also { line = it } != null) {
                        responseLines.add(line!!)
                    }
                    val body = responseLines.joinToString("\n")
                    assertFalse("Untrusted origin must not receive ACAO header", body.contains("Access-Control-Allow-Origin"))
                }

                // 3b. Test OPTIONS /api/upload from trusted loopback origin
                Socket("127.0.0.1", testPort).use { socket ->
                    val out = OutputStreamWriter(socket.getOutputStream())
                    val reader = BufferedReader(InputStreamReader(socket.getInputStream()))

                    out.write("OPTIONS /api/upload HTTP/1.1\r\nHost: 127.0.0.1:$testPort\r\nOrigin: http://127.0.0.1:$testPort\r\n\r\n")
                    out.flush()

                    val statusLine = reader.readLine()
                    assertTrue("Status must be 204 No Content: $statusLine", statusLine?.contains("204 No Content") == true)

                    val responseLines = mutableListOf<String>()
                    var line: String?
                    while (reader.readLine().also { line = it } != null) {
                        responseLines.add(line!!)
                    }
                    val body = responseLines.joinToString("\n")
                    assertTrue("Trusted loopback origin must receive matching ACAO", body.contains("Access-Control-Allow-Origin: http://127.0.0.1:$testPort"))
                    assertTrue("Must include Access-Control-Allow-Methods", body.contains("Access-Control-Allow-Methods"))
                }

                // 4. Test POST /api/upload with missing/zero Content-Length (400 Bad Request)
                Socket("127.0.0.1", testPort).use { socket ->
                    val out = OutputStreamWriter(socket.getOutputStream())
                    val reader = BufferedReader(InputStreamReader(socket.getInputStream()))

                    out.write("POST /api/upload?token=$token HTTP/1.1\r\nHost: 127.0.0.1:$testPort\r\nContent-Length: 0\r\nX-Filename: zero.bin\r\n\r\n")
                    out.flush()

                    val statusLine = reader.readLine()
                    assertTrue("Status must be 400 Bad Request: $statusLine", statusLine?.contains("400 Bad Request") == true)
                }

                // 5. Test POST /api/upload with oversized Content-Length (Rejection with 413)
                Socket("127.0.0.1", testPort).use { socket ->
                    val out = OutputStreamWriter(socket.getOutputStream())
                    val reader = BufferedReader(InputStreamReader(socket.getInputStream()))

                    // 12 GB exceeds MAX_UPLOAD_BYTES (10 GB)
                    val hugeLength = 12L * 1024 * 1024 * 1024
                    out.write("POST /api/upload?token=$token HTTP/1.1\r\nHost: 127.0.0.1:$testPort\r\nContent-Length: $hugeLength\r\nX-Filename: large_iso.bin\r\n\r\n")
                    out.flush()

                    val statusLine = reader.readLine()
                    assertTrue("Status must be 413 Payload Too Large: $statusLine", statusLine?.contains("413 Payload Too Large") == true)
                }

                // 6. Test POST /api/upload with X-Encrypted exceeding 50 MB safe bound (Rejection with 413)
                Socket("127.0.0.1", testPort).use { socket ->
                    val out = OutputStreamWriter(socket.getOutputStream())
                    val reader = BufferedReader(InputStreamReader(socket.getInputStream()))

                    val excessiveEncryptedLength = 55L * 1024 * 1024 // 55 MB
                    out.write("POST /api/upload?token=$token HTTP/1.1\r\nHost: 127.0.0.1:$testPort\r\nContent-Length: $excessiveEncryptedLength\r\nX-Encrypted: aes-256-gcm\r\nX-Filename: large_enc.bin\r\n\r\n")
                    out.flush()

                    val statusLine = reader.readLine()
                    assertTrue("Status must be 413 Payload Too Large for oversized encrypted payload: $statusLine", statusLine?.contains("413 Payload Too Large") == true)
                }

                // 6b. Test /api/info alias returns 200 OK JSON and WebDrop HTML avoids false static E2EE claim
                Socket("127.0.0.1", testPort).use { socket ->
                    val out = OutputStreamWriter(socket.getOutputStream())
                    val reader = BufferedReader(InputStreamReader(socket.getInputStream()))

                    out.write("GET /api/info?token=$token HTTP/1.1\r\nHost: 127.0.0.1:$testPort\r\n\r\n")
                    out.flush()

                    val statusLine = reader.readLine()
                    assertTrue("Status for /api/info must be 200 OK: $statusLine", statusLine?.contains("200 OK") == true)
                }

                Socket("127.0.0.1", testPort).use { socket ->
                    val out = OutputStreamWriter(socket.getOutputStream())
                    val reader = BufferedReader(InputStreamReader(socket.getInputStream()))

                    out.write("GET /?token=$token HTTP/1.1\r\nHost: 127.0.0.1:$testPort\r\n\r\n")
                    out.flush()

                    val body = reader.readText()
                    assertFalse("Must not statically claim E2EE Zero-Knowledge Active over plain HTTP", body.contains("E2EE Zero-Knowledge Active"))
                    assertTrue("Must dynamically inspect window.crypto.subtle", body.contains("window.crypto && window.crypto.subtle"))
                    assertTrue("Web UI XHR upload handler must gate on 2xx HTTP status", body.contains("xhr.status >= 200 && xhr.status < 300"))
                    assertTrue("Web UI upload handler must surface errors instead of claiming completion", body.contains("Upload failed"))
                }

                // 7. Test 404 for unknown path (with valid token)
                Socket("127.0.0.1", testPort).use { socket ->
                    val out = OutputStreamWriter(socket.getOutputStream())
                    val reader = BufferedReader(InputStreamReader(socket.getInputStream()))

                    out.write("GET /unknown/path?token=$token HTTP/1.1\r\nHost: 127.0.0.1:$testPort\r\n\r\n")
                    out.flush()

                    val statusLine = reader.readLine()
                    assertTrue("Status must be 404 Not Found: $statusLine", statusLine?.contains("404 Not Found") == true)
                }

                // 8. Test POST /upload with Expect: 100-continue + multipart/form-data + partial boundary bytes inside payload
                val boundary = "----AstronBoundary7d9e1"
                val binaryPayload = byteArrayOf(0x01, 0x0D, 0x0A, 0x2D, 0x2D) +
                    "hello\r\n--not-the-boundary\r\nworld".toByteArray(Charsets.UTF_8) +
                    byteArrayOf(0x00, 0x7F, 0x42)
                val partPreamble = (
                    "--$boundary\r\n" +
                        "Content-Disposition: form-data; name=\"meta\"\r\n\r\n" +
                        "ignored-field\r\n" +
                        "--$boundary\r\n" +
                        "Content-Disposition: form-data; name=\"file\"; filename=\"../../safe_mp_probe.bin\"\r\n" +
                        "Content-Type: application/octet-stream\r\n\r\n"
                    ).toByteArray(Charsets.UTF_8)
                val partEpilogue = "\r\n--$boundary--\r\n".toByteArray(Charsets.UTF_8)
                val mpBody = partPreamble + binaryPayload + partEpilogue

                Socket("127.0.0.1", testPort).use { socket ->
                    socket.soTimeout = 5000
                    val rawOut = socket.getOutputStream()
                    val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
                    val headers = "POST /upload?token=$token HTTP/1.1\r\n" +
                        "Host: 127.0.0.1:$testPort\r\n" +
                        "Content-Type: multipart/form-data; boundary=$boundary\r\n" +
                        "Expect: 100-continue\r\n" +
                        "Content-Length: ${mpBody.size}\r\n\r\n"
                    rawOut.write(headers.toByteArray(Charsets.UTF_8))
                    rawOut.flush()

                    val continueLine = reader.readLine()
                    assertEquals("HTTP/1.1 100 Continue", continueLine)
                    val blankAfterContinue = reader.readLine()
                    assertEquals("", blankAfterContinue)

                    rawOut.write(mpBody)
                    rawOut.flush()

                    val statusLine = reader.readLine()
                    assertTrue("Multipart upload must return 200 OK: $statusLine", statusLine?.contains("200 OK") == true)
                    val respText = reader.readText()
                    assertTrue("Response must acknowledge sanitized filename: $respText", respText.contains("____safe_mp_probe.bin"))
                }

                val savedFile = storageManager.getAstronDownloadDirectory().resolve("____safe_mp_probe.bin")
                assertTrue("Multipart file must be saved with sanitized name", savedFile.exists())
                org.junit.Assert.assertArrayEquals(
                    "Extracted multipart binary payload must match exact original bytes",
                    binaryPayload,
                    savedFile.readBytes()
                )
            }
        } finally {
            server.stopServer()
            serverJob.cancel()
        }
    }

    @Test
    fun testBindWithPortFallbackAdvancesPastBusyPort() {
        val dummyContext = object : ContextWrapper(null) {
            override fun getSystemService(name: String): Any? = null
            override fun getApplicationContext(): android.content.Context = this
            override fun getPackageName(): String = "com.astron.app"
        }
        val storage = StorageManager(dummyContext).apply { customDownloadDirectory = tempFolder.newFolder("webdrop_fb") }
        val server = WebDropServer(dummyContext, storage)

        val blocker = ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress(0))
        }
        val busyPort = blocker.localPort
        try {
            val bound = server.bindWithPortFallback(busyPort)
            try {
                assertTrue("Fallback port must advance past busy port $busyPort", bound.localPort > busyPort)
                assertTrue(
                    "Fallback port ${bound.localPort} must stay within configured fallback window",
                    bound.localPort <= minOf(busyPort + WebDropServer.MAX_PORT_FALLBACK_OFFSET, 65535)
                )
            } finally {
                bound.close()
            }
        } finally {
            blocker.close()
        }
    }
}
