package com.ftpflix.data.local

import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        CardEntity::class,
        MetadataEntity::class,
        HistoryEntity::class,
        MyListEntity::class,
        ResolvedStreamEntity::class,
        FeedItemEntity::class
    ],
    version = 11,
    exportSchema = true
)
abstract class FtpDatabase : RoomDatabase() {
    abstract fun cardDao(): CardDao
    abstract fun metadataDao(): MetadataDao
    abstract fun historyDao(): HistoryDao
    abstract fun myListDao(): MyListDao
    abstract fun resolvedStreamDao(): ResolvedStreamDao
    abstract fun feedItemDao(): FeedItemDao

    companion object {
        const val NAME = "ftpflix.db"

        /** resolved_streams: unique-index key -> primary key (upsert fix). */
        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE resolved_streams_new (" +
                        "key TEXT NOT NULL PRIMARY KEY, " +
                        "title TEXT NOT NULL, year INTEGER, url TEXT NOT NULL, " +
                        "host TEXT NOT NULL, sizeDisplay TEXT NOT NULL, resolvedAt INTEGER NOT NULL)"
                )
                db.execSQL(
                    "INSERT INTO resolved_streams_new " +
                        "(key, title, year, url, host, sizeDisplay, resolvedAt) " +
                        "SELECT key, title, year, url, host, sizeDisplay, resolvedAt FROM resolved_streams"
                )
                db.execSQL("DROP TABLE resolved_streams")
                db.execSQL("ALTER TABLE resolved_streams_new RENAME TO resolved_streams")
            }
        }

        /** history.streamHeaders/year: resume context (request headers + release year) for Continue Watching. */
        val MIGRATION_10_11 = object : Migration(10, 11) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE history ADD COLUMN streamHeaders TEXT")
                db.execSQL("ALTER TABLE history ADD COLUMN year INTEGER")
            }
        }

        /**
         * Data-only backfill: episode rows from older builds get an episode suffix on mediaKey,
         * so each episode keeps its own resume position. Idempotent; runs on every open.
         */
        const val HISTORY_KEY_BACKFILL_SQL =
            "UPDATE history SET mediaKey = mediaKey || '#' || " +
                "substr(episodeLabel, 1, instr(episodeLabel || ' ', ' ') - 1) " +
                "WHERE episodeLabel IS NOT NULL " +
                "AND episodeLabel GLOB 'S[0-9][0-9]E[0-9]*' " +
                "AND instr(mediaKey, '#') = 0"

        // Schema changes: bump `version` and add AutoMigration(from = old, to = new) to
        // `autoMigrations` in the @Database annotation; schema JSONs live in app/schemas.
    }
}
