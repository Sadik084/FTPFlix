package com.ftpflix.data.local

import android.content.Context
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object DatabaseModule {

    @Provides
    @Singleton
    fun provideDatabase(@ApplicationContext context: Context): FtpDatabase =
        Room.databaseBuilder(context, FtpDatabase::class.java, FtpDatabase.NAME)
            .addMigrations(FtpDatabase.MIGRATION_10_11)
            .addCallback(object : RoomDatabase.Callback() {
                override fun onOpen(db: SupportSQLiteDatabase) {
                    db.execSQL(FtpDatabase.HISTORY_KEY_BACKFILL_SQL)
                }
            })
            // v4–v9 fall back destructively once; v10+ upgrade via the migration above.
            .fallbackToDestructiveMigrationFrom(true, 1, 2, 3, 4, 5, 6, 7, 8, 9)
            .build()

    @Provides
    fun provideCardDao(db: FtpDatabase): CardDao = db.cardDao()

    @Provides
    fun provideMetadataDao(db: FtpDatabase): MetadataDao = db.metadataDao()

    @Provides
    fun provideHistoryDao(db: FtpDatabase): HistoryDao = db.historyDao()

    @Provides
    fun provideMyListDao(db: FtpDatabase): MyListDao = db.myListDao()

    @Provides
    fun provideResolvedStreamDao(db: FtpDatabase): ResolvedStreamDao = db.resolvedStreamDao()

    @Provides
    fun provideFeedItemDao(db: FtpDatabase): FeedItemDao = db.feedItemDao()
}
