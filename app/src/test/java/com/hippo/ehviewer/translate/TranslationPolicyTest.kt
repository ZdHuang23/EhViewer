package com.hippo.ehviewer.translate

import com.hippo.ehviewer.client.data.BaseGalleryInfo
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TranslationPolicyTest {
    @Test
    fun returnsFalseForNullGalleryInfo() {
        assertFalse(TranslationPolicy.shouldAutoTranslate(null))
    }

    @Test
    fun returnsTrueForJapaneseOrUnspecifiedLanguageWithoutExcludedTags() {
        assertTrue(TranslationPolicy.shouldAutoTranslate(BaseGalleryInfo(simpleLanguage = null)))
        assertTrue(TranslationPolicy.shouldAutoTranslate(BaseGalleryInfo(simpleLanguage = "JA")))
        assertTrue(
            TranslationPolicy.shouldAutoTranslate(
                BaseGalleryInfo(
                    simpleLanguage = "JA",
                    simpleTags = arrayOf("female:glasses", "parody:original"),
                ),
            ),
        )
    }

    @Test
    fun returnsFalseForNonJapaneseLanguage() {
        assertFalse(TranslationPolicy.shouldAutoTranslate(BaseGalleryInfo(simpleLanguage = "EN")))
        assertFalse(TranslationPolicy.shouldAutoTranslate(BaseGalleryInfo(simpleLanguage = "ZH")))
        assertFalse(TranslationPolicy.shouldAutoTranslate(BaseGalleryInfo(simpleLanguage = "ja")))
    }

    @Test
    fun excludesTranslatedChineseSpeechlessAndTextCleanedTagsCaseInsensitively() {
        val excluded = listOf(
            "language:chinese",
            "Language:Chinese",
            "LANGUAGE:TRANSLATED",
            "language:speechless",
            "  Language:Text Cleaned  ",
        )
        for (tag in excluded) {
            val info = BaseGalleryInfo(
                simpleLanguage = null,
                simpleTags = arrayOf("other:tag", tag),
            )
            assertFalse("Expected tag '$tag' to be excluded", TranslationPolicy.shouldAutoTranslate(info))
        }
    }

    @Test
    fun detectsGifByExtensionAndMagicBytes() {
        val empty = ByteArray(0)
        assertTrue(TranslationPolicy.isGif("gif", empty))
        assertTrue(TranslationPolicy.isGif(".GIF", empty))
        assertFalse(TranslationPolicy.isGif("jpg", empty))
        assertFalse(TranslationPolicy.isGif(null, "GIF87".toByteArray(Charsets.US_ASCII)))

        assertTrue(TranslationPolicy.isGif("jpg", "GIF87a1234".toByteArray(Charsets.US_ASCII)))
        assertTrue(TranslationPolicy.isGif(null, "GIF89a\u0001\u0000".toByteArray(Charsets.US_ASCII)))
        assertFalse(TranslationPolicy.isGif("png", byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A)))
    }
}
