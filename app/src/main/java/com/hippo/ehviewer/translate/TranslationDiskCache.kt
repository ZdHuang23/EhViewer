package com.hippo.ehviewer.translate

import android.content.Context
import java.io.File
import java.security.MessageDigest
import java.util.Locale

class TranslationDiskCache(private val cacheDir: File) {
    private val lock = Any()

    private fun ensureDir() {
        if (!cacheDir.exists()) {
            cacheDir.mkdirs()
        }
    }

    private fun hashKey(key: String, profileHash: String): String = sha256("$key|$profileHash")

    private fun translatedFile(hashed: String, ext: String): File {
        val cleanExt = ext.trimStart('.').lowercase(Locale.ROOT).ifEmpty { DEFAULT_EXT }
        return File(cacheDir, "$hashed.$cleanExt")
    }

    private fun noTextFile(hashed: String): File = File(cacheDir, "$hashed.$NO_TEXT_EXT")

    fun getTranslatedFile(key: String, profileHash: String, ext: String = DEFAULT_EXT): File? = synchronized(lock) {
        val file = translatedFile(hashKey(key, profileHash), ext)
        if (file.isFile && file.length() > 0L) {
            file.setLastModified(System.currentTimeMillis())
            file
        } else {
            null
        }
    }

    fun isNoText(key: String, profileHash: String): Boolean = synchronized(lock) {
        val file = noTextFile(hashKey(key, profileHash))
        if (file.isFile) {
            file.setLastModified(System.currentTimeMillis())
            true
        } else {
            false
        }
    }

    fun putTranslated(key: String, profileHash: String, bytes: ByteArray, ext: String = DEFAULT_EXT): File = synchronized(lock) {
        ensureDir()
        val hashed = hashKey(key, profileHash)
        noTextFile(hashed).delete()
        val target = translatedFile(hashed, ext)
        val tmp = File(cacheDir, "${target.name}.tmp")
        tmp.writeBytes(bytes)
        if (target.exists()) target.delete()
        if (!tmp.renameTo(target)) {
            target.writeBytes(bytes)
            tmp.delete()
        }
        target.setLastModified(System.currentTimeMillis())
        target
    }

    fun putNoText(key: String, profileHash: String) = synchronized(lock) {
        ensureDir()
        val hashed = hashKey(key, profileHash)
        val file = noTextFile(hashed)
        if (!file.exists()) {
            file.createNewFile()
        }
        file.setLastModified(System.currentTimeMillis())
    }

    fun remove(key: String, profileHash: String, ext: String = DEFAULT_EXT) = synchronized(lock) {
        val hashed = hashKey(key, profileHash)
        translatedFile(hashed, ext).delete()
        noTextFile(hashed).delete()
    }

    fun clearAll() = synchronized(lock) {
        cacheDir.listFiles()?.forEach { it.delete() }
    }

    fun totalSizeBytes(): Long = synchronized(lock) {
        cacheDir.listFiles()?.filter { it.isFile }?.sumOf { it.length() } ?: 0L
    }

    fun evictIfNeeded(maxSizeBytes: Long) = synchronized(lock) {
        val files = cacheDir.listFiles()?.filter { it.isFile && !it.name.endsWith(".tmp") } ?: return
        var total = files.sumOf { it.length() }
        if (total <= maxSizeBytes) return
        val sorted = files.sortedBy { it.lastModified() }
        for (file in sorted) {
            if (total <= maxSizeBytes) break
            val size = file.length()
            if (file.delete()) {
                total -= size
            }
        }
    }

    companion object {
        const val DIR_NAME = "translated_pages"
        const val DEFAULT_EXT = "webp"
        private const val NO_TEXT_EXT = "notext"

        fun create(context: Context): TranslationDiskCache = TranslationDiskCache(File(context.cacheDir, DIR_NAME))

        fun sha256(input: String): String = sha256(input.toByteArray(Charsets.UTF_8))

        fun sha256(bytes: ByteArray): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            val hex = StringBuilder(digest.size * 2)
            for (b in digest) {
                hex.append(String.format(Locale.US, "%02x", b))
            }
            return hex.toString()
        }
    }
}
