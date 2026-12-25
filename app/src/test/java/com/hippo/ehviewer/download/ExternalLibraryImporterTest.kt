package com.hippo.ehviewer.download

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class, manifest = Config.NONE)
class ExternalLibraryImporterTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun parseMetadataJsonExtractsJasmineFields() {
        val raw = """
            {
              "id": "123456",
              "title": "Sample Comic",
              "author": ["Author A", "Author B"],
              "tags": ["a:explicit_artist", "sample_tag"],
              "chapters": [{"id": "1", "name": "Ch 1"}]
            }
        """.trimIndent()
        val meta = ExternalLibraryImporter.parseMetadataJson(raw)
        assertNotNull(meta)
        assertEquals("123456", meta!!.id)
        assertEquals("Sample Comic", meta.title)
        assertEquals(ExternalLibraryImporter.ExternalSource.JASMINE, meta.source)
        assertTrue(("artist" to "author a") in meta.tags)
        assertTrue(("artist" to "explicit_artist") in meta.tags)
        assertTrue(("misc" to "sample_tag") in meta.tags)
    }

    @Test fun normalizeTagHandlesAliasesAndFallback() {
        assertEquals("artist" to "foo", ExternalLibraryImporter.normalizeTag("a:Foo"))
        assertEquals("female" to "bar", ExternalLibraryImporter.normalizeTag("f:Bar"))
        assertEquals("artist" to "baz", ExternalLibraryImporter.normalizeTag("Baz", "artist"))
        assertEquals("misc" to "plain", ExternalLibraryImporter.normalizeTag("Plain"))
    }

    @Test fun parseDatabaseReadsNClientV3AndJasmineTables() {
        val dbFile = temp.newFile("external.db")
        SQLiteDatabase.openOrCreateDatabase(dbFile, null).use { db ->
            db.execSQL("CREATE TABLE gallery (id INTEGER PRIMARY KEY, title TEXT)")
            db.execSQL("CREATE TABLE tag (id INTEGER PRIMARY KEY, name TEXT, type TEXT)")
            db.execSQL("CREATE TABLE gallery_tag (gallery_id INTEGER, tag_id INTEGER)")
            db.execSQL("INSERT INTO gallery VALUES (42001, 'NClient Gallery')")
            db.execSQL("INSERT INTO tag VALUES (1, 'artist_one', 'artist'), (2, 'sole female', 'tag')")
            db.execSQL("INSERT INTO gallery_tag VALUES (42001, 1), (42001, 2)")

            db.execSQL("CREATE TABLE download_album (id TEXT PRIMARY KEY, name TEXT, author TEXT, tags TEXT)")
            db.execSQL("INSERT INTO download_album VALUES ('jm999', 'Jasmine Album', 'JmAuthor', '[\"tag1\",\"tag2\"]')")

            val out = HashMap<String, ExternalLibraryImporter.ExternalMetadata>()
            ExternalLibraryImporter.parseDatabase(db, out)

            val nclient = out["42001"]
            assertNotNull(nclient)
            assertEquals("NClient Gallery", nclient!!.title)
            assertEquals(ExternalLibraryImporter.ExternalSource.NCLIENT_V3, nclient.source)
            assertTrue(("artist" to "artist_one") in nclient.tags)
            assertTrue(("misc" to "sole female") in nclient.tags)

            val jasmine = out["jm999"]
            assertNotNull(jasmine)
            assertEquals("Jasmine Album", jasmine!!.title)
            assertEquals(ExternalLibraryImporter.ExternalSource.JASMINE, jasmine.source)
            assertTrue(("artist" to "jmauthor") in jasmine.tags)
            assertTrue(("misc" to "tag1") in jasmine.tags)
        }
    }
}
