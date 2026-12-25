package com.hippo.ehviewer.download

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.hippo.ehviewer.Settings
import com.hippo.ehviewer.client.EhUtils
import com.hippo.ehviewer.dao.DownloadInfo
import com.hippo.ehviewer.jni.closeArchive
import com.hippo.ehviewer.jni.extractToByteBuffer
import com.hippo.ehviewer.jni.getFilename
import com.hippo.ehviewer.jni.needPassword
import com.hippo.ehviewer.jni.openArchive
import com.hippo.ehviewer.jni.providePassword
import com.hippo.ehviewer.jni.releaseByteBuffer
import com.hippo.ehviewer.spider.SpiderDen
import com.hippo.ehviewer.spider.SpiderInfo
import com.hippo.ehviewer.spider.SpiderQueen
import com.hippo.ehviewer.spider.saveToUniFile
import com.hippo.unifile.UniFile
import com.hippo.unifile.openInputStream
import com.hippo.unifile.openOutputStream
import com.hippo.yorozuya.FileUtils
import java.nio.channels.Channels
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

object LocalGalleryImporter {
    private val IMAGE_EXTS = setOf("jpg", "jpeg", "png", "webp", "gif", "avif", "bmp")
    private val ARCHIVE_EXTS = setOf("zip", "cbz", "rar", "cbr", "7z", "cb7", "tar", "gz", "tgz")
    private val archiveLock = Any()

    fun suggestTitle(context: Context, uri: Uri, isFolder: Boolean): String {
        val rawName = if (isFolder) {
            UniFile.fromTreeUri(context, uri)?.name
        } else {
            queryDisplayName(context, uri) ?: UniFile.fromSingleUri(context, uri)?.name
        } ?: "Local Gallery"
        if (isFolder) return rawName.trim().ifEmpty { "Local Gallery" }
        val dot = rawName.lastIndexOf('.')
        val stripped = if (dot > 0 && rawName.substring(dot + 1).lowercase(Locale.US) in ARCHIVE_EXTS) {
            rawName.substring(0, dot)
        } else {
            rawName
        }
        return stripped.trim().ifEmpty { "Local Gallery" }
    }

