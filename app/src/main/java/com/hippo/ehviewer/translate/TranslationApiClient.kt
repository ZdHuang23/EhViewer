package com.hippo.ehviewer.translate

import java.net.Proxy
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

    sealed class TranslateResult {
        data class Translated(
            val bytes: ByteArray,
            val contentType: String,
            val cacheStatus: String?,
            val elapsedMs: Long?,
            val textRegions: Int?,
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
    ): TranslateResult {
        val baseUrl = normalizeBaseUrl(serverUrl)
            ?: return TranslateResult.Error(-1, "Server URL is blank")
        val mediaType = try {
            contentType.toMediaType()
        } catch (_: IllegalArgumentException) {
            "application/octet-stream".toMediaType()
        }
        val body = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("image", filename, imageBytes.toRequestBody(mediaType))
            .addFormDataPart("priority", priority.toString())
            .addFormDataPart("source_lang", sourceLang)
            .addFormDataPart("target_lang", targetLang)
            .addFormDataPart("output_format", outputFormat)
            .addFormDataPart("max_side", maxSide.toString())
            .addFormDataPart("bypass_cache", bypassCache.toString())
            .build()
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

    companion object {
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
