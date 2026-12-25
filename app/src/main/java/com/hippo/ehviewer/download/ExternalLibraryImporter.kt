package com.hippo.ehviewer.download

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import com.hippo.ehviewer.Settings
import com.hippo.ehviewer.client.EhTagDatabase
import com.hippo.ehviewer.dao.DownloadInfo
import com.hippo.ehviewer.tags.AuthorIndex
import com.hippo.ehviewer.tags.AuthorResolver
import com.hippo.ehviewer.tags.GalleryTag
import com.hippo.ehviewer.tags.GalleryTagDatabase
import com.hippo.ehviewer.tags.TagQuery
import com.hippo.ehviewer.tags.TagSync
import com.hippo.unifile.UniFile
import com.hippo.unifile.openInputStream
import java.io.File
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

object ExternalLibraryImporter {
    enum class ExternalSource {
        JASMINE,
        NCLIENT_V3,
        GENERIC,
    }

    data class ExternalMetadata(
        val id: String? = null,
        val title: String? = null,
        val tags: List<Pair<String, String>> = emptyList(),
        val source: ExternalSource = ExternalSource.GENERIC,
    )

    data class ExternalGalleryCandidate(
        val id: String,
        val source: ExternalSource,
        val dir: UniFile,
        val title: String,
        val tags: List<Pair<String, String>>,
        val imageCount: Int,
        val alreadyImported: Boolean = false,
    )

    data class ImportSelection(
        val candidate: ExternalGalleryCandidate,
        val title: String,
        val tags: List<Pair<String, String>>,
    )

    data class ImportResult(
        val imported: Int,
        val failed: Int,
    )

    private val SKIP_DIRS = setOf("databases", "cache", "tmp", "temp", "log", "logs", ".thumbnails")
    private val META_JSON_NAMES = setOf("info.json", "metadata.json", "album.json", "comic.json", "gallery.json", ".info.json")
    private val TAG_SEARCH_PREFIXES = listOf("f", "m", "x", "o", "p", "c", "g", "a", "l", "cos", "loc", "r")

    private val tagDbLookup: (String, String) -> String? = { prefix, name ->
        if (EhTagDatabase.isInitialized()) EhTagDatabase.findCanonicalTag(prefix, name) else null
    }

    suspend fun scanDirectory(context: Context, treeUri: Uri): List<ExternalGalleryCandidate> = withContext(Dispatchers.IO) {
        val root = UniFile.fromTreeUri(context, treeUri) ?: return@withContext emptyList()
        val dbIndex = loadDatabaseIndex(context, root)
        val existingTitles = withContext(Dispatchers.Main) {
            DownloadManager.allDownloadInfoList.mapNotNull { it.title?.trim()?.lowercase(Locale.US) }.toSet()
        }
        val candidates = ArrayList<ExternalGalleryCandidate>()
        val children = root.listFiles()?.sortedBy { it.name?.lowercase(Locale.US).orEmpty() }.orEmpty()
        val subDirs = children.filter { it.isDirectory && !shouldSkipDir(it.name) }
        val directImages = countImages(root, recursive = false)
        if (subDirs.isEmpty() && directImages > 0) {
            buildCandidate(root, dbIndex, existingTitles)?.let { candidates.add(it) }
        } else {
            for (sub in subDirs) {
                buildCandidate(sub, dbIndex, existingTitles)?.let { candidates.add(it) }
            }
        }
        candidates
    }

