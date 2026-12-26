package com.hippo.ehviewer.translate

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.util.Log
import android.widget.Toast
import androidx.core.app.NotificationCompat
import com.hippo.ehviewer.R
import com.hippo.ehviewer.Settings
import com.hippo.ehviewer.ads.AdPages
import com.hippo.ehviewer.dao.DownloadInfo
import com.hippo.ehviewer.spider.SpiderDen
import com.hippo.unifile.UniFile
import com.hippo.unifile.openInputStream
import com.hippo.yorozuya.SimpleHandler
import java.io.ByteArrayOutputStream
import java.util.Locale
import kotlin.math.max
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

object LocalGalleryTranslationQueue {
    private const val TAG = "LocalTransQueue"
    private const val CHANNEL_ID = "eh_translate_results"
    private const val MAX_GLOSSARY_SCAN_PAGES = 300
    private const val OCR_BATCH_SIZE = 10
    private const val OCR_MAX_SIDE = 2048
    private const val OCR_JPEG_QUALITY = 85
    private const val OCR_PASSTHROUGH_MAX_BYTES = 512 * 1024
    private val SUPPORTED_EXTS = setOf("jpg", "jpeg", "png", "webp")

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private val apiClient = TranslationApiClient()

    fun enqueue(
        context: Context,
        galleries: List<DownloadInfo>,
        onBatchDone: (() -> Unit)? = null,
    ): Int {
        if (galleries.isEmpty()) return 0
        val appCtx = context.applicationContext
        val snapshot = galleries.toList()
        scope.launch {
            mutex.withLock {
                var okGalleries = 0
                var failGalleries = 0
                var totalTranslatedPages = 0
                var totalGlossaryTerms = 0
                var lastError: String? = null

                for (info in snapshot) {
                    try {
                        val res = translateOneGallery(info)
                        if (res.ok) {
                            okGalleries++
                            totalTranslatedPages += res.translatedCount
                            totalGlossaryTerms += res.glossaryEntries
                        } else {
                            failGalleries++
                            lastError = res.errorMessage
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (t: Throwable) {
                        failGalleries++
                        lastError = t.message ?: t.javaClass.simpleName
                        Log.w(TAG, "Gallery ${info.gid} translation failed", t)
                    }
                }

                postResultNotification(
                    context = appCtx,
                    requestedCount = snapshot.size,
                    okGalleries = okGalleries,
                    failGalleries = failGalleries,
                    totalTranslatedPages = totalTranslatedPages,
                    totalGlossaryTerms = totalGlossaryTerms,
                    lastError = lastError,
                    singleTitle = snapshot.singleOrNull()?.title,
                )
                onBatchDone?.invoke()
            }
        }
        return snapshot.size
    }

    private suspend fun translateOneGallery(info: DownloadInfo): BatchTranslationResult {
        val serverUrl = Settings.translationServerUrl
        if (serverUrl.isBlank()) {
            return BatchTranslationResult(
                ok = false,
                glossaryEntries = 0,
                translatedCount = 0,
                notextCount = 0,
                errorCount = 1,
                errorMessage = "Server URL is blank",
            )
        }
        val galleryDir = SpiderDen.getGalleryDownloadDir(info.gid)
            ?: return BatchTranslationResult(
                ok = false,
                glossaryEntries = 0,
                translatedCount = 0,
                notextCount = 0,
                errorCount = 1,
                errorMessage = "Download directory not found",
            )

        val pageFiles = collectLocalPageFiles(galleryDir, info.gid)
        if (pageFiles.isEmpty()) {
            return BatchTranslationResult(
                ok = false,
                glossaryEntries = 0,
                translatedCount = 0,
                notextCount = 0,
                errorCount = 1,
                errorMessage = "No local images found",
            )
        }

        val token = Settings.translationServerToken
        val galleryId = "eh-${info.gid}"

        // Step 1: Streaming batch OCR (0 sampling up to 300 pages) + single A -> B -> A finalize
        val scanTargets = if (pageFiles.size <= MAX_GLOSSARY_SCAN_PAGES) {
            pageFiles
        } else {
            sampleEvenly(pageFiles, MAX_GLOSSARY_SCAN_PAGES)
        }
        var ocrOkPages = 0
        val batches = scanTargets.chunked(OCR_BATCH_SIZE)
        for ((batchIdx, batch) in batches.withIndex()) {
            val batchPages = ArrayList<Pair<String, ByteArray>>(batch.size)
            for ((idx, file, ext) in batch) {
                val rawBytes = runCatching { file.openInputStream().use { it.readBytes() } }.getOrNull() ?: continue
                if (TranslationPolicy.isGif(ext, rawBytes)) continue
                val (ocrBytes, ocrExt) = prepareImageForOcr(rawBytes, ext)
                batchPages.add("page_$idx.$ocrExt" to ocrBytes)
            }
            if (batchPages.isEmpty()) continue
            try {
                val batchRes = apiClient.ocrGlossaryBatch(
                    serverUrl = serverUrl,
                    token = token,
                    galleryId = galleryId,
                    pages = batchPages,
                    reset = batchIdx == 0,
                    totalPages = scanTargets.size,
                )
                if (batchRes.ok) {
                    ocrOkPages += batchRes.batchPages
                } else {
                    Log.w(TAG, "Glossary OCR batch $batchIdx failed for $galleryId: ${batchRes.rawError}")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Glossary OCR batch $batchIdx error for $galleryId (continuing)", e)
            }
        }

        var glossaryVersion = ""
        var glossaryEntriesCount = 0
        if (ocrOkPages > 0) {
            try {
                val glossaryRes = apiClient.finalizeGalleryGlossary(
                    serverUrl = serverUrl,
                    token = token,
                    galleryId = galleryId,
                    sourceLang = "ja",
                    targetLang = "zh-CN",
                    overwrite = true,
                    mode = "aba",
                )
                if (glossaryRes.ok) {
                    glossaryVersion = glossaryRes.version
                        .trim()
                        .takeIf { it.isNotEmpty() && !it.equals("none", ignoreCase = true) }
                        .orEmpty()
                    glossaryEntriesCount = glossaryRes.entriesCount
                } else {
                    Log.w(TAG, "Glossary finalize failed for $galleryId: ${glossaryRes.rawError}")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Glossary finalize error for $galleryId (continuing)", e)
            }
        }

        // Step 2: Translate each page sequentially, bypassing stale server cache, into .translated/
        var translatedCount = 0
        var errorCount = 0
        val notextPages = mutableSetOf<Int>()
        for ((idx, file, ext) in pageFiles) {
            val bytes = runCatching { file.openInputStream().use { it.readBytes() } }.getOrNull() ?: continue
            if (TranslationPolicy.isGif(ext, bytes)) continue
            val contentType = when (ext) {
                "png" -> "image/png"
                "webp" -> "image/webp"
                else -> "image/jpeg"
            }
            val result = apiClient.translatePage(
                serverUrl = serverUrl,
                token = token,
                imageBytes = bytes,
                filename = "page_$idx.$ext",
                contentType = contentType,
                priority = 0,
                sourceLang = "ja",
                targetLang = "zh-CN",
                outputFormat = "webp",
                maxSide = Settings.translationMaxSide,
                bypassCache = true,
                galleryId = galleryId,
            )
            when (result) {
                is TranslationApiClient.TranslateResult.Translated -> {
                    val saved = LocalTranslationStore.saveTranslatedPage(
                        galleryDir = galleryDir,
                        index = idx,
                        bytes = result.bytes,
                        ext = ".webp",
                    )
                    if (saved != null) translatedCount++ else errorCount++
                }
                is TranslationApiClient.TranslateResult.NoText -> notextPages.add(idx)
                is TranslationApiClient.TranslateResult.Error -> {
                    errorCount++
                    Log.w(TAG, "Translate $galleryId page $idx failed (${result.code}): ${result.message}")
                }
            }
        }

        LocalTranslationStore.saveMeta(
            galleryDir = galleryDir,
            meta = LocalTranslationMeta(
                glossaryVersion = glossaryVersion,
                totalPages = pageFiles.size,
                translatedCount = translatedCount,
                notextPages = notextPages,
                updatedAt = System.currentTimeMillis(),
            ),
        )
        return BatchTranslationResult(
            ok = translatedCount > 0 || (errorCount == 0 && notextPages.isNotEmpty()),
            glossaryEntries = glossaryEntriesCount,
            translatedCount = translatedCount,
            notextCount = notextPages.size,
            errorCount = errorCount,
            errorMessage = if (translatedCount == 0 && errorCount > 0) "All pages failed" else null,
        )
    }

    private fun prepareImageForOcr(rawBytes: ByteArray, ext: String): Pair<ByteArray, String> {
        val isJpeg = ext == "jpg" || ext == "jpeg"
        var decoded: Bitmap? = null
        var scaled: Bitmap? = null
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, bounds)
            val width = bounds.outWidth
            val height = bounds.outHeight
            if (width <= 0 || height <= 0) {
                return rawBytes to ext
            }
            val maxDim = max(width, height)
            if (isJpeg && maxDim <= OCR_MAX_SIDE && rawBytes.size <= OCR_PASSTHROUGH_MAX_BYTES) {
                return rawBytes to "jpg"
            }
            var sampleSize = 1
            while ((maxDim / sampleSize) > OCR_MAX_SIDE * 2) {
                sampleSize *= 2
            }
            val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
            decoded = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, decodeOpts)
                ?: return rawBytes to ext
            val decodedMax = max(decoded.width, decoded.height)
            val target = if (decodedMax > OCR_MAX_SIDE) {
                val ratio = OCR_MAX_SIDE.toFloat() / decodedMax.toFloat()
                val newW = (decoded.width * ratio).roundToInt().coerceAtLeast(1)
                val newH = (decoded.height * ratio).roundToInt().coerceAtLeast(1)
                scaled = Bitmap.createScaledBitmap(decoded, newW, newH, true)
                scaled
            } else {
                decoded
            }
            val out = ByteArrayOutputStream()
            val ok = target.compress(Bitmap.CompressFormat.JPEG, OCR_JPEG_QUALITY, out)
            if (ok && out.size() > 0) {
                out.toByteArray() to "jpg"
            } else {
                rawBytes to ext
            }
        } catch (t: Throwable) {
            Log.w(TAG, "OCR downscale failed; falling back to raw bytes", t)
            rawBytes to ext
        } finally {
            if (scaled != null && scaled !== decoded) {
                scaled.recycle()
            }
            decoded?.recycle()
        }
    }

    private fun <T> sampleEvenly(items: List<T>, maxCount: Int): List<T> {
        if (items.size <= maxCount) return items
        val step = (items.size - 1).toDouble() / (maxCount - 1).coerceAtLeast(1)
        return (0 until maxCount).map { i ->
            items[(i * step).toInt().coerceIn(0, items.lastIndex)]
        }.distinct()
    }

    private fun collectLocalPageFiles(
        galleryDir: UniFile,
        gid: Long,
    ): List<Triple<Int, UniFile, String>> {
        val numeric = ArrayList<Triple<Int, UniFile, String>>()
        val fallback = ArrayList<Pair<UniFile, String>>()
        val files = galleryDir.listFiles() ?: return numeric
        for (file in files) {
            if (!file.isFile) continue
            val name = file.name ?: continue
            val dot = name.lastIndexOf('.')
            if (dot <= 0) continue
            val stem = name.substring(0, dot)
            val ext = name.substring(dot + 1).lowercase(Locale.ROOT)
            if (ext !in SUPPORTED_EXTS) continue
            fallback.add(file to ext)
            val pageNum = stem.toIntOrNull() ?: continue
            val index = pageNum - 1
            if (index < 0 || AdPages.isAd(gid, index)) continue
            numeric.add(Triple(index, file, ext))
        }
        if (numeric.isNotEmpty()) {
            numeric.sortBy { it.first }
            return numeric
        }
        fallback.sortBy { it.first.name?.lowercase(Locale.ROOT).orEmpty() }
        return fallback.mapIndexedNotNull { idx, (file, ext) ->
            if (AdPages.isAd(gid, idx)) null else Triple(idx, file, ext)
        }
    }

    private fun postResultNotification(
        context: Context,
        requestedCount: Int,
        okGalleries: Int,
        failGalleries: Int,
        totalTranslatedPages: Int,
        totalGlossaryTerms: Int,
        lastError: String?,
        singleTitle: String?,
    ) {
        val title = if (failGalleries == 0) {
            context.getString(R.string.translation_notif_success_title)
        } else if (okGalleries == 0) {
            context.getString(R.string.translation_notif_failed_title)
        } else {
            context.getString(R.string.translation_notif_partial_title)
        }
        val text = if (requestedCount == 1 && singleTitle != null) {
            if (okGalleries == 1) {
                context.getString(
                    R.string.translation_notif_single_ok,
                    singleTitle,
                    totalTranslatedPages,
                    totalGlossaryTerms,
                )
            } else {
                context.getString(
                    R.string.translation_notif_single_fail,
                    singleTitle,
                    lastError ?: "unknown",
                )
            }
        } else {
            context.getString(
                R.string.translation_notif_batch,
                okGalleries,
                failGalleries,
                totalTranslatedPages,
            )
        }

        // Always show a visible Toast even if notification permission is disabled.
        SimpleHandler.getInstance().post {
            runCatching {
                Toast.makeText(context, "$title：$text", Toast.LENGTH_LONG).show()
            }
        }

        runCatching {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    context.getString(R.string.translation_notif_channel),
                    NotificationManager.IMPORTANCE_DEFAULT,
                )
                nm.createNotificationChannel(channel)
            }
            val notif = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.v_translate_x24)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setAutoCancel(true)
                .build()
            nm.notify((System.currentTimeMillis() and 0x7FFFFFFF).toInt(), notif)
        }.onFailure {
            Log.w(TAG, "Failed to post translation notification", it)
        }
    }
}
