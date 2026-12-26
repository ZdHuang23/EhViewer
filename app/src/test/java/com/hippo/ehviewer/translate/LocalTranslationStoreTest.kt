package com.hippo.ehviewer.translate

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalTranslationStoreTest {

    @Test
    fun saveReadMetaAndClear() {
        val tempDir: File = Files.createTempDirectory("local_trans_store").toFile()
        try {
            assertFalse(LocalTranslationStore.hasTranslatedPages(tempDir))
            assertNull(LocalTranslationStore.getTranslatedFile(tempDir, 0))

            val webpBytes = byteArrayOf(1, 2, 3, 4, 5)
            val saved = LocalTranslationStore.saveTranslatedPage(tempDir, 0, webpBytes, ".webp")
            assertNotNull(saved)
            assertTrue(LocalTranslationStore.hasTranslatedPages(tempDir))

            val loaded = LocalTranslationStore.getTranslatedFile(tempDir, 0)
            assertNotNull(loaded)
            assertArrayEquals(webpBytes, loaded!!.readBytes())

            // Overwriting with another extension removes the stale file.
            val pngBytes = byteArrayOf(9, 8, 7)
            assertNotNull(LocalTranslationStore.saveTranslatedPage(tempDir, 0, pngBytes, ".png"))
            assertFalse(File(tempDir, "${LocalTranslationStore.TRANSLATED_DIR_NAME}/00000001.webp").exists())
            assertArrayEquals(pngBytes, LocalTranslationStore.getTranslatedFile(tempDir, 0)!!.readBytes())

            val meta = LocalTranslationMeta(
                glossaryVersion = "abcd1234",
                totalPages = 10,
                translatedCount = 1,
                notextPages = setOf(2, 5),
                updatedAt = 123456789L,
            )
            assertTrue(LocalTranslationStore.saveMeta(tempDir, meta))
            val readMeta = LocalTranslationStore.readMeta(tempDir)
            assertEquals(meta, readMeta)

            assertTrue(LocalTranslationStore.clear(tempDir))
            assertFalse(LocalTranslationStore.hasTranslatedPages(tempDir))
            assertNull(LocalTranslationStore.readMeta(tempDir))
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