    suspend fun importCandidates(
        context: Context,
        selections: List<ImportSelection>,
        label: String? = null,
        onProgress: (Int, Int) -> Unit = { _, _ -> },
    ): ImportResult = withContext(Dispatchers.IO) {
        var imported = 0
        var failed = 0
        val total = selections.size
        val db = GalleryTagDatabase.get(context)
        val dao = db.tags()
        selections.forEachIndexed { index, sel ->
            onProgress(index, total)
            val cleanTitle = sel.title.trim().ifEmpty { sel.candidate.title }
            val info: DownloadInfo? = LocalGalleryImporter.importUniFileFolder(
                srcDir = sel.candidate.dir,
                title = cleanTitle,
                label = label,
                sortByPath = true,
            )
            if (info == null) {
                failed++
            } else {
                val galleryTags = sel.tags
                    .distinctBy { it.first.lowercase(Locale.US) to it.second.lowercase(Locale.US) }
                    .map { (ns, name) -> GalleryTag(info.gid, ns, name) }
                val sync = TagSync(
                    gid = info.gid,
                    token = "local",
                    complete = true,
                    status = "ready",
                    updatedAt = System.currentTimeMillis(),
                )
                dao.save(sync, galleryTags)
                AuthorIndex.onTagsSaved(context, info.gid, galleryTags, info)
                imported++
            }
        }
        onProgress(total, total)
        if (imported > 0) {
            val all = withContext(Dispatchers.Main) { DownloadManager.allDownloadInfoList.toList() }
            AuthorIndex.sync(context, all, forceRebuild = false)
        }
        ImportResult(imported, failed)
    }

    private fun shouldSkipDir(name: String?): Boolean {
        val n = name?.lowercase(Locale.US) ?: return true
        return n.startsWith(".") || n in SKIP_DIRS
    }

    private fun buildCandidate(
        dir: UniFile,
        dbIndex: Map<String, ExternalMetadata>,
        existingTitles: Set<String>,
    ): ExternalGalleryCandidate? {
        val imageCount = countImages(dir, recursive = true)
        if (imageCount <= 0) return null
        val folderName = dir.name?.trim().orEmpty().ifEmpty { "Local Gallery" }
        val numericId = Regex("^\\[?(\\d+)]?").find(folderName)?.groupValues?.get(1)
        val dbMeta = dbIndex[folderName.lowercase(Locale.US)]
            ?: numericId?.let { dbIndex[it] }
        val jsonMeta = readDirJsonMetadata(dir)
        val title = jsonMeta?.title?.takeIf { it.isNotBlank() }
            ?: dbMeta?.title?.takeIf { it.isNotBlank() }
            ?: folderName
        val mergedTags = LinkedHashSet<Pair<String, String>>()
        dbMeta?.tags?.let { mergedTags.addAll(it) }
        jsonMeta?.tags?.let { mergedTags.addAll(it) }
        if (mergedTags.none { it.first == "artist" || it.first == "group" }) {
            val resolved = AuthorResolver.resolve(
                artistTags = emptyList(),
                groupTags = emptyList(),
                title = title,
                titleJpn = null,
                lookup = { prefix, name ->
                    if (EhTagDatabase.isInitialized()) EhTagDatabase.findCanonicalTag(prefix, name) else null
                },
                blacklist = Settings.authorBlacklistSet(),
            )
            resolved.artist?.let { mergedTags.add("artist" to it.lowercase(Locale.US)) }
            resolved.groupName?.let { mergedTags.add("group" to it.lowercase(Locale.US)) }
        }
        val source = when {
            jsonMeta?.source == ExternalSource.JASMINE || dbMeta?.source == ExternalSource.JASMINE -> ExternalSource.JASMINE
            jsonMeta?.source == ExternalSource.NCLIENT_V3 || dbMeta?.source == ExternalSource.NCLIENT_V3 -> ExternalSource.NCLIENT_V3
            dir.listFiles()?.any { it.isDirectory && !shouldSkipDir(it.name) } == true -> ExternalSource.JASMINE
            numericId != null -> ExternalSource.NCLIENT_V3
            else -> ExternalSource.GENERIC
        }
        return ExternalGalleryCandidate(
            id = numericId ?: folderName,
            source = source,
            dir = dir,
            title = title,
            tags = mergedTags.toList(),
            imageCount = imageCount,
            alreadyImported = title.trim().lowercase(Locale.US) in existingTitles,
        )
    }

    private fun countImages(dir: UniFile, recursive: Boolean): Int {
        val files = dir.listFiles() ?: return 0
        var count = 0
        for (file in files) {
            val name = file.name ?: continue
            if (name.startsWith(".")) continue
            if (file.isDirectory) {
                if (recursive) count += countImages(file, recursive = true)
            } else if (LocalGalleryImporter.isImageFilename(name)) {
                count++
            }
        }
        return count
    }

