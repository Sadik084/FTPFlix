package com.ftpflix.core.playback

import android.content.Context
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.exoplayer.DefaultLoadControl
import java.io.File

@OptIn(UnstableApi::class)
object PlayerFactory {
    private var cache: SimpleCache? = null

    @Synchronized
    private fun cache(ctx: Context): SimpleCache? = cache ?: runCatching {
        SimpleCache(
            File(ctx.cacheDir, "media_cache"),
            LeastRecentlyUsedCacheEvictor(CACHE_MAX_BYTES),
            StandaloneDatabaseProvider(ctx)
        )
    }.getOrNull()?.also { cache = it }

    fun loadControl() = DefaultLoadControl.Builder()
        .setBufferDurationsMs(10_000, 25_000, 2_000, 4_000)
        // HD streams are 10-25 Mbps; a 20 MB byte cap stalled them every few seconds.
        .setTargetBufferBytes(128 * 1024 * 1024)
        .setPrioritizeTimeOverSizeThresholds(true)
        .build()

    fun cacheDataSourceFactory(ctx: Context, upstream: DataSource.Factory): DataSource.Factory {
        val c = cache(ctx) ?: return upstream
        return CacheDataSource.Factory()
            .setCache(c)
            .setUpstreamDataSourceFactory(upstream)
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
    }

    fun releaseCache() {
        cache?.release()
        cache = null
    }

    private const val CACHE_MAX_BYTES = 150L * 1024 * 1024
}
