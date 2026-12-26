package com.hippo.ehviewer.translate

import android.util.Log
import com.hippo.ehviewer.Settings
import com.hippo.ehviewer.client.data.GalleryInfo
import java.io.File
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

class PageTranslationController(
    private val galleryInfo: GalleryInfo,
    private val cache: TranslationDiskCache,
    private val apiClient: TranslationApiClient = TranslationApiClient(),
    private val isAdPage: (Int) -> Boolean,
    private val readOriginalBytes: (Int) -> Pair<ByteArray, String>?,
    private val onTranslatedReady: (Int, File) -> Unit,
    private val sourceLang: String = DEFAULT_SOURCE_LANG,
    private val targetLang: String = DEFAULT_TARGET_LANG,
    private val outputFormat: String = DEFAULT_OUTPUT_FORMAT,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val semaphore = Semaphore(MAX_CONCURRENT_REQUESTS)
    private val jobsLock = Any()
    private val inFlightJobs = hashMapOf<Int, Job>()

    val isConfigured: Boolean
        get() = Settings.translationServerUrl.isNotBlank()

    @Volatile
    var isShowingTranslated: Boolean = Settings.autoTranslateEnabled &&
        isConfigured &&
        TranslationPolicy.shouldAutoTranslate(galleryInfo)
        private set

    @Volatile
    var glossaryVersion: String = ""
        private set

    private fun currentProfileHash(): String = TranslationDiskCache.sha256("$sourceLang|$targetLang|$outputFormat|${Settings.translationMaxSide}|$glossaryVersion")

    private fun updateGlossaryVersionFromHeader(rawVersion: String?): Boolean {
        val trimmed = rawVersion?.trim() ?: return false
        if (trimmed.isEmpty()) return false
        val next = if (trimmed.equals("none", ignoreCase = true)) "" else trimmed
        if (next == glossaryVersion) return false
        glossaryVersion = next
        return true
    }

    private fun buildCacheKey(index: Int, bytes: ByteArray): String = "${galleryInfo.gid}|$index|${TranslationDiskCache.sha256(bytes)}"

    /**
     * Checks disk cache synchronously for a translated page.
     * If found and showing translated, returns the cached file immediately.
     * Otherwise launches background translation (if not `.notext` or already in flight) and returns null.
     */
    fun onOriginalPageReady(index: Int, isCurrent: Boolean): File? {
        if (!isShowingTranslated || !isConfigured || isAdPage(index)) return null
        val (bytes, ext) = readOriginalBytes(index) ?: return null
        if (TranslationPolicy.isGif(ext, bytes)) return null

        val profileHash = currentProfileHash()
        val cacheKey = buildCacheKey(index, bytes)
        cache.getTranslatedFile(cacheKey, profileHash, outputFormat)?.let { return it }
        if (cache.isNoText(cacheKey, profileHash)) return null

        launchTranslation(
            index = index,
            bytes = bytes,
            ext = ext,
            cacheKey = cacheKey,
            profileHash = profileHash,
            priority = if (isCurrent) PRIORITY_HIGH else PRIORITY_PREFETCH,
            bypassCache = false,
            replaceExistingJob = false,
        )
        return null
    }

    fun prefetch(pages: List<Int>) {
        if (!isShowingTranslated || !isConfigured || pages.isEmpty()) return
        scope.launch {
            for (index in pages) {
                if (!isShowingTranslated) break
                onOriginalPageReady(index, isCurrent = false)
            }
        }
    }

    fun toggleShowTranslated(): Boolean {
        val next = if (isShowingTranslated) {
            false
        } else {
            isConfigured
        }
        isShowingTranslated = next
        if (!next) {
            cancelAllJobs()
        }
        return next
    }

    fun retranslatePage(index: Int) {
        if (!isConfigured || isAdPage(index)) return
        isShowingTranslated = true
        scope.launch {
            val (bytes, ext) = readOriginalBytes(index) ?: return@launch
            if (TranslationPolicy.isGif(ext, bytes)) return@launch
            val profileHash = currentProfileHash()
            val cacheKey = buildCacheKey(index, bytes)
            cache.remove(cacheKey, profileHash, outputFormat)
            launchTranslation(
                index = index,
                bytes = bytes,
                ext = ext,
                cacheKey = cacheKey,
                profileHash = profileHash,
                priority = PRIORITY_HIGH,
                bypassCache = true,
                replaceExistingJob = true,
            )
        }
    }

    suspend fun buildGalleryGlossary(
        totalPages: Int,
        maxScanPages: Int = DEFAULT_GLOSSARY_SCAN_PAGES,
    ): TranslationApiClient.GlossaryBuildResult {
        val galleryId = "eh-${galleryInfo.gid}"
        val serverUrl = Settings.translationServerUrl
        if (serverUrl.isBlank()) {
            return TranslationApiClient.GlossaryBuildResult(
                ok = false,
                galleryId = galleryId,
                version = "",
                pagesScanned = 0,
                entriesCount = 0,
                elapsedMs = 0L,
                entries = emptyList(),
                rawError = "Server URL is blank",
            )
        }
        val limit = maxScanPages.coerceAtLeast(1)
        val pages = withContext(Dispatchers.IO) {
            val collected = ArrayList<Pair<String, ByteArray>>()
            for (i in 0 until totalPages) {
                if (collected.size >= limit) break
                if (isAdPage(i)) continue
                val (bytes, ext) = readOriginalBytes(i) ?: continue
                if (TranslationPolicy.isGif(ext, bytes)) continue
                val cleanExt = ext.trimStart('.').lowercase(Locale.ROOT).ifEmpty { "jpg" }
                collected.add("page_$i.$cleanExt" to bytes)
            }
            collected
        }
        if (pages.isEmpty()) {
            return TranslationApiClient.GlossaryBuildResult(
                ok = false,
                galleryId = galleryId,
                version = "",
                pagesScanned = 0,
                entriesCount = 0,
                elapsedMs = 0L,
                entries = emptyList(),
                rawError = "No local cached/downloaded pages available",
            )
        }
        val result = apiClient.buildGalleryGlossary(
            serverUrl = serverUrl,
            token = Settings.translationServerToken,
            galleryId = galleryId,
            pages = pages,
            sourceLang = sourceLang,
            targetLang = targetLang,
            maxPages = limit,
            overwrite = true,
        )
        if (result.ok) {
            val nextVersion = result.version
                .trim()
                .takeIf { it.isNotEmpty() && !it.equals("none", ignoreCase = true) }
                .orEmpty()
            glossaryVersion = nextVersion
            cancelAllJobs()
            isShowingTranslated = true
        }
        return result
    }

    fun cancel(index: Int) {
        synchronized(jobsLock) {
            inFlightJobs.remove(index)?.cancel()
        }
    }

    fun stop() {
        cancelAllJobs()
        scope.cancel()
    }

    private fun cancelAllJobs() {
        synchronized(jobsLock) {
            inFlightJobs.values.forEach { it.cancel() }
            inFlightJobs.clear()
        }
    }

    private fun launchTranslation(
        index: Int,
        bytes: ByteArray,
        ext: String,
        cacheKey: String,
        profileHash: String,
        priority: Int,
        bypassCache: Boolean,
        replaceExistingJob: Boolean,
    ) {
        synchronized(jobsLock) {
            val existing = inFlightJobs[index]
            if (existing?.isActive == true) {
                if (!replaceExistingJob) return
                existing.cancel()
            }
            val job = scope.launch {
                try {
                    semaphore.withPermit {
                        if (!isShowingTranslated || isAdPage(index)) return@withPermit
                        val serverUrl = Settings.translationServerUrl
                        if (serverUrl.isBlank()) return@withPermit
                        val cleanExt = ext.trimStart('.').lowercase(Locale.ROOT).ifEmpty { "jpg" }
                        val filename = "page_$index.$cleanExt"
                        val contentType = mimeTypeForExtension(cleanExt)
                        val result = apiClient.translatePage(
                            serverUrl = serverUrl,
                            token = Settings.translationServerToken,
                            imageBytes = bytes,
                            filename = filename,
                            contentType = contentType,
                            priority = priority,
                            sourceLang = sourceLang,
                            targetLang = targetLang,
                            outputFormat = outputFormat,
                            maxSide = Settings.translationMaxSide,
                            bypassCache = bypassCache,
                            galleryId = "eh-${galleryInfo.gid}",
                        )
                        when (result) {
                            is TranslationApiClient.TranslateResult.Translated -> {
                                val effectiveProfileHash = if (updateGlossaryVersionFromHeader(result.glossaryVersion)) {
                                    currentProfileHash()
                                } else {
                                    profileHash
                                }
                                val file = cache.putTranslated(cacheKey, effectiveProfileHash, result.bytes, outputFormat)
                                val maxBytes = Settings.translationCacheSizeMb.toLong() * 1024L * 1024L
                                cache.evictIfNeeded(maxBytes)
                                if (isShowingTranslated && !isAdPage(index)) {
                                    onTranslatedReady(index, file)
                                }
                            }
                            is TranslationApiClient.TranslateResult.NoText -> {
                                cache.putNoText(cacheKey, profileHash)
                            }
                            is TranslationApiClient.TranslateResult.Error -> {
                                Log.w(TAG, "Translate page $index failed (${result.code}): ${result.message}")
                            }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "Translate page $index error", e)
                } finally {
                    val currentJob = coroutineContext[Job]
                    synchronized(jobsLock) {
                        if (inFlightJobs[index] === currentJob) {
                            inFlightJobs.remove(index)
                        }
                    }
                }
            }
            inFlightJobs[index] = job
        }
    }

    companion object {
        private const val TAG = "PageTranslationCtrl"
        private const val MAX_CONCURRENT_REQUESTS = 2
        private const val PRIORITY_HIGH = 0
        private const val PRIORITY_PREFETCH = 1
        const val DEFAULT_SOURCE_LANG = "ja"
        const val DEFAULT_TARGET_LANG = "zh-CN"
        const val DEFAULT_OUTPUT_FORMAT = "webp"
        const val DEFAULT_GLOSSARY_SCAN_PAGES = 20

        private fun mimeTypeForExtension(ext: String): String = when (ext.lowercase(Locale.ROOT)) {
            "png" -> "image/png"
            "webp" -> "image/webp"
            "gif" -> "image/gif"
            "jpg", "jpeg" -> "image/jpeg"
            else -> "image/jpeg"
        }
    }
}
