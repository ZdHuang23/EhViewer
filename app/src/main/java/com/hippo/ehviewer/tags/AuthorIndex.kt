package com.hippo.ehviewer.tags

import android.content.Context
import com.hippo.ehviewer.EhDB
import com.hippo.ehviewer.Settings
import com.hippo.ehviewer.client.EhTagDatabase
import com.hippo.ehviewer.client.data.GalleryInfo
import com.hippo.ehviewer.dao.DownloadInfo
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.ln

object AuthorIndex {
    const val SORT_AUTHOR_ASC = 0
    const val SORT_AUTHOR_DESC = 1
    const val SORT_OPEN_FREQ_DESC = 2
    const val SORT_COUNT_DESC = 3
    const val SORT_WEIGHTED_DESC = 4
    const val SORT_RECENT_DESC = 5

    data class AuthorFolder(
        val authorKey: String,
        val displayName: String,
        val galleries: List<DownloadInfo>,
        val cover: DownloadInfo,
        val totalOpens: Int,
        val weightedScore: Double,
        val latestTime: Long,
    )

    private val authors = ConcurrentHashMap<Long, GalleryAuthor>()
    private val openCounts = ConcurrentHashMap<Long, Int>()
    private val lookup = AuthorResolver.TagLookup { prefix, candidate -> EhTagDatabase.findCanonicalTag(prefix, candidate) }

    fun authorKey(info: GalleryInfo): String {
        authors[info.gid]?.let { return it.authorKey }
        return AuthorResolver.resolve(emptyList(), emptyList(), info.title, info.titleJpn, lookup, Settings.authorBlacklistSet()).authorKey
    }

    fun displayName(authorKey: String, galleries: List<DownloadInfo>, fallbackUnknown: String): String {
        if (authorKey.isBlank()) return fallbackUnknown
        val cased = galleries.asSequence()
            .mapNotNull { authors[it.gid]?.let { row -> row.artist ?: row.groupName } }
            .maxByOrNull { name -> name.count { it.isUpperCase() } }
            ?: authorKey
        if (Settings.showTagTranslations && EhTagDatabase.isInitialized()) {
            val trans = EhTagDatabase.getTranslation("a", authorKey)
                ?: EhTagDatabase.getTranslation("g", authorKey)
            if (!trans.isNullOrBlank() && !trans.equals(authorKey, ignoreCase = true)) {
                return "$trans ($cased)"
            }
        }
        return cased
    }

    fun openCount(gid: Long): Int = openCounts[gid] ?: 0

    suspend fun recordOpen(context: Context, gid: Long) {
        if (gid <= 0) return
        val next = GalleryTagDatabase.get(context).stats().recordOpen(gid)
        openCounts[gid] = next
    }

    suspend fun onTagsSaved(context: Context, gid: Long, tags: List<GalleryTag>) {
        val info = EhDB.allDownloadInfo.firstOrNull { it.gid == gid }
        val artistTags = tags.filter { it.namespace == "artist" }.map { it.name }
        val groupTags = tags.filter { it.namespace == "group" }.map { it.name }
        val resolved = AuthorResolver.resolve(artistTags, groupTags, info?.title, info?.titleJpn, lookup, Settings.authorBlacklistSet())
        val row = GalleryAuthor(gid, resolved.authorKey, resolved.artist, resolved.groupName, resolved.source, System.currentTimeMillis())
        GalleryTagDatabase.get(context).authors().upsert(row)
        authors[gid] = row
    }

