package com.hippo.ehviewer.tags

import com.hippo.ehviewer.dao.DownloadInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AuthorResolverTest {
    private val lookup = AuthorResolver.TagLookup { prefix, candidate ->
        val norm = candidate.replace(" ", "").lowercase()
        when (prefix) {
            "a" -> when (norm) {
                "mizuryukei", "水龍敬" -> "mizuryu kei"
                "asagirigen" -> "asagiri gen"
                "毎日エンゼル", "mainichiangel" -> "mainichi angel"
                else -> null
            }
            "g" -> when (norm) {
                "circlesky" -> "circle sky"
                else -> null
            }
            else -> null
        }
    }

    @Test fun parsesGroupArtistAndIgnoresEventPrefixes() {
        val p1 = AuthorResolver.parseTitle("(C97) [Circle Sky (Mizuryu Kei)] Sample Title")
        assertEquals("Circle Sky", p1.group)
        assertEquals("Mizuryu Kei", p1.artist)

        val p2 = AuthorResolver.parseTitle("(COMIC1☆16) (同人誌) [水龍敬] Another Title")
        assertNull(p2.group)
        assertEquals("水龍敬", p2.artist)
    }

    @Test fun resolvesTagsFirstThenSkipsDecoyBracketsAndPreservesCase() {
        val byTag = AuthorResolver.resolve(
            artistTags = listOf("mizuryu kei"),
            groupTags = listOf("circle sky"),
            title = "[Circle Sky (Mizuryu Kei)] Title",
            titleJpn = null,
            lookup = lookup,
        )
        assertEquals("mizuryu kei", byTag.authorKey)
        assertEquals("Mizuryu Kei", byTag.artist)
        assertEquals("tag", byTag.source)

        val byTitleGroupArtist = AuthorResolver.resolve(
            artistTags = emptyList(),
            groupTags = emptyList(),
            title = "(C97) [CircleSky(Mizuryu Kei)] Title",
            titleJpn = null,
            lookup = lookup,
        )
        assertEquals("mizuryu kei", byTitleGroupArtist.authorKey)
        assertEquals("Mizuryu Kei", byTitleGroupArtist.artist)
        assertEquals("circle sky", byTitleGroupArtist.groupName)
        assertEquals("title", byTitleGroupArtist.source)

        val decoyBracket = AuthorResolver.resolve(
            artistTags = emptyList(),
            groupTags = emptyList(),
            title = "[禁漫漢化組](C106)[毎日エンゼル] Sample",
            titleJpn = null,
            lookup = lookup,
        )
        assertEquals("mainichi angel", decoyBracket.authorKey)
        assertEquals("毎日エンゼル", decoyBracket.artist)
        assertEquals("title", decoyBracket.source)

        val unmatchedFallback = AuthorResolver.resolve(
            artistTags = emptyList(),
            groupTags = emptyList(),
            title = "[UnmatchedGroup(UnmatchedArtist)] [Second] Unmatched Gallery",
            titleJpn = null,
            lookup = lookup,
        )
        assertEquals("unmatchedartist", unmatchedFallback.authorKey)
        assertEquals("UnmatchedArtist", unmatchedFallback.artist)
        assertEquals("UnmatchedGroup", unmatchedFallback.groupName)
        assertEquals("title", unmatchedFallback.source)

        val blacklistedAll = AuthorResolver.resolve(
            artistTags = emptyList(),
            groupTags = emptyList(),
            title = "[禁漫漢化組] Unmatched Gallery",
            titleJpn = null,
            lookup = lookup,
            blacklist = setOf("禁漫漢化組"),
        )
        assertEquals("", blacklistedAll.authorKey)
        assertEquals("none", blacklistedAll.source)

        val blacklistedSkippedToFallback = AuthorResolver.resolve(
            artistTags = emptyList(),
            groupTags = emptyList(),
            title = "[禁漫漢化組] [UnmatchedSolo] Gallery",
            titleJpn = null,
            lookup = lookup,
            blacklist = setOf("禁漫漢化組"),
        )
        assertEquals("unmatchedsolo", blacklistedSkippedToFallback.authorKey)
        assertEquals("UnmatchedSolo", blacklistedSkippedToFallback.artist)
        assertEquals("title", blacklistedSkippedToFallback.source)

        val byTitleSingleGroup = AuthorResolver.resolve(
            artistTags = emptyList(),
            groupTags = emptyList(),
            title = "[Circle Sky] Title",
            titleJpn = null,
            lookup = lookup,
        )
        assertEquals("circle sky", byTitleSingleGroup.authorKey)
        assertEquals("Circle Sky", byTitleSingleGroup.groupName)
    }

    @Test fun coverSelectionPrefersHighestRatingThenFirstWhenUnrated() {
        val unrated1 = DownloadInfo().apply {
            gid = 1
            rating = -1f
        }
        val unrated2 = DownloadInfo().apply {
            gid = 2
            rating = -1f
        }
        val ratedHigh = DownloadInfo().apply {
            gid = 3
            rating = 4.8f
        }
        val ratedLow = DownloadInfo().apply {
            gid = 4
            rating = 3.2f
        }

        assertEquals(3L, AuthorIndex.selectCover(listOf(unrated1, ratedLow, ratedHigh)).gid)
        assertEquals(1L, AuthorIndex.selectCover(listOf(unrated1, unrated2)).gid)
    }

    @Test fun similarityClusteringGroupsSeriesAndVersionsAdjacent() {
        val g1 = DownloadInfo().apply {
            gid = 101
            title = "[Circle A] Blue Sky Story Vol.1 [Chinese]"
            time = 1000L
        }
        val other = DownloadInfo().apply {
            gid = 102
            title = "[Circle B] Completely Different Work"
            time = 2000L
        }
        val g2 = DownloadInfo().apply {
            gid = 103
            title = "[Circle A] Blue Sky Story Vol.2 [Digital]"
            time = 3000L
        }
        val clustered = AuthorIndex.clusterBySimilarity(listOf(g1, other, g2)) { it.title.orEmpty() }
        val idx1 = clustered.indexOfFirst { it.gid == 101L }
        val idx2 = clustered.indexOfFirst { it.gid == 103L }
        assertEquals(1, kotlin.math.abs(idx1 - idx2))
    }

    @Test fun weightedScoreBalancesQualityOverExcessiveQuantity() {
        val highQualityFew = (1..3).map {
            DownloadInfo().apply {
                gid = it.toLong()
                rating = 4.9f
            }
        }
        val lowQualityMany = (10..50).map {
            DownloadInfo().apply {
                gid = it.toLong()
                rating = 1.5f
            }
        }
        assertEquals(
            true,
            AuthorIndex.weightedScore(highQualityFew) > AuthorIndex.weightedScore(lowQualityMany),
        )
    }

    @Test fun uploaderWeightedScorePenalizesAdsAndRewardsVolume() {
        val cleanActive = (1..20).map {
            DownloadInfo().apply {
                gid = it.toLong()
                rating = 4.0f
            }
        }
        val adHeavy = (101..120).map {
            DownloadInfo().apply {
                gid = it.toLong()
                rating = 4.5f
            }
        }
        val cleanScore = AuthorIndex.uploaderWeightedScore(cleanActive) { false }
        val adScore = AuthorIndex.uploaderWeightedScore(adHeavy) { gid -> gid in 101L..103L }
        assertEquals(true, cleanScore > adScore + 100.0)
    }
}
