package com.hippo.ehviewer.tags

import android.content.Context
import com.hippo.ehviewer.EhDB
import com.hippo.ehviewer.Settings
import com.hippo.ehviewer.client.EhTagDatabase
import com.hippo.ehviewer.client.data.GalleryInfo
import com.hippo.ehviewer.dao.DownloadInfo
import java.util.concurrent.ConcurrentHashMap

object AuthorIndex {
    data class AuthorFolder(
        val authorKey: String,
        val displayName: String,
        val galleries: List<DownloadInfo>,
        val cover: DownloadInfo,
        val totalOpens: Int,
    )

    private val authors = ConcurrentHashMap<Long, GalleryAuthor>()
    private val openCounts = ConcurrentHashMap<Long, Int>()
    private val lookup = AuthorResolver.TagLookup { prefix, candidate -> EhTagDatabase.findCanonicalTag(prefix, candidate) }

    fun authorKey(info: GalleryInfo): String {
        authors[info.gid]?.let { return it.authorKey }
        return AuthorResolver.resolve(emptyList(), emptyList(), info.title, info.titleJpn, lookup).authorKey
    }

    fun displayName(authorKey: String, fallbackUnknown: String): String {
        if (authorKey.isBlank()) return fallbackUnknown
        if (Settings.showTagTranslations && EhTagDatabase.isInitialized()) {
            val trans = EhTagDatabase.getTranslation("a", authorKey)
                ?: EhTagDatabase.getTranslation("g", authorKey)
            if (!trans.isNullOrBlank() && !trans.equals(authorKey, ignoreCase = true)) {
                return "$trans ($authorKey)"
            }
        }
        return authorKey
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
        val resolved = AuthorResolver.resolve(artistTags, groupTags, info?.title, info?.titleJpn, lookup)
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
        for (info in downloads) {
            val gid = info.gid
            val gidTags = tagsByGid[gid].orEmpty()
            val artistTags = gidTags.filter { it.namespace == "artist" }.map { it.name }
            val groupTags = gidTags.filter { it.namespace == "group" }.map { it.name }
            val hasTag = artistTags.isNotEmpty() || groupTags.isNotEmpty()
            val old = existing[gid]
            val needsUpdate = forceRebuild || old == null || (hasTag && old.source != "tag")
            if (needsUpdate) {
                val resolved = AuthorResolver.resolve(artistTags, groupTags, info.title, info.titleJpn, lookup)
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

    fun groupFolders(
        galleries: List<DownloadInfo>,
        unknownLabel: String,
        sortMode: Int = 4,
    ): List<AuthorFolder> {
        val grouped = galleries.groupBy { authorKey(it) }
        val folders = grouped.map { (key, list) ->
            val cover = selectCover(list)
            val totalOpens = list.sumOf { openCount(it.gid) }
            AuthorFolder(key, displayName(key, unknownLabel), list, cover, totalOpens)
        }
        return folders.sortedWith { a, b ->
            when (sortMode) {
                11 -> {
                    val c = b.totalOpens.compareTo(a.totalOpens)
                    if (c != 0) c else compareAuthorFolder(a, b, descending = false)
                }
                12 -> {
                    val c = a.totalOpens.compareTo(b.totalOpens)
                    if (c != 0) c else compareAuthorFolder(a, b, descending = false)
                }
                else -> compareAuthorFolder(a, b, descending = sortMode == 5)
            }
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
