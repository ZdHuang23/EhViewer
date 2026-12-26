package com.hippo.ehviewer.translate

import java.net.Proxy
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.coroutines.executeAsync
import org.json.JSONObject

class TranslationApiClient(
    private val client: OkHttpClient = createDefaultClient(),
) {
    data class HealthResult(
        val ok: Boolean,
        val engine: String,
        val modelLoaded: Boolean,
        val gpuName: String,
        val vramUsedMb: Int,
        val vramTotalMb: Int,
        val queueDepth: Int,
        val cacheEntries: Int,
        val rawError: String? = null,
    )

    data class GlossaryEntry(
        val src: String,
        val dst: String,
        val info: String,
    )

    data class GlossaryBuildResult(
        val ok: Boolean,
        val galleryId: String,
        val version: String,
        val pagesScanned: Int,
        val entriesCount: Int,
        val elapsedMs: Long,
        val entries: List<GlossaryEntry>,
        val rawError: String? = null,
    )

    data class GlossaryOcrBatchResult(
        val ok: Boolean,
        val galleryId: String,
        val batchPages: Int,
        val accumulatedPages: Int,
        val batchLines: Int,
        val rawError: String? = null,
    )

    sealed class TranslateResult {
        data class Translated(
            val bytes: ByteArray,
            val contentType: String,
            val cacheStatus: String?,
            val elapsedMs: Long?,
            val textRegions: Int?,
            val glossaryVersion: String? = null,
        ) : TranslateResult()

        object NoText : TranslateResult()

        data class Error(
            val code: Int,
            val message: String,
        ) : TranslateResult()
    }

    suspend fun checkHealth(serverUrl: String, token: String = ""): HealthResult {
        val baseUrl = normalizeBaseUrl(serverUrl)
            ?: return errorHealth("Server URL is blank")
        val request = try {
            Request.Builder()
                .url("$baseUrl/v1/health")
                .applyAuth(token)
                .get()
                .build()
        } catch (e: IllegalArgumentException) {
            return errorHealth(e.message ?: "Invalid server URL")
        }

        return try {
            client.newCall(request).executeAsync().use { response ->
                val body = response.body.string()
                if (!response.isSuccessful) {
                    return errorHealth("HTTP ${response.code}: ${body.ifBlank { response.message }}")
                }
                val json = JSONObject(body)
                val status = json.optString("status", "")
                HealthResult(
                    ok = status.equals("ok", ignoreCase = true),
                    engine = json.optString("engine", ""),
                    modelLoaded = json.optBoolean("model_loaded", false),
                    gpuName = json.optString("gpu_name", ""),
                    vramUsedMb = json.optInt("vram_used_mb", 0),
                    vramTotalMb = json.optInt("vram_total_mb", 0),
                    queueDepth = json.optInt("queue_depth", 0),
                    cacheEntries = json.optInt("cache_entries", 0),
                    rawError = if (status.equals("ok", ignoreCase = true)) null else "Unexpected status: $status",
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            errorHealth(e.message ?: e.javaClass.simpleName)
        }
    }

    suspend fun translatePage(
        serverUrl: String,
        token: String = "",
        imageBytes: ByteArray,
        filename: String,
        contentType: String,
        priority: Int = 0,
        sourceLang: String = "ja",
        targetLang: String = "zh-CN",
        outputFormat: String = "webp",
        maxSide: Int = 2048,
        bypassCache: Boolean = false,
        galleryId: String = "",
    ): TranslateResult {
        val baseUrl = normalizeBaseUrl(serverUrl)
            ?: return TranslateResult.Error(-1, "Server URL is blank")
        val mediaType = try {
            contentType.toMediaType()
        } catch (_: IllegalArgumentException) {
            "application/octet-stream".toMediaType()
        }
        val bodyBuilder = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("image", filename, imageBytes.toRequestBody(mediaType))
            .addFormDataPart("priority", priority.toString())
            .addFormDataPart("source_lang", sourceLang)
            .addFormDataPart("target_lang", targetLang)
            .addFormDataPart("output_format", outputFormat)
            .addFormDataPart("max_side", maxSide.toString())
            .addFormDataPart("bypass_cache", bypassCache.toString())
        if (galleryId.isNotBlank()) {
            bodyBuilder.addFormDataPart("gallery_id", galleryId.trim())
        }
        val body = bodyBuilder.build()
        val request = try {
            Request.Builder()
                .url("$baseUrl/v1/translate/page")
                .applyAuth(token)
                .post(body)
                .build()
        } catch (e: IllegalArgumentException) {
            return TranslateResult.Error(-1, e.message ?: "Invalid server URL")
        }

        return try {
            client.newCall(request).executeAsync().use { response ->
                when (response.code) {
                    204 -> TranslateResult.NoText
                    200 -> {
                        val bytes = response.body.bytes()
                        val responseContentType = response.body.contentType()?.toString()
                            ?: "image/$outputFormat"
                        TranslateResult.Translated(
                            bytes = bytes,
                            contentType = responseContentType,
                            cacheStatus = response.header("X-Cache"),
                            elapsedMs = response.header("X-Elapsed-Ms")?.toLongOrNull(),
                            textRegions = response.header("X-Text-Regions")?.toIntOrNull(),
                            glossaryVersion = response.header("X-Glossary-Version"),
                        )
                    }
                    else -> {
                        val errorBody = response.body.string()
                        TranslateResult.Error(
                            code = response.code,
                            message = errorBody.ifBlank { response.message },
                        )
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            TranslateResult.Error(-1, e.message ?: e.javaClass.simpleName)
        }
    }

    suspend fun buildGalleryGlossary(
        serverUrl: String,
        token: String = "",
        galleryId: String,
        pages: List<Pair<String, ByteArray>>,
        sourceLang: String = "ja",
        targetLang: String = "zh-CN",
        maxPages: Int = 25,
        overwrite: Boolean = true,
        mode: String = "aba",
    ): GlossaryBuildResult {
        val trimmedGalleryId = galleryId.trim()
        val baseUrl = normalizeBaseUrl(serverUrl)
            ?: return errorGlossary(trimmedGalleryId, "Server URL is blank")
        if (trimmedGalleryId.isEmpty()) {
            return errorGlossary("", "Gallery ID is blank")
        }
        if (pages.isEmpty()) {
            return errorGlossary(trimmedGalleryId, "No pages provided")
        }
        val bodyBuilder = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("gallery_id", trimmedGalleryId)
            .addFormDataPart("source_lang", sourceLang)
            .addFormDataPart("target_lang", targetLang)
            .addFormDataPart("max_pages", maxPages.toString())
            .addFormDataPart("overwrite", overwrite.toString())
        if (mode.isNotBlank()) {
            bodyBuilder.addFormDataPart("mode", mode.trim().lowercase(Locale.ROOT))
        }
        for ((filename, bytes) in pages) {
            val mediaType = imageMimeTypeForFilename(filename).toMediaType()
            bodyBuilder.addFormDataPart("images", filename, bytes.toRequestBody(mediaType))
        }
        val request = try {
            Request.Builder()
                .url("$baseUrl/v1/glossary/build")
                .applyAuth(token)
                .post(bodyBuilder.build())
                .build()
        } catch (e: IllegalArgumentException) {
            return errorGlossary(trimmedGalleryId, e.message ?: "Invalid server URL")
        }
        val glossaryClient = client.newBuilder()
            .readTimeout(180, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .build()

        return try {
            glossaryClient.newCall(request).executeAsync().use { response ->
                val responseBody = response.body.string()
                if (!response.isSuccessful) {
                    return errorGlossary(
                        trimmedGalleryId,
                        "HTTP ${response.code}: ${responseBody.ifBlank { response.message }}",
                    )
                }
                parseGlossaryBuildResponse(trimmedGalleryId, responseBody)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            errorGlossary(trimmedGalleryId, e.message ?: e.javaClass.simpleName)
        }
    }

    suspend fun ocrGlossaryBatch(
        serverUrl: String,
        token: String = "",
        galleryId: String,
        pages: List<Pair<String, ByteArray>>,
        reset: Boolean = false,
        totalPages: Int = 0,
    ): GlossaryOcrBatchResult {
        val trimmedGalleryId = galleryId.trim()
        val baseUrl = normalizeBaseUrl(serverUrl)
            ?: return errorGlossaryOcrBatch(trimmedGalleryId, "Server URL is blank")
        if (trimmedGalleryId.isEmpty()) {
            return errorGlossaryOcrBatch("", "Gallery ID is blank")
        }
        if (pages.isEmpty()) {
            return errorGlossaryOcrBatch(trimmedGalleryId, "No pages provided")
        }
        val bodyBuilder = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("gallery_id", trimmedGalleryId)
            .addFormDataPart("reset", reset.toString())
            .addFormDataPart("total_pages", totalPages.toString())
        for ((filename, bytes) in pages) {
            val mediaType = imageMimeTypeForFilename(filename).toMediaType()
            bodyBuilder.addFormDataPart("images", filename, bytes.toRequestBody(mediaType))
        }
        val request = try {
            Request.Builder()
                .url("$baseUrl/v1/glossary/ocr_batch")
                .applyAuth(token)
                .post(bodyBuilder.build())
                .build()
        } catch (e: IllegalArgumentException) {
            return errorGlossaryOcrBatch(trimmedGalleryId, e.message ?: "Invalid server URL")
        }
        val batchClient = client.newBuilder()
            .readTimeout(120, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .build()

        return try {
            batchClient.newCall(request).executeAsync().use { response ->
                val responseBody = response.body.string()
                if (!response.isSuccessful) {
                    return errorGlossaryOcrBatch(
                        trimmedGalleryId,
                        "HTTP ${response.code}: ${responseBody.ifBlank { response.message }}",
                    )
                }
                val json = JSONObject(responseBody)
                GlossaryOcrBatchResult(
                    ok = true,
                    galleryId = json.optString("gallery_id", trimmedGalleryId),
                    batchPages = json.optInt("batch_pages", 0),
                    accumulatedPages = json.optInt("accumulated_pages", 0),
                    batchLines = json.optInt("batch_lines", 0),
                    rawError = null,
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            errorGlossaryOcrBatch(trimmedGalleryId, e.message ?: e.javaClass.simpleName)
        }
    }

    suspend fun finalizeGalleryGlossary(
        serverUrl: String,
        token: String = "",
        galleryId: String,
        sourceLang: String = "ja",
        targetLang: String = "zh-CN",
        overwrite: Boolean = true,
        mode: String = "aba",
    ): GlossaryBuildResult {
        val trimmedGalleryId = galleryId.trim()
        val baseUrl = normalizeBaseUrl(serverUrl)
            ?: return errorGlossary(trimmedGalleryId, "Server URL is blank")
        if (trimmedGalleryId.isEmpty()) {
            return errorGlossary("", "Gallery ID is blank")
        }
        val bodyBuilder = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("gallery_id", trimmedGalleryId)
            .addFormDataPart("source_lang", sourceLang)
            .addFormDataPart("target_lang", targetLang)
            .addFormDataPart("overwrite", overwrite.toString())
        if (mode.isNotBlank()) {
            bodyBuilder.addFormDataPart("mode", mode.trim().lowercase(Locale.ROOT))
        }
        val request = try {
            Request.Builder()
                .url("$baseUrl/v1/glossary/finalize")
                .applyAuth(token)
                .post(bodyBuilder.build())
                .build()
        } catch (e: IllegalArgumentException) {
            return errorGlossary(trimmedGalleryId, e.message ?: "Invalid server URL")
        }
        val finalizeClient = client.newBuilder()
            .readTimeout(600, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .build()

        return try {
            finalizeClient.newCall(request).executeAsync().use { response ->
                val responseBody = response.body.string()
                if (!response.isSuccessful) {
                    return errorGlossary(
                        trimmedGalleryId,
                        "HTTP ${response.code}: ${responseBody.ifBlank { response.message }}",
                    )
                }
                parseGlossaryBuildResponse(trimmedGalleryId, responseBody)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            errorGlossary(trimmedGalleryId, e.message ?: e.javaClass.simpleName)
        }
    }

    private fun parseGlossaryBuildResponse(
        trimmedGalleryId: String,
        responseBody: String,
    ): GlossaryBuildResult {
        val json = JSONObject(responseBody)
        val entriesArray = json.optJSONArray("entries")
        val entries = if (entriesArray != null) {
            buildList(entriesArray.length()) {
                for (i in 0 until entriesArray.length()) {
                    val obj = entriesArray.optJSONObject(i) ?: continue
                    add(
                        GlossaryEntry(
                            src = obj.optString("src", ""),
                            dst = obj.optString("dst", ""),
                            info = obj.optString("info", ""),
                        ),
                    )
                }
            }
        } else {
            emptyList()
        }
        return GlossaryBuildResult(
            ok = true,
            galleryId = json.optString("gallery_id", trimmedGalleryId),
            version = json.optString("version", ""),
            pagesScanned = json.optInt("pages_scanned", 0),
            entriesCount = json.optInt("entries_count", entries.size),
            elapsedMs = json.optLong("elapsed_ms", 0L),
            entries = entries,
            rawError = null,
        )
    }

    private fun Request.Builder.applyAuth(token: String): Request.Builder {
        val trimmed = token.trim()
        if (trimmed.isNotEmpty()) {
            header("Authorization", "Bearer $trimmed")
        }
        return this
    }

    private fun errorHealth(message: String): HealthResult = HealthResult(
        ok = false,
        engine = "",
        modelLoaded = false,
        gpuName = "",
        vramUsedMb = 0,
        vramTotalMb = 0,
        queueDepth = 0,
        cacheEntries = 0,
        rawError = message,
    )

    private fun errorGlossary(galleryId: String, message: String): GlossaryBuildResult = GlossaryBuildResult(
        ok = false,
        galleryId = galleryId,
        version = "",
        pagesScanned = 0,
        entriesCount = 0,
        elapsedMs = 0L,
        entries = emptyList(),
        rawError = message,
    )

    private fun errorGlossaryOcrBatch(galleryId: String, message: String): GlossaryOcrBatchResult = GlossaryOcrBatchResult(
        ok = false,
        galleryId = galleryId,
        batchPages = 0,
        accumulatedPages = 0,
        batchLines = 0,
        rawError = message,
    )

    companion object {
        private fun imageMimeTypeForFilename(filename: String): String = when (filename.substringAfterLast('.', "").lowercase(Locale.ROOT)) {
            "png" -> "image/png"
            "webp" -> "image/webp"
            else -> "image/jpeg"
        }

        fun normalizeBaseUrl(serverUrl: String): String? {
            val trimmed = serverUrl.trim().trimEnd('/')
            return trimmed.ifEmpty { null }
        }

        fun createDefaultClient(): OkHttpClient = OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .connectTimeout(5, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .build()
    }
}