    private fun readDirJsonMetadata(dir: UniFile): ExternalMetadata? {
        val files = dir.listFiles() ?: return null
        val jsonFile = files.firstOrNull { !it.isDirectory && it.name?.lowercase(Locale.US) in META_JSON_NAMES }
            ?: files.singleOrNull { !it.isDirectory && it.name?.endsWith(".json", ignoreCase = true) == true }
            ?: return null
        if (jsonFile.length() > 512 * 1024L) return null
        val text = runCatching {
            jsonFile.openInputStream().use { it.readBytes().toString(Charsets.UTF_8) }
        }.getOrNull() ?: return null
        return parseMetadataJson(text, tagDbLookup)
    }

    internal fun parseMetadataJson(
        rawJson: String,
        lookup: ((String, String) -> String?)? = null,
    ): ExternalMetadata? {
        val obj = runCatching { JSONObject(rawJson) }.getOrNull() ?: return null
        val title = listOf("title", "name", "title_en", "title_jp")
            .firstNotNullOfOrNull { key -> obj.optString(key).trim().takeIf { it.isNotEmpty() && it != "null" } }
        val tags = ArrayList<Pair<String, String>>()
        addRawTags(obj.opt("author"), "artist", tags, lookup)
        addRawTags(obj.opt("authors"), "artist", tags, lookup)
        addRawTags(obj.opt("group"), "group", tags, lookup)
        addRawTags(obj.opt("groups"), "group", tags, lookup)
        addRawTags(obj.opt("parody"), "parody", tags, lookup)
        addRawTags(obj.opt("parodies"), "parody", tags, lookup)
        addRawTags(obj.opt("character"), "character", tags, lookup)
        addRawTags(obj.opt("characters"), "character", tags, lookup)
        addRawTags(obj.opt("tags"), null, tags, lookup)
        val hasChapters = obj.has("chapters") || obj.has("series") || obj.has("author") || obj.has("authors")
        val source = if (hasChapters) ExternalSource.JASMINE else ExternalSource.GENERIC
        val id = obj.optString("id").trim().takeIf { it.isNotEmpty() && it != "null" }
        return ExternalMetadata(id = id, title = title, tags = tags.distinct(), source = source)
    }

    private fun addRawTags(
        raw: Any?,
        defaultNs: String?,
        out: MutableList<Pair<String, String>>,
        lookup: ((String, String) -> String?)? = null,
    ) {
        when (raw) {
            is JSONArray -> {
                for (i in 0 until raw.length()) {
                    when (val item = raw.opt(i)) {
                        is JSONObject -> {
                            val name = item.optString("name").trim()
                            val ns = item.optString("type").ifBlank { item.optString("namespace") }.trim().ifBlank { defaultNs }
                            if (name.isNotEmpty()) out.add(normalizeTag(name, ns, lookup))
                        }
                        is String -> {
                            val t = item.trim()
                            if (t.isNotEmpty()) out.add(normalizeTag(t, defaultNs, lookup))
                        }
                    }
                }
            }
            is String -> {
                if (raw.isBlank() || raw == "null") return
                raw.split(',', ';', '\n').forEach { part ->
                    val t = part.trim()
                    if (t.isNotEmpty()) out.add(normalizeTag(t, defaultNs, lookup))
                }
            }
        }
    }

    internal fun normalizeTag(
        rawTag: String,
        preferredNamespace: String? = null,
        lookup: ((String, String) -> String?)? = null,
    ): Pair<String, String> {
        val cleaned = rawTag.trim().replace('"', ' ').trim()
        val colon = cleaned.indexOf(':')
        if (colon > 0) {
            val ns = TagQuery.canonicalNamespace(cleaned.substring(0, colon).trim())
            val name = cleaned.substring(colon + 1).trim().lowercase(Locale.US)
            return ns to name
        }
        val lower = cleaned.lowercase(Locale.US)
        if (!preferredNamespace.isNullOrBlank()) {
            val ns = TagQuery.canonicalNamespace(preferredNamespace)
            if (ns != "tag") return ns to lower
        }
        if (lookup != null) {
            for (prefix in TAG_SEARCH_PREFIXES) {
                val canonical = lookup(prefix, cleaned)
                if (canonical != null) {
                    return TagQuery.canonicalNamespace(prefix) to canonical
                }
            }
        }
        return "misc" to lower
    }

