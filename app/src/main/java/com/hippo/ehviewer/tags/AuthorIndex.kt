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
    private val starredGids = ConcurrentHashMap<Long, Boolean>()
    private val adTagGids = ConcurrentHashMap<Long, Boolean>()
    private val parodies = ConcurrentHashMap<Long, List<String>>()
    private val characters = ConcurrentHashMap<Long, List<String>>()
    private val lookup = AuthorResolver.TagLookup { prefix, candidate -> EhTagDatabase.findCanonicalTag(prefix, candidate) }

    fun parodyKeys(gid: Long): List<String> = parodies[gid].orEmpty().filterNot { it.equals("original", ignoreCase = true) }

    fun characterKeys(gid: Long): List<String> = characters[gid].orEmpty()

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

    fun isStarred(gid: Long): Boolean = starredGids[gid] == true

    fun hasAdTag(gid: Long): Boolean = adTagGids[gid] == true

    suspend fun toggleStar(context: Context, gid: Long): Boolean {
        val next = !isStarred(gid)
        GalleryTagDatabase.get(context).stats().setStarred(gid, next)
        starredGids[gid] = next
        return next
    }

    suspend fun recordOpen(context: Context, gid: Long) {
        if (gid == 0L) return
        val next = GalleryTagDatabase.get(context).stats().recordOpen(gid)
        openCounts[gid] = next
    }

    suspend fun onTagsSaved(context: Context, gid: Long, tags: List<GalleryTag>, downloadInfo: DownloadInfo? = null) {
        val info = downloadInfo ?: EhDB.allDownloadInfo.firstOrNull { it.gid == gid }
        val artistTags = tags.filter { it.namespace == "artist" }.map { it.name }
        val groupTags = tags.filter { it.namespace == "group" }.map { it.name }
        val resolved = AuthorResolver.resolve(artistTags, groupTags, info?.title, info?.titleJpn, lookup, Settings.authorBlacklistSet())
        val row = GalleryAuthor(gid, resolved.authorKey, resolved.artist, resolved.groupName, resolved.source, System.currentTimeMillis())
        GalleryTagDatabase.get(context).authors().upsert(row)
        authors[gid] = row
        parodies[gid] = tags.filter { it.namespace == "parody" }.map { it.name }.distinct()
        characters[gid] = tags.filter { it.namespace == "character" }.map { it.name }.distinct()
        adTagGids[gid] = tags.any { it.namespace == "other" && it.name == "extraneous ads" }
    }

    suspend fun sync(context: Context, downloads: List<DownloadInfo>, forceRebuild: Boolean = false) {
        val db = GalleryTagDatabase.get(context)
        openCounts.clear()
        starredGids.clear()
        for (stat in db.stats().all()) {
            openCounts[stat.gid] = stat.openCount
            starredGids[stat.gid] = stat.starred
        }
        authors.clear()
        val existing = if (forceRebuild) emptyMap() else db.authors().all().associateBy { it.gid }
        authors.putAll(existing)
        parodies.clear()
        db.tags().allParodyTags().groupBy { it.gid }.forEach { (gid, list) ->
            parodies[gid] = list.map { it.name }.distinct()
        }
        characters.clear()
        db.tags().allCharacterTags().groupBy { it.gid }.forEach { (gid, list) ->
            characters[gid] = list.map { it.name }.distinct()
        }
        adTagGids.clear()
        db.tags().matching("other", "extraneous ads").forEach { gid ->
            adTagGids[gid] = true
        }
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
            val needsUpdate = forceRebuild || old == null || (hasTag && old.source != "tag") || (!hasTag && old.source == "tag")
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
        return galleries.withIndex().maxWith(
            compareBy<IndexedValue<DownloadInfo>> { openCount(it.value.gid) }
                .thenBy { it.value.rating >= 0f }
                .thenBy { it.value.rating }
                .thenBy { -it.index },
        ).value
    }

    fun weightedScore(galleries: List<DownloadInfo>): Double {
        val starCount = galleries.count { isStarred(it.gid) }
        val rated = galleries.filter { it.rating >= 0f }
        val avgRating = if (rated.isNotEmpty()) rated.sumOf { it.rating.toDouble() } / rated.size else 0.0
        val totalOpens = galleries.sumOf { openCount(it.gid) }
        return starCount * 50.0 +
            avgRating * 6.0 +
            ln(1.0 + totalOpens) * 4.0 +
            ln(1.0 + galleries.size.coerceAtMost(20)) * 3.0
    }

    fun uploaderWeightedScore(
        galleries: List<DownloadInfo>,
        hasAd: (Long) -> Boolean = ::hasAdTag,
    ): Double {
        val starCount = galleries.count { isStarred(it.gid) }
        val rated = galleries.filter { it.rating >= 0f }
        val avgRating = if (rated.isNotEmpty()) rated.sumOf { it.rating.toDouble() } / rated.size else 0.0
        val totalOpens = galleries.sumOf { openCount(it.gid) }
        val adCount = galleries.count { hasAd(it.gid) }
        return starCount * 50.0 +
            avgRating * 5.0 +
            ln(1.0 + totalOpens) * 4.0 +
            ln(1.0 + galleries.size) * 10.0 -
            adCount * 40.0
    }

    fun groupUploaderFolders(
        galleries: List<DownloadInfo>,
        unknownLabel: String,
        sortMode: Int = SORT_AUTHOR_ASC,
    ): List<AuthorFolder> {
        val grouped = galleries.groupBy { it.uploader?.trim()?.lowercase().orEmpty() }
        val folders = grouped.map { (key, list) ->
            val label = if (key.isEmpty()) {
                unknownLabel
            } else {
                list.firstNotNullOfOrNull { it.uploader?.trim()?.takeIf { u -> u.isNotEmpty() } } ?: key
            }
            val cover = selectCover(list)
            val totalOpens = list.sumOf { openCount(it.gid) }
            val score = uploaderWeightedScore(list)
            val latest = list.maxOfOrNull { it.time } ?: 0L
            AuthorFolder(key, label, list, cover, totalOpens, score, latest)
        }
        return sortFolders(folders, sortMode)
    }

    private val bracketSquareRegex by lazy { Regex("\\[[^\\[\\]]*\\]") }
    private val bracketParenRegex by lazy { Regex("\\([^()]*\\)") }
    private val bracketCurlyRegex by lazy { Regex("\\{[^\\{\\}]*\\}") }
    private val bracketCjkSquareRegex by lazy { Regex("【[^【】]*】") }
    private val bracketCjkParenRegex by lazy { Regex("（[^（）]*）") }
    private val seriesSuffixRegex by lazy {
        Regex(
            "(?:第\\s*\\d+\\s*[話话章巻卷部回]|vol\\.?\\s*\\d+|ch\\.?\\s*\\d+|part\\s*\\d+|v\\d+(?:\\.\\d+)?|[上中下]巻?|[前后]編|[前后]篇|\\d+\\s*[-~〜]\\s*\\d+|\\s+\\d+)\\s*$",
            RegexOption.IGNORE_CASE,
        )
    }
    private val whitespacePunctRegex by lazy { Regex("[\\s\\p{P}\\p{S}]+") }

    fun normalizeSeriesKey(title: String): String {
        var s = title
            .replace(bracketSquareRegex, " ")
            .replace(bracketParenRegex, " ")
            .replace(bracketCurlyRegex, " ")
            .replace(bracketCjkSquareRegex, " ")
            .replace(bracketCjkParenRegex, " ")
        s = s.replace(seriesSuffixRegex, "")
        return s.replace(whitespacePunctRegex, " ").trim().lowercase()
    }

    private fun diceSimilarity(a: String, b: String): Double {
        if (a == b) return 1.0
        if (a.length < 2 || b.length < 2) return 0.0
        val bigramsA = HashMap<String, Int>()
        for (i in 0 until a.length - 1) {
            val bg = a.substring(i, i + 2)
            bigramsA[bg] = (bigramsA[bg] ?: 0) + 1
        }
        var intersection = 0
        for (i in 0 until b.length - 1) {
            val bg = b.substring(i, i + 2)
            val count = bigramsA[bg] ?: 0
            if (count > 0) {
                intersection++
                bigramsA[bg] = count - 1
            }
        }
        return (2.0 * intersection) / ((a.length - 1) + (b.length - 1))
    }

    fun clusterBySimilarity(
        galleries: List<DownloadInfo>,
        titleSelector: (DownloadInfo) -> String = { com.hippo.ehviewer.client.EhUtils.getSuitableTitle(it) },
    ): List<DownloadInfo> {
        if (galleries.size <= 1) return galleries
        val keyed = galleries.map { info ->
            val rawTitle = titleSelector(info)
            val key = normalizeSeriesKey(rawTitle).ifEmpty { rawTitle.lowercase() }
            Triple(info, rawTitle, key)
        }
        val exactGroups = LinkedHashMap<String, MutableList<Triple<DownloadInfo, String, String>>>()
        for (item in keyed) {
            exactGroups.getOrPut(item.third) { ArrayList() }.add(item)
        }
        val clusters = ArrayList<Pair<String, MutableList<Triple<DownloadInfo, String, String>>>>()
        for ((key, items) in exactGroups) {
            var merged = false
            if (key.length >= 4) {
                for (cluster in clusters) {
                    val rep = cluster.first
                    if (rep.length >= 4 && diceSimilarity(key, rep) >= 0.72) {
                        cluster.second.addAll(items)
                        merged = true
                        break
                    }
                }
            }
            if (!merged) {
                clusters.add(key to items.toMutableList())
            }
        }
        clusters.sortByDescending { (_, items) -> items.maxOf { it.first.time } }
        val result = ArrayList<DownloadInfo>(galleries.size)
        for ((_, items) in clusters) {
            items.sortBy { it.second.lowercase() }
            for (item in items) {
                result.add(item.first)
            }
        }
        return result
    }

    fun groupFolders(
        galleries: List<DownloadInfo>,
        unknownLabel: String,
        sortMode: Int = SORT_AUTHOR_ASC,
    ): List<AuthorFolder> {
        val grouped = galleries.groupBy { authorKey(it) }
        val folders = grouped.map { (key, list) ->
            buildFolder(key, displayName(key, list, unknownLabel), list)
        }
        return sortFolders(folders, sortMode)
    }

    fun groupTagFolders(
        galleries: List<DownloadInfo>,
        namespace: String,
        unknownLabel: String,
        sortMode: Int = SORT_AUTHOR_ASC,
    ): List<AuthorFolder> {
        val grouped = LinkedHashMap<String, MutableList<DownloadInfo>>()
        for (info in galleries) {
            val keys = if (namespace == "parody") parodyKeys(info.gid) else characterKeys(info.gid)
            if (keys.isEmpty()) {
                grouped.getOrPut("") { ArrayList() }.add(info)
            } else {
                for (k in keys) {
                    grouped.getOrPut(k.lowercase()) { ArrayList() }.add(info)
                }
            }
        }
        val nameByKey = HashMap<String, String>()
        for (info in galleries) {
            val keys = if (namespace == "parody") parodyKeys(info.gid) else characterKeys(info.gid)
            for (k in keys) {
                nameByKey.putIfAbsent(k.lowercase(), k)
            }
        }
        val folders = grouped.map { (key, list) ->
            val label = if (key.isEmpty()) unknownLabel else nameByKey[key] ?: key
            buildFolder(key, label, list)
        }
        return sortFolders(folders, sortMode)
    }

    private fun buildFolder(key: String, displayName: String, list: List<DownloadInfo>): AuthorFolder {
        val cover = selectCover(list)
        val totalOpens = list.sumOf { openCount(it.gid) }
        val score = weightedScore(list)
        val latest = list.maxOfOrNull { it.time } ?: 0L
        return AuthorFolder(key, displayName, list, cover, totalOpens, score, latest)
    }

    private fun sortFolders(folders: List<AuthorFolder>, sortMode: Int): List<AuthorFolder> = folders.sortedWith { a, b ->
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
