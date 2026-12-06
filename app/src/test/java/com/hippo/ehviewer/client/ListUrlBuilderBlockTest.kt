package com.hippo.ehviewer.client

import com.hippo.ehviewer.client.data.BaseGalleryInfo
import com.hippo.ehviewer.client.data.ListUrlBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ListUrlBuilderBlockTest {
    @Test fun formatBlockExcludeQuotesMultiWordNamespacedTags() {
        assertEquals("-futanari\$", ListUrlBuilder.formatBlockExclude("futanari\$"))
        assertEquals("-\"big breasts\"", ListUrlBuilder.formatBlockExclude("big breasts"))
        assertEquals("-female:futanari", ListUrlBuilder.formatBlockExclude("female:futanari"))
        assertEquals("-female:\"big breasts\"", ListUrlBuilder.formatBlockExclude("female:big breasts"))
        assertEquals("-female:\"big breasts\$\"", ListUrlBuilder.formatBlockExclude("female:big breasts$"))
    }

    @Test fun matchesLanguageFilterRecognizesChineseTagsAndSimpleLanguage() {
        val taggedZh = BaseGalleryInfo().apply {
            simpleLanguage = null
            simpleTags = arrayOf("language:chinese", "artist:foo")
        }
        val taggedEn = BaseGalleryInfo().apply {
            simpleLanguage = "EN"
            simpleTags = arrayOf("language:english")
        }
        assertFalse(EhEngine.matchesLanguageFilter(taggedZh, 1))
        assertTrue(EhEngine.matchesLanguageFilter(taggedEn, 1))
        assertTrue(EhEngine.matchesLanguageFilter(taggedEn, 2))
        assertFalse(EhEngine.matchesLanguageFilter(taggedZh, 2))
    }

    @Test fun matchesSearchBlocklistMatchesTitleAndTags() {
        val gi = BaseGalleryInfo().apply {
            title = "Sample Gallery"
            simpleTags = arrayOf("female:futanari")
        }
        assertTrue(EhEngine.matchesSearchBlocklist(gi, listOf("futanari")))
        assertTrue(EhEngine.matchesSearchBlocklist(gi, listOf("sample")))
        assertFalse(EhEngine.matchesSearchBlocklist(gi, listOf("yaoi")))
    }
}