    internal fun normalizeTagWithAppDb(rawTag: String): Pair<String, String> = normalizeTag(rawTag, null, tagDbLookup)

    private fun loadDatabaseIndex(context: Context, root: UniFile): Map<String, ExternalMetadata> {
        val dbFiles = ArrayList<UniFile>()
        root.listFiles()?.forEach { file ->
            val name = file.name?.lowercase(Locale.US) ?: return@forEach
            if (!file.isDirectory && (name.endsWith(".db") || name.endsWith(".sqlite"))) {
                dbFiles.add(file)
            } else if (file.isDirectory && name == "databases") {
                file.listFiles()?.filter { !it.isDirectory && (it.name?.endsWith(".db", true) == true || it.name?.endsWith(".sqlite", true) == true) }
                    ?.let { dbFiles.addAll(it) }
            }
        }
        if (dbFiles.isEmpty()) return emptyMap()
        val result = HashMap<String, ExternalMetadata>()
        dbFiles.forEach { dbUni ->
            val tmp = File.createTempFile("ext-import-", ".db", context.cacheDir)
            try {
                val copied = runCatching {
                    dbUni.openInputStream().use { inp -> tmp.outputStream().use { out -> inp.copyTo(out) } }
                    true
                }.getOrDefault(false)
                if (!copied || tmp.length() < 16L) return@forEach
                runCatching {
                    SQLiteDatabase.openDatabase(tmp.path, null, SQLiteDatabase.OPEN_READONLY).use { sqlDb ->
                        parseDatabase(sqlDb, result, tagDbLookup)
                    }
                }
            } finally {
                tmp.delete()
            }
        }
        return result
    }

    internal fun parseDatabase(
        sqlDb: SQLiteDatabase,
        out: MutableMap<String, ExternalMetadata>,
        lookup: ((String, String) -> String?)? = null,
    ) {
        val tables = HashMap<String, String>()
        sqlDb.rawQuery("SELECT name FROM sqlite_master WHERE type='table'", null).use { c ->
            while (c.moveToNext()) {
                val name = c.getString(0) ?: continue
                tables[name.lowercase(Locale.US)] = name
            }
        }
        val galleryTable = tables["gallery"] ?: tables["galleries"]
        if (galleryTable != null) {
            parseNClientDatabase(sqlDb, galleryTable, tables, out, lookup)
        }
        val albumTable = tables["download_album"] ?: tables["album"] ?: tables["comic"] ?: tables["comics"]
        if (albumTable != null) {
            parseJasmineDatabase(sqlDb, albumTable, out, lookup)
        }
    }

    private fun tableColumns(sqlDb: SQLiteDatabase, table: String): Set<String> {
        val cols = HashSet<String>()
        sqlDb.rawQuery("PRAGMA table_info(\"$table\")", null).use { c ->
            val nameIdx = c.getColumnIndex("name")
            while (c.moveToNext()) {
                if (nameIdx >= 0) cols.add(c.getString(nameIdx).lowercase(Locale.US))
            }
        }
        return cols
    }

