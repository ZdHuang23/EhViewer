package com.hippo.ehviewer.translate

import android.util.Log
import com.hippo.ehviewer.Settings
import com.hippo.ehviewer.client.data.GalleryInfo
import com.hippo.unifile.UniFile
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class BatchTranslationProgress(
    val stage: String,
    val current: Int,
    val total: Int,
)

data class BatchTranslationResult(
    val ok: Boolean,
    val glossaryEntries: Int,
    val translatedCount: Int,
    val notextCount: Int,
    val errorCount: Int,
    val errorMessage: String? = null,
)

class PageTranslationController(
    private val galleryInfo: GalleryInfo,
    private val galleryDirProvider: () -> UniFile?,
    private val isAdPage: (Int) -> Boolean,
    private val readOriginalBytes: (Int) -> Pair<ByteArray, String>?,
    private val apiClient: TranslationApiClient = TranslationApiClient(),
    private val sourceLang: String = DEFAULT_SOURCE_LANG,
    private val targetLang: String = DEFAULT_TARGET_LANG,
    private val outputFormat: String = DEFAULT_OUTPUT_FORMAT,
) {
    val isConfigured: Boolean
        get() = Settings.translationServerUrl.isNotBlank()

    val hasLocalGallery: Boolean
        get() = galleryDirProvider() != null

    val hasTranslatedPages: Boolean
        get() = galleryDirProvider()?.let { LocalTranslationStore.hasTranslatedPages(it) } == true

    @Volatile
    var isShowingTranslated: Boolean = hasTranslatedPages && Settings.preferTranslatedGallery
        private set

    fun getTranslatedFile(index: Int): UniFile? {
        if (!isShowingTranslated || isAdPage(index)) return null
        val dir = galleryDirProvider() ?: return null
        return LocalTranslationStore.getTranslatedFile(dir, index)
    }

    fun toggleShowTranslated(): Boolean {
        val next = if (isShowingTranslated) false else hasTranslatedPages
        isShowingTranslated = next
        Settings.putPreferTranslatedGallery(next)
        return next
    }

    fun setShowingTranslated(enabled: Boolean): Boolean {
        Settings.putPreferTranslatedGallery(enabled)
        val next = enabled && hasTranslatedPages
        isShowingTranslated = next
        return next
    }

    suspend fun translateLocalGallery(
        totalPages: Int,
        onProgress: (BatchTranslationProgress) -> Unit,
    ): BatchTranslationResult {
        val serverUrl = Settings.translationServerUrl
        if (serverUrl.isBlank()) {
            return BatchTranslationResult(
                ok = false,
                glossaryEntries = 0,
                translatedCount = 0,
                notextCount = 0,
                errorCount = 0,
                errorMessage = "Server URL is blank",
            )
        }
        val galleryDir = galleryDirProvider()
            ?: return BatchTranslationResult(
                ok = false,
                glossaryEntries = 0,
                translatedCount = 0,
                notextCount = 0,
                errorCount = 0,
                errorMessage = "Gallery is not downloaded locally",
            )
        val galleryId = "eh-${galleryInfo.gid}"
        val token = Settings.translationServerToken

        val collectedForGlossary = withContext(Dispatchers.IO) {
            val list = ArrayList<Pair<String, ByteArray>>()
            for (i in 0 until totalPages) {
                if (list.size >= MAX_GLOSSARY_SCAN_PAGES) break
                if (isAdPage(i)) continue
                val (bytes, ext) = readOriginalBytes(i) ?: continue
                if (TranslationPolicy.isGif(ext, bytes)) continue
                val cleanExt = ext.trimStart('.').lowercase(Locale.ROOT).ifEmpty { "jpg" }
                list.add("page_$i.$cleanExt" to bytes)
            }
            list
        }

        if (collectedForGlossary.isEmpty()) {
            return BatchTranslationResult(
                ok = false,
                glossaryEntries = 0,
                translatedCount = 0,
                notextCount = 0,
                errorCount = 0,
                errorMessage = "No local images found",
            )
        }

        // Step 1: Global glossary unification (A -> B -> A)
        onProgress(BatchTranslationProgress(STAGE_GLOSSARY, 0, collectedForGlossary.size))
        var glossaryVersion = ""
        var glossaryEntriesCount = 0
        try {
            val glossaryRes = apiClient.buildGalleryGlossary(
                serverUrl = serverUrl,
                token = token,
                galleryId = galleryId,
                pages = collectedForGlossary,
                sourceLang = sourceLang,
                targetLang = targetLang,
                maxPages = collectedForGlossary.size.coerceAtMost(MAX_GLOSSARY_SCAN_PAGES),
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
                Log.w(TAG, "Glossary build failed (continuing without glossary): ${glossaryRes.rawError}")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Glossary build error (continuing without glossary)", e)
        }

        // Step 2: Translate each page sequentially and persist into .translated/
        var translatedCount = 0
        var errorCount = 0
        val notextPages = mutableSetOf<Int>()

        for (i in 0 until totalPages) {
            onProgress(BatchTranslationProgress(STAGE_TRANSLATING, i + 1, totalPages))
            if (isAdPage(i)) continue
            val (bytes, ext) = withContext(Dispatchers.IO) { readOriginalBytes(i) } ?: continue
            if (TranslationPolicy.isGif(ext, bytes)) continue
            val cleanExt = ext.trimStart('.').lowercase(Locale.ROOT).ifEmpty { "jpg" }
            val result = apiClient.translatePage(
                serverUrl = serverUrl,
                token = token,
                imageBytes = bytes,
                filename = "page_$i.$cleanExt",
                contentType = mimeTypeForExtension(cleanExt),
                priority = 0,
                sourceLang = sourceLang,
                targetLang = targetLang,
                outputFormat = outputFormat,
                maxSide = Settings.translationMaxSide,
                bypassCache = false,
                galleryId = galleryId,
            )
            when (result) {
                is TranslationApiClient.TranslateResult.Translated -> {
                    val saved = withContext(Dispatchers.IO) {
                        LocalTranslationStore.saveTranslatedPage(
                            galleryDir = galleryDir,
                            index = i,
                            bytes = result.bytes,
                            ext = ".$outputFormat",
                        )
                    }
                    if (saved != null) {
                        translatedCount++
                    } else {
                        errorCount++
                    }
                }
                is TranslationApiClient.TranslateResult.NoText -> {
                    notextPages.add(i)
                }
                is TranslationApiClient.TranslateResult.Error -> {
                    errorCount++
                    Log.w(TAG, "Translate page $i failed (${result.code}): ${result.message}")
                }
            }
        }

        withContext(Dispatchers.IO) {
            LocalTranslationStore.saveMeta(
                galleryDir = galleryDir,
                meta = LocalTranslationMeta(
                    glossaryVersion = glossaryVersion,
                    totalPages = totalPages,
                    translatedCount = translatedCount,
                    notextPages = notextPages,
                    updatedAt = System.currentTimeMillis(),
                ),
            )
        }
        if (translatedCount > 0) {
            isShowingTranslated = true
        }
        return BatchTranslationResult(
            ok = translatedCount > 0 || (errorCount == 0 && notextPages.isNotEmpty()),
            glossaryEntries = glossaryEntriesCount,
            translatedCount = translatedCount,
            notextCount = notextPages.size,
            errorCount = errorCount,
            errorMessage = if (translatedCount == 0 && errorCount > 0) "All pages failed to translate" else null,
        )
    }

    suspend fun retranslatePage(index: Int): Boolean {
        val serverUrl = Settings.translationServerUrl
        val galleryDir = galleryDirProvider() ?: return false
        if (serverUrl.isBlank() || isAdPage(index)) return false
        val (bytes, ext) = withContext(Dispatchers.IO) { readOriginalBytes(index) } ?: return false
        if (TranslationPolicy.isGif(ext, bytes)) return false
        val cleanExt = ext.trimStart('.').lowercase(Locale.ROOT).ifEmpty { "jpg" }
        val result = apiClient.translatePage(
            serverUrl = serverUrl,
            token = Settings.translationServerToken,
            imageBytes = bytes,
            filename = "page_$index.$cleanExt",
            contentType = mimeTypeForExtension(cleanExt),
            priority = 0,
            sourceLang = sourceLang,
            targetLang = targetLang,
            outputFormat = outputFormat,
            maxSide = Settings.translationMaxSide,
            bypassCache = true,
            galleryId = "eh-${galleryInfo.gid}",
        )
        return when (result) {
            is TranslationApiClient.TranslateResult.Translated -> {
                val saved = withContext(Dispatchers.IO) {
                    LocalTranslationStore.saveTranslatedPage(galleryDir, index, result.bytes, ".$outputFormat")
                } != null
                if (saved) isShowingTranslated = true
                saved
            }
            else -> false
        }
    }

    fun clearTranslatedPages(): Boolean {
        val dir = galleryDirProvider() ?: return false
        val cleared = LocalTranslationStore.clear(dir)
        isShowingTranslated = false
        return cleared
    }

    companion object {
        private const val TAG = "PageTranslationCtrl"
        private const val DEFAULT_SOURCE_LANG = "ja"
        private const val DEFAULT_TARGET_LANG = "zh-CN"
        private const val DEFAULT_OUTPUT_FORMAT = "webp"
        private const val MAX_GLOSSARY_SCAN_PAGES = 300
        const val STAGE_GLOSSARY = "glossary"
        const val STAGE_TRANSLATING = "translating"

        private fun mimeTypeForExtension(ext: String): String = when (ext.lowercase(Locale.ROOT)) {
            "png" -> "image/png"
            "webp" -> "image/webp"
            else -> "image/jpeg"
        }
    }
}
