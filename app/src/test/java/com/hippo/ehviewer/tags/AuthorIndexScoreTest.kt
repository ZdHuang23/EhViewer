package com.hippo.ehviewer.tags

import com.hippo.ehviewer.dao.DownloadInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AuthorIndexScoreTest {
    private fun info(gid: Long, title: String, rating: Float = -1f): DownloadInfo = DownloadInfo().apply {
        this.gid = gid
        this.title = title
        this.rating = rating
    }

    @Test fun selectCoverPrefersRatedWhenOpenCountsEqual() {
        val unrated = info(1L, "A", rating = -1f)
        val rated = info(2L, "B", rating = 4.5f)
        val highRated = info(3L, "C", rating = 4.9f)
        assertEquals(highRated, AuthorIndex.selectCover(listOf(unrated, rated, highRated)))
    }

    @Test fun uploaderWeightedScoreAppliesAdPenalty() {
        val clean = listOf(info(1L, "G1", 4.0f), info(2L, "G2", 4.0f))
        val withAds = listOf(info(1L, "G1", 4.0f), info(2L, "G2", 4.0f))
        val cleanScore = AuthorIndex.uploaderWeightedScore(clean, hasAd = { false }, openCountOf = { 0 }, isStarredOf = { false })
        val adScore = AuthorIndex.uploaderWeightedScore(withAds, hasAd = { it == 2L }, openCountOf = { 0 }, isStarredOf = { false })
        assertTrue(cleanScore - adScore >= 39.9)
    }

    @Test fun clusterBySimilarityGroupsSameSeriesVolumes() {
        val g1 = info(1L, "[Author] Series Title Vol. 1 [Chinese]")
        val g2 = info(2L, "[Author] Series Title Vol. 2 [Chinese]")
        val g3 = info(3L, "[Author] Completely Different Work")
        val clustered = AuthorIndex.clusterBySimilarity(listOf(g3, g1, g2)) { it.title }
        assertEquals(3, clustered.size)
        val idx1 = clustered.indexOf(g1)
        val idx2 = clustered.indexOf(g2)
        assertEquals(1, kotlin.math.abs(idx1 - idx2))
    }
}