    private fun parseNClientDatabase(
        sqlDb: SQLiteDatabase,
        galleryTable: String,
        tables: Map<String, String>,
        out: MutableMap<String, ExternalMetadata>,
        lookup: ((String, String) -> String?)?,
    ) {
        val gCols = tableColumns(sqlDb, galleryTable)
        val idCol = listOf("id", "gid", "_id").firstOrNull { it in gCols } ?: return
        val titleCol = listOf("title", "title_en", "title_jp", "name").firstOrNull { it in gCols } ?: return
        val tagsByGalleryId = HashMap<String, MutableList<Pair<String, String>>>()
        val tagTable = tables["tag"] ?: tables["tags"]
        val joinTable = tables["gallery_tag"] ?: tables["gallery_tags"] ?: tables["gallerytags"] ?: tables["tag_gallery"]
        if (tagTable != null && joinTable != null) {
            val tCols = tableColumns(sqlDb, tagTable)
            val jCols = tableColumns(sqlDb, joinTable)
            val tIdCol = listOf("id", "_id").firstOrNull { it in tCols }
            val tNameCol = listOf("name", "tag").firstOrNull { it in tCols }
            val tTypeCol = listOf("type", "namespace", "category").firstOrNull { it in tCols }
            val jGidCol = listOf("gallery_id", "gid", "id_gallery").firstOrNull { it in jCols }
            val jTidCol = listOf("tag_id", "tid", "id_tag").firstOrNull { it in jCols }
            if (tIdCol != null && tNameCol != null && jGidCol != null && jTidCol != null) {
                val typeExpr = if (tTypeCol != null) "t.\"$tTypeCol\"" else "''"
                val sql = "SELECT j.\"$jGidCol\", t.\"$tNameCol\", $typeExpr FROM \"$joinTable\" j JOIN \"$tagTable\" t ON j.\"$jTidCol\" = t.\"$tIdCol\""
                runCatching {
                    sqlDb.rawQuery(sql, null).use { c ->
                        while (c.moveToNext()) {
                            val gid = c.getString(0) ?: continue
                            val name = c.getString(1)?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                            val type = c.getString(2)?.trim()
                            tagsByGalleryId.getOrPut(gid) { ArrayList() }.add(normalizeTag(name, type, lookup))
                        }
                    }
                }
            }
        }
        sqlDb.rawQuery("SELECT \"$idCol\", \"$titleCol\" FROM \"$galleryTable\"", null).use { c ->
            while (c.moveToNext()) {
                val gid = c.getString(0)?.trim() ?: continue
                val title = c.getString(1)?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                val meta = ExternalMetadata(
                    id = gid,
                    title = title,
                    tags = tagsByGalleryId[gid].orEmpty().distinct(),
                    source = ExternalSource.NCLIENT_V3,
                )
                out[gid] = meta
            }
        }
    }

    private fun parseJasmineDatabase(
        sqlDb: SQLiteDatabase,
        albumTable: String,
        out: MutableMap<String, ExternalMetadata>,
        lookup: ((String, String) -> String?)?,
    ) {
        val cols = tableColumns(sqlDb, albumTable)
        val idCol = listOf("id", "album_id", "_id").firstOrNull { it in cols } ?: return
        val titleCol = listOf("name", "title").firstOrNull { it in cols } ?: return
        val authorCol = listOf("author", "authors").firstOrNull { it in cols }
        val tagsCol = listOf("tags", "tag").firstOrNull { it in cols }
        val selectCols = listOfNotNull(idCol, titleCol, authorCol, tagsCol).joinToString(", ") { "\"$it\"" }
        sqlDb.rawQuery("SELECT $selectCols FROM \"$albumTable\"", null).use { c ->
            while (c.moveToNext()) {
                val id = c.getString(0)?.trim() ?: continue
                val title = c.getString(1)?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                val tags = ArrayList<Pair<String, String>>()
                if (authorCol != null) {
                    val idx = c.getColumnIndex(authorCol)
                    if (idx >= 0) addRawTags(c.getString(idx), "artist", tags, lookup)
                }
                if (tagsCol != null) {
                    val idx = c.getColumnIndex(tagsCol)
                    if (idx >= 0) {
                        val raw = c.getString(idx)?.trim()
                        if (!raw.isNullOrEmpty()) {
                            if (raw.startsWith("[")) {
                                runCatching { addRawTags(JSONArray(raw), null, tags, lookup) }
                            } else {
                                addRawTags(raw, null, tags, lookup)
                            }
                        }
                    }
                }
                val meta = ExternalMetadata(id = id, title = title, tags = tags.distinct(), source = ExternalSource.JASMINE)
                out[id] = meta
                out[title.lowercase(Locale.US)] = meta
            }
        }
    }
}
