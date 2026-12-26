package com.hippo.ehviewer.tags

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Transaction
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Entity(tableName = "gallery_tag_sync")
data class TagSync(
    @PrimaryKey val gid: Long,
    val token: String?,
    val complete: Boolean = false,
    val status: String = "pending",
    val updatedAt: Long = 0,
    val attempts: Int = 0,
)

@Entity(tableName = "gallery_tags", primaryKeys = ["gid", "namespace", "name"], indices = [Index(value = ["namespace", "name", "gid"])])
data class GalleryTag(val gid: Long, val namespace: String, val name: String)

@Entity(tableName = "gallery_authors", indices = [Index(value = ["authorKey"])])
data class GalleryAuthor(
    @PrimaryKey val gid: Long,
    val authorKey: String,
    val artist: String?,
    val groupName: String?,
    val source: String,
    val updatedAt: Long,
)

@Entity(tableName = "gallery_stats")
data class GalleryStats(
    @PrimaryKey val gid: Long,
    val openCount: Int = 0,
    val lastOpenedAt: Long = 0,
    val starred: Boolean = false,
)

@Dao
abstract class GalleryTagDao {
    @Query("SELECT * FROM gallery_tag_sync WHERE gid = :gid")
    abstract suspend fun get(gid: Long): TagSync?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun put(sync: TagSync)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    abstract suspend fun insertTags(tags: List<GalleryTag>)

    @Query("DELETE FROM gallery_tags WHERE gid = :gid")
    abstract suspend fun deleteTags(gid: Long)

    @Query("SELECT * FROM gallery_tag_sync WHERE status = 'pending' LIMIT 25")
    abstract suspend fun pending(): List<TagSync>

    @Query("SELECT gid FROM gallery_tags WHERE namespace = :namespace AND name = :name")
    abstract suspend fun matching(namespace: String, name: String): List<Long>

    @Query("SELECT DISTINCT 0 AS gid, namespace, name FROM gallery_tags WHERE (:namespace IS NULL OR namespace = :namespace) AND name LIKE :pattern ESCAPE '\\' LIMIT 25")
    abstract suspend fun suggest(namespace: String?, pattern: String): List<GalleryTag>

    @Query("SELECT * FROM gallery_tags")
    abstract suspend fun allTags(): List<GalleryTag>

    @Query("SELECT gid FROM gallery_tag_sync WHERE complete = 1")
    abstract suspend fun known(): List<Long>

    @Query("SELECT * FROM gallery_tag_sync")
    abstract suspend fun all(): List<TagSync>

    @Transaction
    open suspend fun filter(query: TagQuery): Set<Long> {
        val grouped = allTags().groupBy { it.gid }
        return known().filter { query.matches(grouped[it].orEmpty()) }.toSet()
    }

    @Transaction
    open suspend fun save(sync: TagSync, tags: List<GalleryTag>) {
        deleteTags(sync.gid)
        insertTags(tags)
        put(sync.copy(complete = true, status = "ready", updatedAt = System.currentTimeMillis(), attempts = 0))
    }

    @Transaction
    open suspend fun seed(gid: Long, token: String?, refresh: Boolean = false, retry: Boolean = false) {
        val old = get(gid)
        if (old == null || refresh || old.token != token || retry && old.status in listOf("failed", "unavailable", "missing")) {
            put((old ?: TagSync(gid, token)).copy(token = token, status = if (token.isNullOrBlank()) "missing" else "pending", attempts = 0))
        }
    }

    @Query("SELECT * FROM gallery_tags WHERE namespace IN ('artist', 'group')")
    abstract suspend fun allAuthorTags(): List<GalleryTag>

    @Query("SELECT * FROM gallery_tags WHERE gid = :gid")
    abstract suspend fun tagsFor(gid: Long): List<GalleryTag>

    @Query("SELECT * FROM gallery_tags WHERE gid = :gid AND namespace IN ('artist', 'group')")
    abstract suspend fun authorTagsFor(gid: Long): List<GalleryTag>

    @Query("SELECT * FROM gallery_tags WHERE namespace = 'parody'")
    abstract suspend fun allParodyTags(): List<GalleryTag>

    @Query("SELECT * FROM gallery_tags WHERE namespace = 'character'")
    abstract suspend fun allCharacterTags(): List<GalleryTag>
}

@Dao
abstract class GalleryAuthorDao {
    @Query("SELECT * FROM gallery_authors")
    abstract suspend fun all(): List<GalleryAuthor>

    @Query("SELECT * FROM gallery_authors WHERE gid = :gid")
    abstract suspend fun get(gid: Long): GalleryAuthor?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun upsertAll(authors: List<GalleryAuthor>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun upsert(author: GalleryAuthor)
}

@Dao
abstract class GalleryStatsDao {
    @Query("SELECT * FROM gallery_stats")
    abstract suspend fun all(): List<GalleryStats>

