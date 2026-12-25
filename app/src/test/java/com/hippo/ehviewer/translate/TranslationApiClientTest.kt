package com.hippo.ehviewer.translate

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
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
    private lateinit var server: HttpServer
    private lateinit var baseUrl: String
    private val client = TranslationApiClient()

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

    @Before
    fun setUp() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/health") { exchange ->
            lastAuthHeader = exchange.requestHeaders.getFirst("Authorization")
            val body = if (nextHealthStatus == 200) {
                """{"status":"ok","engine":"manga-image-translator","model_loaded":true,"gpu_name":"RTX 4090","vram_used_mb":4096,"vram_total_mb":16376,"queue_depth":2,"cache_entries":17}"""
            } else {
                """{"detail":"unauthorized"}"""
            }
            val bytes = body.toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(nextHealthStatus, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.createContext("/v1/translate/page") { exchange ->
            lastAuthHeader = exchange.requestHeaders.getFirst("Authorization")
            lastRequestBody = exchange.requestBody.use { it.readBytes().toString(Charsets.UTF_8) }
            when (nextTranslateStatus) {
                200 -> {
                    exchange.responseHeaders.add("Content-Type", "image/webp")
                    exchange.responseHeaders.add("X-Cache", "MISS")
                    exchange.responseHeaders.add("X-Elapsed-Ms", "345")
                    exchange.responseHeaders.add("X-Text-Regions", "6")
                    exchange.sendResponseHeaders(200, nextTranslateBytes.size.toLong())
                    exchange.responseBody.use { it.write(nextTranslateBytes) }
                }
                204 -> {
                    exchange.sendResponseHeaders(204, -1)
                    exchange.close()
                }
                else -> {
                    val err = "error-$nextTranslateStatus".toByteArray(Charsets.UTF_8)
                    exchange.sendResponseHeaders(nextTranslateStatus, err.size.toLong())
                    exchange.responseBody.use { it.write(err) }
                }
            }
        }
        server.start()
        baseUrl = "http://127.0.0.1:${server.address.port}"
    }

    @After
    fun tearDown() {
        server.stop(0)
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
}
