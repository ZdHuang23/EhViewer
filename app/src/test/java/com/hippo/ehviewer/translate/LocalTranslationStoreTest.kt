package com.hippo.ehviewer.translate

import com.hippo.unifile.UniFile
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
            val galleryDir = requireNotNull(UniFile.fromFile(tempDir))
            assertFalse(LocalTranslationStore.hasTranslatedPages(galleryDir))
            assertNull(LocalTranslationStore.getTranslatedFile(galleryDir, 0))

            val webpBytes = byteArrayOf(1, 2, 3, 4, 5)
            val saved = LocalTranslationStore.saveTranslatedPage(galleryDir, 0, webpBytes, ".webp")
            assertNotNull(saved)
            assertTrue(LocalTranslationStore.hasTranslatedPages(galleryDir))

            val loaded = LocalTranslationStore.getTranslatedFile(galleryDir, 0)
            assertNotNull(loaded)
            val readBytes = File(tempDir, "${LocalTranslationStore.TRANSLATED_DIR_NAME}/00000001.webp").readBytes()
            assertArrayEquals(webpBytes, readBytes)

            val meta = LocalTranslationMeta(
                glossaryVersion = "abcd1234",
                totalPages = 10,
                translatedCount = 1,
                notextPages = setOf(2, 5),
                updatedAt = 123456789L,
            )
            assertTrue(LocalTranslationStore.saveMeta(galleryDir, meta))
            val readMeta = LocalTranslationStore.readMeta(galleryDir)
            assertEquals(meta, readMeta)

            assertTrue(LocalTranslationStore.clear(galleryDir))
            assertFalse(LocalTranslationStore.hasTranslatedPages(galleryDir))
            assertNull(LocalTranslationStore.readMeta(galleryDir))
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