    suspend fun sync(context: Context, downloads: List<DownloadInfo>, forceRebuild: Boolean = false) {
        val db = GalleryTagDatabase.get(context)
        for (stat in db.stats().all()) {
            openCounts[stat.gid] = stat.openCount
        }
        val existing = if (forceRebuild) emptyMap() else db.authors().all().associateBy { it.gid }
        authors.putAll(existing)
        val tagsByGid = db.tags().allAuthorTags().groupBy { it.gid }
        val now = System.currentTimeMillis()
        val toSave = ArrayList<GalleryAuthor>()
        val blacklist = Settings.authorBlacklistSet()
        for (info in downloads) {
            val gid = info.gid
            val gidTags = tagsByGid[gid].orEmpty()
            val artistTags = gidTags.filter { it.namespace == "artist" }.map { it.name }
            val groupTags = gidTags.filter { it.namespace == "group" }.map { it.name }
            val hasTag = artistTags.isNotEmpty() || groupTags.isNotEmpty()
            val old = existing[gid]
            val needsUpdate = forceRebuild || old == null || (hasTag && old.source != "tag")
            if (needsUpdate) {
                val resolved = AuthorResolver.resolve(artistTags, groupTags, info.title, info.titleJpn, lookup, blacklist)
                val row = GalleryAuthor(gid, resolved.authorKey, resolved.artist, resolved.groupName, resolved.source, now)
                toSave.add(row)
                authors[gid] = row
            }
        }
        if (toSave.isNotEmpty()) {
            db.authors().upsertAll(toSave)
        }
    }

    fun selectCover(galleries: List<DownloadInfo>): DownloadInfo {
        require(galleries.isNotEmpty())
        return galleries.maxWith(
            compareBy<DownloadInfo> { openCount(it.gid) }
                .thenBy { it.rating >= 0f }
                .thenBy { it.rating }
                .thenBy { -galleries.indexOf(it) },
        )
    }

    fun weightedScore(galleries: List<DownloadInfo>): Double {
        val rated = galleries.filter { it.rating >= 0f }
        val avgRating = if (rated.isNotEmpty()) rated.sumOf { it.rating.toDouble() } / rated.size else 0.0
        val totalOpens = galleries.sumOf { openCount(it.gid) }
        return avgRating * ln(1.0 + galleries.size) + ln(1.0 + totalOpens) * 1.5
    }

    fun groupFolders(
        galleries: List<DownloadInfo>,
        unknownLabel: String,
        sortMode: Int = SORT_AUTHOR_ASC,
    ): List<AuthorFolder> {
        val grouped = galleries.groupBy { authorKey(it) }
        val folders = grouped.map { (key, list) ->
            val cover = selectCover(list)
            val totalOpens = list.sumOf { openCount(it.gid) }
            val score = weightedScore(list)
            val latest = list.maxOfOrNull { it.time } ?: 0L
            AuthorFolder(key, displayName(key, list, unknownLabel), list, cover, totalOpens, score, latest)
        }
        return folders.sortedWith { a, b ->
            val cmp = when (sortMode) {
                SORT_AUTHOR_DESC -> compareAuthorFolder(a, b, descending = true)
                SORT_OPEN_FREQ_DESC -> b.totalOpens.compareTo(a.totalOpens)
                SORT_COUNT_DESC -> b.galleries.size.compareTo(a.galleries.size)
                SORT_WEIGHTED_DESC -> b.weightedScore.compareTo(a.weightedScore)
                SORT_RECENT_DESC -> b.latestTime.compareTo(a.latestTime)
                else -> compareAuthorFolder(a, b, descending = false)
            }
            if (cmp != 0) cmp else compareAuthorFolder(a, b, descending = false)
        }
    }

    private fun compareAuthorFolder(a: AuthorFolder, b: AuthorFolder, descending: Boolean): Int {
        val cmp = when {
            a.authorKey.isEmpty() && b.authorKey.isEmpty() -> 0
            a.authorKey.isEmpty() -> 1
            b.authorKey.isEmpty() -> -1
            descending -> b.authorKey.compareTo(a.authorKey, ignoreCase = true)
            else -> a.authorKey.compareTo(b.authorKey, ignoreCase = true)
        }
        return if (cmp != 0) cmp else a.displayName.compareTo(b.displayName, ignoreCase = true)
    }
}
