package com.hippo.ehviewer.translate

import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class TranslationDiskCacheTest {
    private lateinit var tempDir: File
    private lateinit var cache: TranslationDiskCache

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("translation_cache_test").toFile()
        cache = TranslationDiskCache(tempDir)
    }

    @After
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    @Test
    fun putGetAndRemoveTranslatedFile() {
        val data = byteArrayOf(1, 2, 3, 4, 5)
        assertNull(cache.getTranslatedFile("k1", "p1"))
        val saved = cache.putTranslated("k1", "p1", data, "webp")
        assertTrue(saved.exists())

        val fetched = cache.getTranslatedFile("k1", "p1", "webp")
        assertNotNull(fetched)
        assertArrayEquals(data, fetched!!.readBytes())
        assertEquals(data.size.toLong(), cache.totalSizeBytes())

        cache.remove("k1", "p1", "webp")
        assertNull(cache.getTranslatedFile("k1", "p1", "webp"))
        assertEquals(0L, cache.totalSizeBytes())
    }

    @Test
    fun isolatesEntriesByProfileHash() {
        val dataA = "translated-a".toByteArray()
        val dataB = "translated-b".toByteArray()
        cache.putTranslated("same-key", "profile-a", dataA)
        cache.putTranslated("same-key", "profile-b", dataB)

        assertArrayEquals(dataA, cache.getTranslatedFile("same-key", "profile-a")!!.readBytes())
        assertArrayEquals(dataB, cache.getTranslatedFile("same-key", "profile-b")!!.readBytes())
        assertNull(cache.getTranslatedFile("same-key", "profile-c"))
    }

    @Test
    fun storesAndClearsNoTextSentinel() {
        assertFalse(cache.isNoText("page-1", "p1"))
        cache.putNoText("page-1", "p1")
        assertTrue(cache.isNoText("page-1", "p1"))

        cache.putTranslated("page-1", "p1", byteArrayOf(9, 8, 7))
        assertFalse(cache.isNoText("page-1", "p1"))
        assertNotNull(cache.getTranslatedFile("page-1", "p1"))

        cache.clearAll()
        assertNull(cache.getTranslatedFile("page-1", "p1"))
        assertFalse(cache.isNoText("page-1", "p1"))
        assertEquals(0L, cache.totalSizeBytes())
    }

    @Test
    fun evictsLeastRecentlyUsedEntriesWhenOverLimit() {
        val f1 = cache.putTranslated("k1", "p", ByteArray(100) { 1 })
        val f2 = cache.putTranslated("k2", "p", ByteArray(100) { 2 })
        val f3 = cache.putTranslated("k3", "p", ByteArray(100) { 3 })

        // Explicit ordering: f1 oldest, f2 middle, f3 newest
        f1.setLastModified(1_000L)
        f2.setLastModified(2_000L)
        f3.setLastModified(3_000L)

        // Touch k1 so it becomes the newest and k2 becomes LRU
        assertNotNull(cache.getTranslatedFile("k1", "p"))
        f1.setLastModified(4_000L)

        cache.evictIfNeeded(200L)

        assertNotNull(cache.getTranslatedFile("k1", "p"))
        assertNull(cache.getTranslatedFile("k2", "p"))
        assertNotNull(cache.getTranslatedFile("k3", "p"))
        assertEquals(200L, cache.totalSizeBytes())
    }
}
