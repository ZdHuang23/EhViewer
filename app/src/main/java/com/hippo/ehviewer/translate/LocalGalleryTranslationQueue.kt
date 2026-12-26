package com.hippo.ehviewer.translate

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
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
import java.util.Locale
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
    private const val MAX_GLOSSARY_SCAN_PAGES = 25
    private const val MAX_GLOSSARY_PAYLOAD_BYTES = 20L * 1024L * 1024L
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

        // Step 1: Sample up to 25 pages (max 20 MB) for glossary unification (A -> B -> A)
        val sampledForGlossary = sampleEvenly(pageFiles, MAX_GLOSSARY_SCAN_PAGES)
        val glossaryPages = ArrayList<Pair<String, ByteArray>>()
        var glossaryPayloadBytes = 0L
        for ((idx, file, ext) in sampledForGlossary) {
            val bytes = runCatching { file.openInputStream().use { it.readBytes() } }.getOrNull() ?: continue
            if (TranslationPolicy.isGif(ext, bytes)) continue
            if (glossaryPages.isNotEmpty() && glossaryPayloadBytes + bytes.size > MAX_GLOSSARY_PAYLOAD_BYTES) {
                break
            }
            glossaryPages.add("page_$idx.$ext" to bytes)
            glossaryPayloadBytes += bytes.size
        }

        var glossaryVersion = ""
        var glossaryEntriesCount = 0
        if (glossaryPages.isNotEmpty()) {
            try {
                val glossaryRes = apiClient.buildGalleryGlossary(
                    serverUrl = serverUrl,
                    token = token,
                    galleryId = galleryId,
                    pages = glossaryPages,
                    sourceLang = "ja",
                    targetLang = "zh-CN",
                    maxPages = glossaryPages.size.coerceAtMost(MAX_GLOSSARY_SCAN_PAGES),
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
                    Log.w(TAG, "Glossary build failed for $galleryId: ${glossaryRes.rawError}")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Glossary build error for $galleryId (continuing)", e)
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
