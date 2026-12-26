package com.hippo.ehviewer.translate

import com.hippo.unifile.UniFile
import com.hippo.unifile.openInputStream
import com.hippo.unifile.openOutputStream
import java.io.File
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

data class LocalTranslationMeta(
    val glossaryVersion: String,
    val totalPages: Int,
    val translatedCount: Int,
    val notextPages: Set<Int>,
    val updatedAt: Long,
)

object LocalTranslationStore {
    const val TRANSLATED_DIR_NAME = ".translated"
    const val META_FILENAME = "meta.json"
    private val SUPPORTED_EXTENSIONS = listOf(".webp", ".png", ".jpg", ".jpeg")

    private fun findTranslatedDir(galleryDir: UniFile): UniFile? = galleryDir.findFile(TRANSLATED_DIR_NAME)?.takeIf { it.isDirectory }

    private fun ensureTranslatedDir(galleryDir: UniFile): UniFile? = findTranslatedDir(galleryDir) ?: galleryDir.createDirectory(TRANSLATED_DIR_NAME)

    fun pageFilename(index: Int, ext: String = ".webp"): String {
        val cleanExt = ext.trim().lowercase(Locale.ROOT).let {
            if (it.startsWith(".")) it else ".$it"
        }
        return String.format(Locale.US, "%08d%s", index + 1, cleanExt)
    }

    fun hasTranslatedPages(galleryDir: UniFile): Boolean {
        val dir = findTranslatedDir(galleryDir) ?: return false
        readMeta(galleryDir)?.let { meta ->
            if (meta.translatedCount > 0) return true
        }
        return dir.listFiles()?.any { file ->
            val name = file.name?.lowercase(Locale.ROOT) ?: return@any false
            file.isFile && SUPPORTED_EXTENSIONS.any { name.endsWith(it) }
        } == true
    }

    fun getTranslatedFile(galleryDir: UniFile, index: Int): UniFile? {
        val dir = findTranslatedDir(galleryDir) ?: return null
        return SUPPORTED_EXTENSIONS.firstNotNullOfOrNull { ext ->
            dir.findFile(pageFilename(index, ext))?.takeIf { it.isFile }
        }
    }

    fun saveTranslatedPage(
        galleryDir: UniFile,
        index: Int,
        bytes: ByteArray,
        ext: String = ".webp",
    ): UniFile? {
        val dir = ensureTranslatedDir(galleryDir) ?: return null
        val filename = pageFilename(index, ext)
        SUPPORTED_EXTENSIONS.forEach { otherExt ->
            val candidate = pageFilename(index, otherExt)
            if (candidate != filename) {
                dir.findFile(candidate)?.delete()
            }
        }
        val target = dir.findFile(filename) ?: dir.createFile(filename) ?: return null
        return runCatching {
            target.openOutputStream().use { out ->
                out.write(bytes)
                out.flush()
            }
            target
        }.getOrNull()
    }

    fun readMeta(galleryDir: UniFile): LocalTranslationMeta? {
        val dir = findTranslatedDir(galleryDir) ?: return null
        val metaFile = dir.findFile(META_FILENAME)?.takeIf { it.isFile } ?: return null
        return runCatching {
            val text = metaFile.openInputStream().use { it.readBytes().toString(Charsets.UTF_8) }
            parseMetaJson(text)
        }.getOrNull()
    }

    fun saveMeta(galleryDir: UniFile, meta: LocalTranslationMeta): Boolean {
        val dir = ensureTranslatedDir(galleryDir) ?: return false
        val metaFile = dir.findFile(META_FILENAME) ?: dir.createFile(META_FILENAME) ?: return false
        val encoded = formatMetaJson(meta).toByteArray(Charsets.UTF_8)
        return runCatching {
            metaFile.openOutputStream().use { out ->
                out.write(encoded)
                out.flush()
            }
            true
        }.getOrDefault(false)
    }

    fun clear(galleryDir: UniFile): Boolean {
        val dir = findTranslatedDir(galleryDir) ?: return false
        return dir.delete()
    }

    fun hasTranslatedPages(galleryDir: File): Boolean {
        val dir = File(galleryDir, TRANSLATED_DIR_NAME)
        if (!dir.isDirectory) return false
        readMeta(galleryDir)?.let { meta ->
            if (meta.translatedCount > 0) return true
        }
        return dir.listFiles()?.any { file ->
            val name = file.name.lowercase(Locale.ROOT)
            file.isFile && SUPPORTED_EXTENSIONS.any { name.endsWith(it) }
        } == true
    }

    fun getTranslatedFile(galleryDir: File, index: Int): File? {
        val dir = File(galleryDir, TRANSLATED_DIR_NAME)
        if (!dir.isDirectory) return null
        return SUPPORTED_EXTENSIONS.firstNotNullOfOrNull { ext ->
            File(dir, pageFilename(index, ext)).takeIf { it.isFile }
        }
    }

    fun saveTranslatedPage(
        galleryDir: File,
        index: Int,
        bytes: ByteArray,
        ext: String = ".webp",
    ): File? {
        val dir = File(galleryDir, TRANSLATED_DIR_NAME)
        if (!dir.exists() && !dir.mkdirs()) return null
        val filename = pageFilename(index, ext)
        SUPPORTED_EXTENSIONS.forEach { otherExt ->
            val candidate = pageFilename(index, otherExt)
            if (candidate != filename) {
                File(dir, candidate).delete()
            }
        }
        val target = File(dir, filename)
        return runCatching {
            target.writeBytes(bytes)
            target
        }.getOrNull()
    }

    fun readMeta(galleryDir: File): LocalTranslationMeta? {
        val metaFile = File(File(galleryDir, TRANSLATED_DIR_NAME), META_FILENAME)
        if (!metaFile.isFile) return null
        return runCatching {
            parseMetaJson(metaFile.readText(Charsets.UTF_8))
        }.getOrNull()
    }

    fun saveMeta(galleryDir: File, meta: LocalTranslationMeta): Boolean {
        val dir = File(galleryDir, TRANSLATED_DIR_NAME)
        if (!dir.exists() && !dir.mkdirs()) return false
        val metaFile = File(dir, META_FILENAME)
        return runCatching {
            metaFile.writeText(formatMetaJson(meta), Charsets.UTF_8)
            true
        }.getOrDefault(false)
    }

    fun clear(galleryDir: File): Boolean {
        val dir = File(galleryDir, TRANSLATED_DIR_NAME)
        if (!dir.exists()) return false
        return dir.deleteRecursively()
    }

    internal fun parseMetaJson(text: String): LocalTranslationMeta {
        val json = JSONObject(text)
        val notextArr = json.optJSONArray("notext_pages")
        val notextSet = buildSet {
            if (notextArr != null) {
                for (i in 0 until notextArr.length()) {
                    add(notextArr.optInt(i))
                }
            }
        }
        return LocalTranslationMeta(
            glossaryVersion = json.optString("glossary_version", ""),
            totalPages = json.optInt("total_pages", 0),
            translatedCount = json.optInt("translated_count", 0),
            notextPages = notextSet,
            updatedAt = json.optLong("updated_at", 0L),
        )
    }

    internal fun formatMetaJson(meta: LocalTranslationMeta): String = JSONObject().apply {
        put("glossary_version", meta.glossaryVersion)
        put("total_pages", meta.totalPages)
        put("translated_count", meta.translatedCount)
        put("notext_pages", JSONArray(meta.notextPages.sorted()))
        put("updated_at", meta.updatedAt)
    }.toString(2)
}