    private fun queryDisplayName(context: Context, uri: Uri): String? = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    }.getOrNull()

    private fun allocateLocalGid(): Long {
        var gid = -(System.currentTimeMillis() / 1000L)
        while (gid >= 0L || DownloadManager.containDownloadInfo(gid)) {
            gid--
        }
        return gid
    }

    private fun imageExtension(filename: String): String? {
        val base = filename.substringAfterLast('/')
        if (base.startsWith(".") || filename.contains("__MACOSX/", ignoreCase = true)) return null
        val ext = FileUtils.getExtensionFromFilename(base)?.lowercase(Locale.US) ?: return null
        return if (ext in IMAGE_EXTS) ".$ext" else null
    }

    suspend fun importArchive(context: Context, uri: Uri, title: String, label: String?): DownloadInfo? {
        val (gid, dir) = withContext(Dispatchers.Main) {
            val allocated = allocateLocalGid()
            val safeName = "$allocated-${title.take(64)}"
            allocated to SpiderDen.perSafeDownloadDir(allocated, safeName)
        }
        if (dir == null) return null
        var pageCount = 0
        var firstThumbUri: String? = null
        val success = synchronized(archiveLock) {
            runCatching {
                val pfd = context.contentResolver.openFileDescriptor(uri, "r") ?: return@runCatching false
                pfd.use {
                    try {
                        val count = openArchive(it.fd, it.statSize, true)
                        if (count <= 0) return@runCatching false
                        if (needPassword()) {
                            val unlocked = Settings.archivePasswds?.any { pwd -> providePassword(pwd) } == true
                            if (!unlocked) return@runCatching false
                        }
                        val entries = (0 until count).mapNotNull { i ->
                            val entryName = getFilename(i)
                            val ext = imageExtension(entryName) ?: return@mapNotNull null
                            Triple(i, entryName, ext)
                        }.sortedBy { it.second.lowercase(Locale.US) }
                        for ((i, _, ext) in entries) {
                            val buf = extractToByteBuffer(i) ?: continue
                            try {
                                runCatching {
                                    val target = dir.createFile(SpiderDen.perFilename(pageCount, ext)) ?: return@runCatching
                                    target.openOutputStream().use { os ->
                                        val ch = Channels.newChannel(os)
                                        while (buf.hasRemaining()) {
                                            ch.write(buf)
                                        }
                                    }
                                    if (firstThumbUri == null) {
                                        firstThumbUri = target.uri.toString()
                                    }
                                    pageCount++
                                }
                            } finally {
                                releaseByteBuffer(buf)
                            }
                        }
                        pageCount > 0
                    } finally {
                        closeArchive()
                    }
                }
            }.getOrDefault(false)
        }
        if (!success || pageCount == 0) {
            dir.delete()
            withContext(Dispatchers.Main) {
                DownloadManager.removeDownloadDirname(gid)
            }
            return null
        }
        return finalizeImportedGallery(gid, dir, title, label, pageCount, firstThumbUri)
    }

    suspend fun importFolder(context: Context, treeUri: Uri, title: String, label: String?): DownloadInfo? {
        val srcDir = UniFile.fromTreeUri(context, treeUri) ?: return null
        return importUniFileFolder(srcDir, title, label, sortByPath = false)
    }

    suspend fun importUniFileFolder(
        srcDir: UniFile,
        title: String,
        label: String?,
        sortByPath: Boolean = false,
    ): DownloadInfo? {
        val imageFiles = ArrayList<Triple<UniFile, String, String>>()
        collectImagesWithPaths(srcDir, "", imageFiles)
        if (imageFiles.isEmpty()) return null
        if (sortByPath) {
            imageFiles.sortBy { it.third.lowercase(Locale.US) }
        } else {
            imageFiles.sortBy { it.first.name?.lowercase(Locale.US).orEmpty() }
        }

        val (gid, dir) = withContext(Dispatchers.Main) {
            val allocated = allocateLocalGid()
            val safeName = "$allocated-${title.take(64)}"
            allocated to SpiderDen.perSafeDownloadDir(allocated, safeName)
        }
        if (dir == null) return null
        var pageCount = 0
        var firstThumbUri: String? = null
        for ((src, ext, _) in imageFiles) {
            val target = dir.createFile(SpiderDen.perFilename(pageCount, ext)) ?: continue
            runCatching {
                src.openInputStream().use { inp ->
                    target.openOutputStream().use { out ->
                        inp.copyTo(out)
                    }
                }
                if (firstThumbUri == null) {
                    firstThumbUri = target.uri.toString()
                }
                pageCount++
            }
        }
        if (pageCount == 0) {
            dir.delete()
            withContext(Dispatchers.Main) {
                DownloadManager.removeDownloadDirname(gid)
            }
            return null
        }
        return finalizeImportedGallery(gid, dir, title, label, pageCount, firstThumbUri)
    }

    internal fun isImageFilename(name: String): Boolean = imageExtension(name) != null

    private fun collectImagesWithPaths(
        dir: UniFile,
        prefix: String,
        out: MutableList<Triple<UniFile, String, String>>,
    ) {
        val files = dir.listFiles() ?: return
        for (file in files) {
            val name = file.name ?: continue
            if (name.startsWith(".")) continue
            val relPath = if (prefix.isEmpty()) name else "$prefix/$name"
            if (file.isDirectory) {
                collectImagesWithPaths(file, relPath, out)
            } else {
                val ext = imageExtension(name)
                if (ext != null) {
                    out.add(Triple(file, ext, relPath))
                }
            }
        }
    }

    private suspend fun finalizeImportedGallery(
        gid: Long,
        dir: UniFile,
        title: String,
        label: String?,
        pageCount: Int,
        firstThumbUri: String?,
    ): DownloadInfo {
        val spiderFile = dir.createFile(SpiderQueen.SPIDER_INFO_FILENAME)
        if (spiderFile != null) {
            val spiderInfo = SpiderInfo(
                gid = gid,
                token = "local",
                pages = pageCount,
                pTokenMap = hashMapOf(),
                startPage = 0,
            )
            spiderInfo.saveToUniFile(spiderFile)
        }
        val info = DownloadInfo().apply {
            this.gid = gid
            this.token = "local"
            this.title = title
            this.category = EhUtils.LOCAL
            this.pages = pageCount
            this.thumb = firstThumbUri
            this.state = DownloadInfo.STATE_FINISH
            this.finished = pageCount
            this.total = pageCount
            this.time = System.currentTimeMillis()
            this.label = label
        }
        withContext(Dispatchers.Main) {
            DownloadManager.addLocalDownload(info)
        }
        return info
    }
}
