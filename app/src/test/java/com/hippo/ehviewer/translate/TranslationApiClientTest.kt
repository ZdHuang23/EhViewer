package com.hippo.ehviewer.translate

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.Locale
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class TranslationApiClientTest {
    private lateinit var serverSocket: ServerSocket
    private lateinit var serverThread: Thread
    private lateinit var baseUrl: String
    private val client = TranslationApiClient()

    @Volatile
    private var running = false

    @Volatile
    private var lastAuthHeader: String? = null

    @Volatile
    private var lastRequestBody: String = ""

    @Volatile
    private var nextHealthStatus: Int = 200

    @Volatile
    private var nextTranslateStatus: Int = 200

    @Volatile
    private var nextTranslateBytes: ByteArray = byteArrayOf(0x52, 0x49, 0x46, 0x46)

    @Volatile
    private var nextGlossaryVersionHeader: String? = null

    @Volatile
    private var nextGlossaryStatus: Int = 200

    @Volatile
    private var nextGlossaryResponseBody: String =
        """{"gallery_id":"eh-123456","version":"a1b2c3d4","pages_scanned":20,"entries_count":5,"elapsed_ms":14200,"entries":[{"src":"わたりん","dst":"渡伦","info":"男主昵称"}]}"""

    @Before
    fun setUp() {
        nextGlossaryVersionHeader = null
        nextGlossaryStatus = 200
        serverSocket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        baseUrl = "http://127.0.0.1:${serverSocket.localPort}"
        running = true
        serverThread = Thread {
            while (running) {
                val socket = try {
                    serverSocket.accept()
                } catch (_: SocketException) {
                    break
                }
                socket.use { handleConnection(it) }
            }
        }.apply {
            isDaemon = true
            start()
        }
    }

    @After
    fun tearDown() {
        running = false
        serverSocket.close()
        serverThread.join(2000)
    }

    private fun handleConnection(socket: Socket) {
        val input = BufferedInputStream(socket.getInputStream())
        val requestLine = readLineAscii(input) ?: return
        val parts = requestLine.split(' ')
        if (parts.size < 2) return
        val path = parts[1].substringBefore('?')

        val headers = LinkedHashMap<String, String>()
        while (true) {
            val line = readLineAscii(input) ?: break
            if (line.isEmpty()) break
            val colon = line.indexOf(':')
            if (colon > 0) {
                val name = line.substring(0, colon).trim().lowercase(Locale.ROOT)
                val value = line.substring(colon + 1).trim()
                headers[name] = value
            }
        }

        val requestBytes = readRequestBody(input, headers)
        lastAuthHeader = headers["authorization"]

        val output = socket.getOutputStream()
        when (path) {
            "/v1/health" -> {
                val body = if (nextHealthStatus == 200) {
                    """{"status":"ok","engine":"manga-image-translator","model_loaded":true,"gpu_name":"RTX 4090","vram_used_mb":4096,"vram_total_mb":16376,"queue_depth":2,"cache_entries":17}"""
                } else {
                    """{"detail":"unauthorized"}"""
                }
                writeResponse(
                    output = output,
                    status = nextHealthStatus,
                    headers = mapOf("Content-Type" to "application/json"),
                    body = body.toByteArray(Charsets.UTF_8),
                )
            }
            "/v1/translate/page" -> {
                lastRequestBody = requestBytes.toString(Charsets.UTF_8)
                when (nextTranslateStatus) {
                    200 -> {
                        val responseHeaders = linkedMapOf(
                            "Content-Type" to "image/webp",
                            "X-Cache" to "MISS",
                            "X-Elapsed-Ms" to "345",
                            "X-Text-Regions" to "6",
                        )
                        nextGlossaryVersionHeader?.let { responseHeaders["X-Glossary-Version"] = it }
                        writeResponse(
                            output = output,
                            status = 200,
                            headers = responseHeaders,
                            body = nextTranslateBytes,
                        )
                    }
                    204 -> writeResponse(
                        output = output,
                        status = 204,
                        headers = emptyMap(),
                        body = null,
                    )
                    else -> writeResponse(
                        output = output,
                        status = nextTranslateStatus,
                        headers = emptyMap(),
                        body = "error-$nextTranslateStatus".toByteArray(Charsets.UTF_8),
                    )
                }
            }
            "/v1/glossary/build" -> {
                lastRequestBody = requestBytes.toString(Charsets.UTF_8)
                val body = if (nextGlossaryStatus == 200) {
                    nextGlossaryResponseBody
                } else {
                    """{"detail":"unauthorized"}"""
                }
                writeResponse(
                    output = output,
                    status = nextGlossaryStatus,
                    headers = mapOf("Content-Type" to "application/json"),
                    body = body.toByteArray(Charsets.UTF_8),
                )
            }
            else -> writeResponse(
                output = output,
                status = 404,
                headers = emptyMap(),
                body = ByteArray(0),
            )
        }
    }

    private fun readLineAscii(input: BufferedInputStream): String? {
        val buf = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b == -1) {
                return if (buf.size() == 0) null else buf.toString("ISO-8859-1")
            }
            if (b == '\n'.code) break
            if (b != '\r'.code) buf.write(b)
        }
        return buf.toString("ISO-8859-1")
    }

    private fun readRequestBody(input: BufferedInputStream, headers: Map<String, String>): ByteArray {
        val contentLength = headers["content-length"]?.toIntOrNull()
        if (contentLength != null) {
            val bytes = ByteArray(contentLength)
            var offset = 0
            while (offset < contentLength) {
                val read = input.read(bytes, offset, contentLength - offset)
                if (read == -1) break
                offset += read
            }
            return if (offset == contentLength) bytes else bytes.copyOf(offset)
        }
        val transferEncoding = headers["transfer-encoding"]?.lowercase(Locale.ROOT)
        if (transferEncoding?.contains("chunked") == true) {
            val out = ByteArrayOutputStream()
            while (true) {
                val sizeLine = readLineAscii(input) ?: break
                val size = sizeLine.substringBefore(';').trim().toIntOrNull(16) ?: break
                if (size == 0) {
                    while (true) {
                        val trailer = readLineAscii(input) ?: break
                        if (trailer.isEmpty()) break
                    }
                    break
                }
                val chunk = ByteArray(size)
                var offset = 0
                while (offset < size) {
                    val read = input.read(chunk, offset, size - offset)
                    if (read == -1) break
                    offset += read
                }
                out.write(chunk, 0, offset)
                readLineAscii(input)
            }
            return out.toByteArray()
        }
        return ByteArray(0)
    }

    private fun writeResponse(
        output: OutputStream,
        status: Int,
        headers: Map<String, String>,
        body: ByteArray?,
    ) {
        val reason = when (status) {
            200 -> "OK"
            204 -> "No Content"
            401 -> "Unauthorized"
            404 -> "Not Found"
            413 -> "Payload Too Large"
            503 -> "Service Unavailable"
            else -> "Status"
        }
        val sb = StringBuilder()
        sb.append("HTTP/1.1 ").append(status).append(' ').append(reason).append("\r\n")
        for ((k, v) in headers) {
            sb.append(k).append(": ").append(v).append("\r\n")
        }
        if (body != null) {
            sb.append("Content-Length: ").append(body.size).append("\r\n")
        }
        sb.append("Connection: close\r\n\r\n")
        output.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
        if (body != null && body.isNotEmpty()) {
            output.write(body)
        }
        output.flush()
    }

    @Test
    fun checkHealthParsesJsonAndSendsBearerToken() = runBlocking {
        nextHealthStatus = 200
        val result = client.checkHealth("$baseUrl/", token = "secret-token")
        assertTrue(result.ok)
        assertEquals("Bearer secret-token", lastAuthHeader)
        assertEquals("manga-image-translator", result.engine)
        assertTrue(result.modelLoaded)
        assertEquals("RTX 4090", result.gpuName)
        assertEquals(4096, result.vramUsedMb)
        assertEquals(16376, result.vramTotalMb)
        assertEquals(2, result.queueDepth)
        assertEquals(17, result.cacheEntries)
        assertNull(result.rawError)
    }

    @Test
    fun checkHealthHandles401AndBlankUrl() = runBlocking {
        nextHealthStatus = 401
        val unauthorized = client.checkHealth(baseUrl, token = "bad")
        assertFalse(unauthorized.ok)
        assertTrue(unauthorized.rawError!!.contains("401"))

        val blank = client.checkHealth("   ")
        assertFalse(blank.ok)
        assertTrue(blank.rawError!!.contains("blank", ignoreCase = true))
    }

    @Test
    fun translatePageSendsMultipartFieldsAndParsesResponseHeaders() = runBlocking {
        nextTranslateStatus = 200
        val responseBytes = byteArrayOf(10, 20, 30, 40)
        nextTranslateBytes = responseBytes

        val result = client.translatePage(
            serverUrl = "$baseUrl///",
            token = "tok-123",
            imageBytes = "fake-jpeg-data".toByteArray(Charsets.UTF_8),
            filename = "page_0.jpg",
            contentType = "image/jpeg",
            priority = 0,
            sourceLang = "ja",
            targetLang = "zh-CN",
            outputFormat = "webp",
            maxSide = 2048,
            bypassCache = true,
        )

        assertTrue(result is TranslationApiClient.TranslateResult.Translated)
        val translated = result as TranslationApiClient.TranslateResult.Translated
        assertArrayEquals(responseBytes, translated.bytes)
        assertEquals("image/webp", translated.contentType)
        assertEquals("MISS", translated.cacheStatus)
        assertEquals(345L, translated.elapsedMs)
        assertEquals(6, translated.textRegions)
        assertEquals("Bearer tok-123", lastAuthHeader)

        assertTrue(lastRequestBody.contains("name=\"image\"; filename=\"page_0.jpg\""))
        assertTrue(lastRequestBody.contains("fake-jpeg-data"))
        assertTrue(lastRequestBody.contains("name=\"priority\""))
        assertTrue(lastRequestBody.contains("name=\"source_lang\""))
        assertTrue(lastRequestBody.contains("ja"))
        assertTrue(lastRequestBody.contains("name=\"target_lang\""))
        assertTrue(lastRequestBody.contains("zh-CN"))
        assertTrue(lastRequestBody.contains("name=\"output_format\""))
        assertTrue(lastRequestBody.contains("webp"))
        assertTrue(lastRequestBody.contains("name=\"max_side\""))
        assertTrue(lastRequestBody.contains("2048"))
        assertTrue(lastRequestBody.contains("name=\"bypass_cache\""))
        assertTrue(lastRequestBody.contains("true"))
    }

    @Test
    fun translatePageReturnsNoTextOn204AndOmitsAuthWhenBlank() = runBlocking {
        nextTranslateStatus = 204
        val result = client.translatePage(
            serverUrl = baseUrl,
            token = "   ",
            imageBytes = byteArrayOf(1, 2, 3),
            filename = "page.png",
            contentType = "image/png",
        )
        assertTrue(result is TranslationApiClient.TranslateResult.NoText)
        assertNull(lastAuthHeader)
    }

    @Test
    fun translatePageMapsHttpErrorsAndBlankUrl() = runBlocking {
        for (code in listOf(401, 413, 503)) {
            nextTranslateStatus = code
            val result = client.translatePage(
                serverUrl = baseUrl,
                imageBytes = byteArrayOf(1),
                filename = "p.jpg",
                contentType = "image/jpeg",
            )
            assertTrue(result is TranslationApiClient.TranslateResult.Error)
            assertEquals(code, (result as TranslationApiClient.TranslateResult.Error).code)
        }

        val blank = client.translatePage(
            serverUrl = "",
            imageBytes = byteArrayOf(1),
            filename = "p.jpg",
            contentType = "image/jpeg",
        )
        assertTrue(blank is TranslationApiClient.TranslateResult.Error)
    }

    @Test
    fun translatePageSendsGalleryIdAndParsesGlossaryVersionHeader() = runBlocking {
        nextTranslateStatus = 200
        nextGlossaryVersionHeader = "a1b2c3d4"
        nextTranslateBytes = byteArrayOf(1, 2, 3, 4)

        val result = client.translatePage(
            serverUrl = baseUrl,
            token = "tok-g",
            imageBytes = byteArrayOf(9, 8, 7),
            filename = "page_1.jpg",
            contentType = "image/jpeg",
            galleryId = "eh-123456",
        )

        assertTrue(result is TranslationApiClient.TranslateResult.Translated)
        val translated = result as TranslationApiClient.TranslateResult.Translated
        assertEquals("a1b2c3d4", translated.glossaryVersion)
        assertTrue(lastRequestBody.contains("name=\"gallery_id\""))
        assertTrue(lastRequestBody.contains("eh-123456"))
    }

    @Test
    fun buildGalleryGlossaryUploadsMultipleImagesAndParsesEntries() = runBlocking {
        nextGlossaryStatus = 200
        nextGlossaryResponseBody =
            """{"gallery_id":"eh-123456","version":"a1b2c3d4","pages_scanned":20,"entries_count":5,"elapsed_ms":14200,"entries":[{"src":"わたりん","dst":"渡伦","info":"男主昵称"}]}"""

        val result = client.buildGalleryGlossary(
            serverUrl = "$baseUrl/",
            token = "tok-glossary",
            galleryId = "eh-123456",
            pages = listOf(
                "page_0.jpg" to "img-zero".toByteArray(Charsets.UTF_8),
                "page_1.png" to "img-one".toByteArray(Charsets.UTF_8),
            ),
            sourceLang = "ja",
            targetLang = "zh-CN",
            maxPages = 25,
            overwrite = true,
        )

        assertTrue(result.ok)
        assertEquals("Bearer tok-glossary", lastAuthHeader)
        assertEquals("eh-123456", result.galleryId)
        assertEquals("a1b2c3d4", result.version)
        assertEquals(20, result.pagesScanned)
        assertEquals(5, result.entriesCount)
        assertEquals(14200L, result.elapsedMs)
        assertEquals(1, result.entries.size)
        assertEquals("わたりん", result.entries[0].src)
        assertEquals("渡伦", result.entries[0].dst)
        assertEquals("男主昵称", result.entries[0].info)
        assertNull(result.rawError)

        assertTrue(lastRequestBody.contains("name=\"gallery_id\""))
        assertTrue(lastRequestBody.contains("eh-123456"))
        assertTrue(lastRequestBody.contains("name=\"images\"; filename=\"page_0.jpg\""))
        assertTrue(lastRequestBody.contains("Content-Type: image/jpeg"))
        assertTrue(lastRequestBody.contains("img-zero"))
        assertTrue(lastRequestBody.contains("name=\"images\"; filename=\"page_1.png\""))
        assertTrue(lastRequestBody.contains("Content-Type: image/png"))
        assertTrue(lastRequestBody.contains("img-one"))
        assertTrue(lastRequestBody.contains("name=\"source_lang\""))
        assertTrue(lastRequestBody.contains("name=\"target_lang\""))
        assertTrue(lastRequestBody.contains("name=\"max_pages\""))
        assertTrue(lastRequestBody.contains("25"))
        assertTrue(lastRequestBody.contains("name=\"overwrite\""))
        assertTrue(lastRequestBody.contains("true"))
    }

    @Test
    fun buildGalleryGlossaryHandles401AndEmptyPages() = runBlocking {
        nextGlossaryStatus = 401
        val unauthorized = client.buildGalleryGlossary(
            serverUrl = baseUrl,
            token = "bad",
            galleryId = "eh-123456",
            pages = listOf("page_0.webp" to byteArrayOf(1, 2, 3)),
        )
        assertFalse(unauthorized.ok)
        assertTrue(unauthorized.rawError!!.contains("401"))

        val emptyPages = client.buildGalleryGlossary(
            serverUrl = baseUrl,
            galleryId = "eh-123456",
            pages = emptyList(),
        )
        assertFalse(emptyPages.ok)
        assertTrue(emptyPages.rawError!!.contains("No pages", ignoreCase = true))

        val blankUrl = client.buildGalleryGlossary(
            serverUrl = "   ",
            galleryId = "eh-123456",
            pages = listOf("page_0.jpg" to byteArrayOf(1)),
        )
        assertFalse(blankUrl.ok)
        assertTrue(blankUrl.rawError!!.contains("blank", ignoreCase = true))

        val blankId = client.buildGalleryGlossary(
            serverUrl = baseUrl,
            galleryId = "   ",
            pages = listOf("page_0.jpg" to byteArrayOf(1)),
        )
        assertFalse(blankId.ok)
        assertTrue(blankId.rawError!!.contains("blank", ignoreCase = true))
    }
}
