package com.hippo.ehviewer.translate

import com.hippo.ehviewer.client.data.GalleryInfo
import java.util.Locale

object TranslationPolicy {
    private val EXCLUDED_TAGS = setOf(
        "language:chinese",
        "language:translated",
        "language:speechless",
        "language:text cleaned",
    )

    private val GIF87A = "GIF87a".toByteArray(Charsets.US_ASCII)
    private val GIF89A = "GIF89a".toByteArray(Charsets.US_ASCII)

    fun shouldAutoTranslate(galleryInfo: GalleryInfo?): Boolean {
        if (galleryInfo == null) return false
        val lang = galleryInfo.simpleLanguage
        if (lang != null && lang != "JA") return false
        val tags = galleryInfo.simpleTags ?: return true
        return tags.none { it.trim().lowercase(Locale.ROOT) in EXCLUDED_TAGS }
    }

    fun isGif(extension: String?, bytes: ByteArray): Boolean {
        if (extension?.trimStart('.')?.equals("gif", ignoreCase = true) == true) {
            return true
        }
        if (bytes.size >= 6) {
            val is87a = GIF87A.indices.all { bytes[it] == GIF87A[it] }
            val is89a = GIF89A.indices.all { bytes[it] == GIF89A[it] }
            if (is87a || is89a) return true
        }
        return false
    }
}