    @Query("SELECT * FROM gallery_stats WHERE gid = :gid")
    abstract suspend fun get(gid: Long): GalleryStats?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun put(stats: GalleryStats)

    @Transaction
    open suspend fun recordOpen(gid: Long, now: Long = System.currentTimeMillis()): Int {
        val old = get(gid)
        val next = (old?.openCount ?: 0) + 1
        put(GalleryStats(gid, next, now, old?.starred ?: false))
        return next
    }

    @Transaction
    open suspend fun setStarred(gid: Long, starred: Boolean) {
        val old = get(gid)
        put(GalleryStats(gid, old?.openCount ?: 0, old?.lastOpenedAt ?: 0L, starred))
    }
}

@Database(entities = [TagSync::class, GalleryTag::class, GalleryAuthor::class, GalleryStats::class], version = 3, exportSchema = true)
abstract class GalleryTagDatabase : RoomDatabase() {
    abstract fun tags(): GalleryTagDao
    abstract fun authors(): GalleryAuthorDao
    abstract fun stats(): GalleryStatsDao

    companion object {
        private val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `gallery_authors` (`gid` INTEGER NOT NULL, `authorKey` TEXT NOT NULL, `artist` TEXT, `groupName` TEXT, `source` TEXT NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`gid`))",
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_gallery_authors_authorKey` ON `gallery_authors` (`authorKey`)")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `gallery_stats` (`gid` INTEGER NOT NULL, `openCount` INTEGER NOT NULL, `lastOpenedAt` INTEGER NOT NULL, PRIMARY KEY(`gid`))",
                )
            }
        }

        private val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `gallery_stats` ADD COLUMN `starred` INTEGER NOT NULL DEFAULT 0")
            }
        }

        @Volatile private var instance: GalleryTagDatabase? = null
        fun get(context: Context): GalleryTagDatabase = instance ?: synchronized(this) {
            instance ?: Room.databaseBuilder(context.applicationContext, GalleryTagDatabase::class.java, "eh_tags.db")
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3)
                .build()
                .also { instance = it }
        }

        fun exportDb(context: Context, uri: android.net.Uri): Boolean = synchronized(this) {
            val appCtx = context.applicationContext
            val db = get(appCtx)
            runCatching {
                db.openHelper.writableDatabase.query("PRAGMA wal_checkpoint(TRUNCATE)").close()
                val dbFile = appCtx.getDatabasePath("eh_tags.db")
                if (!dbFile.exists()) return@synchronized false
                appCtx.contentResolver.openOutputStream(uri)?.use { out ->
                    dbFile.inputStream().use { inp -> inp.copyTo(out) }
                } ?: return@synchronized false
                true
            }.getOrDefault(false)
        }

        fun importDb(context: Context, uri: android.net.Uri): Boolean = synchronized(this) {
            val appCtx = context.applicationContext
            val dbFile = appCtx.getDatabasePath("eh_tags.db")
            dbFile.parentFile?.mkdirs()
            val tmpFile = java.io.File("${dbFile.path}.import.tmp")
            try {
                val copied = runCatching {
                    appCtx.contentResolver.openInputStream(uri)?.use { inp ->
                        tmpFile.outputStream().use { out -> inp.copyTo(out) }
                        true
                    } ?: false
                }.getOrDefault(false)
                if (!copied || tmpFile.length() < 16L) return@synchronized false
                val header = ByteArray(16)
                tmpFile.inputStream().use { it.read(header) }
                if (!header.contentEquals("SQLite format 3\u0000".toByteArray(Charsets.US_ASCII))) {
                    return@synchronized false
                }
                val validSchema = runCatching {
                    android.database.sqlite.SQLiteDatabase.openDatabase(
                        tmpFile.path,
                        null,
                        android.database.sqlite.SQLiteDatabase.OPEN_READONLY,
                    ).use { sqlDb ->
                        sqlDb.version in 1..3
                    }
                }.getOrDefault(false)
                if (!validSchema) return@synchronized false

                instance?.close()
                instance = null
                listOf("", "-wal", "-shm", "-journal").forEach { suffix ->
                    java.io.File("${dbFile.path}$suffix").delete()
                }
                if (!tmpFile.renameTo(dbFile)) {
                    tmpFile.inputStream().use { inp -> dbFile.outputStream().use { out -> inp.copyTo(out) } }
                }
                get(appCtx).openHelper.readableDatabase.version
                true
            } catch (_: Throwable) {
                false
            } finally {
                tmpFile.delete()
            }
        }
    }
}
