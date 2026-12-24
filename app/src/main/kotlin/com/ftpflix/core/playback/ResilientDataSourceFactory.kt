package com.ftpflix.core.playback

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import okhttp3.OkHttpClient
import java.io.File
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

@OptIn(UnstableApi::class)
class ResilientDataSourceFactory(
    private val context: Context,
    upstream: HttpDataSource.Factory,
    okHttp: OkHttpClient,
) : DataSource.Factory {

    private val cacheFactory: DataSource.Factory = PlayerFactory.cacheDataSourceFactory(context, upstream)

    private val spoolClient = okHttp.newBuilder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    private val decider = SpoolDecider(context.cacheDir)

    @Volatile
    var requestHeaders: Map<String, String> = emptyMap()

    fun noteLength(url: String, length: Long) = decider.noteLength(url, length)

    override fun createDataSource(): DataSource =
        ResilientDataSource(cacheFactory, spoolClient, context.cacheDir, decider) { requestHeaders }

    @OptIn(UnstableApi::class)
    private class ResilientDataSource(
        private val cacheFactory: DataSource.Factory,
        private val spoolClient: OkHttpClient,
        private val dir: File,
        private val decider: SpoolDecider,
        private val headers: () -> Map<String, String>,
    ) : DataSource {

        private var delegate: DataSource? = null
        private var listener: TransferListener? = null

        override fun addTransferListener(transferListener: TransferListener) {
            listener = transferListener
            delegate?.addTransferListener(transferListener)
        }

        override fun open(dataSpec: DataSpec): Long {
            val url = dataSpec.uri.toString()
            val requestHeaders = headers()
            val spool = decider.useSpool(url, requestHeaders)
            val tag = if (spool) "spool" else "cache"
            if (loggedPaths.add(tag + "|" + dataSpec.uri)) {
                Log.i(TAG, "playback path=$tag url=${dataSpec.uri}")
            }
            val d = if (spool) {
                SpoolDataSource(spoolClient, dir, requestHeaders)
            } else {
                cacheFactory.createDataSource()
            }
            delegate = d
            listener?.let(d::addTransferListener)
            return d.open(dataSpec)
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
            delegate!!.read(buffer, offset, length)

        override fun getUri(): Uri? = delegate?.uri

        override fun close() {
            val d = delegate ?: return
            delegate = null
            d.close()
        }

        private companion object {
            const val TAG = "ResilientDataSource"
            val loggedPaths = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
        }
    }
}

@OptIn(UnstableApi::class)
internal class SpoolDecider(
    private val dir: File,
    private val freeSpace: () -> Long = { dir.usableSpace },
) {
    private val lengths = ConcurrentHashMap<String, Long>()

    fun noteLength(url: String, length: Long) {
        if (length > 0) lengths[url] = length
    }

    fun useSpool(url: String, headers: Map<String, String>): Boolean {
        // HLS/DASH manifests answer 200 to every request; keep them out of the disk spool.
        val path = url.substringBefore('?').substringBefore('#').lowercase()
        if (path.endsWith(".m3u8") || path.endsWith(".mpd")) return false
        if (RangeProbe.verdict(url, headers) != false) return false
        val known = lengths[url]
        if (known != null && known > RangelessSpool.MAX_SPOOL_BYTES) return false
        val required = (known ?: 0L) + MIN_FREE_SPACE
        return freeSpace() > required
    }

    private companion object {
        const val MIN_FREE_SPACE = 200L * 1024 * 1024
    }
}
