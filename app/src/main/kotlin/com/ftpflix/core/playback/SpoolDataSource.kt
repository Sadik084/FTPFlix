package com.ftpflix.core.playback

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSpec
import okhttp3.OkHttpClient
import java.io.File
import java.io.IOException

@OptIn(UnstableApi::class)
class SpoolDataSource(
    private val client: OkHttpClient,
    private val dir: File,
    private val headers: Map<String, String>,
) : BaseDataSource(/* isNetwork = */ true) {

    private var spool: RangelessSpool? = null
    private var uri: Uri? = null
    private var pos = 0L
    private var remaining = C.LENGTH_UNSET.toLong()
    private var opened = false

    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        uri = dataSpec.uri
        val url = dataSpec.uri.toString()
        val s = SpoolRegistry.get(client, url, headers, dir)
        try {
            s.start()
        } catch (e: IOException) {
            // Drop the dead entry and temp file so the next attempt starts clean.
            SpoolRegistry.release(url, headers)
            throw e
        }
        spool = s
        pos = dataSpec.position
        val total = s.totalLength
        remaining = when {
            dataSpec.length != C.LENGTH_UNSET.toLong() -> dataSpec.length
            total != C.LENGTH_UNSET.toLong() -> (total - pos).coerceAtLeast(0)
            else -> C.LENGTH_UNSET.toLong()
        }
        opened = true
        transferStarted(dataSpec)
        return remaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remaining == 0L) return C.RESULT_END_OF_INPUT
        val want = if (remaining == C.LENGTH_UNSET.toLong()) length else minOf(length.toLong(), remaining).toInt()
        val n = spool!!.readAt(pos, buffer, offset, want)
        if (n == C.RESULT_END_OF_INPUT) return n
        pos += n
        if (remaining != C.LENGTH_UNSET.toLong()) remaining -= n
        bytesTransferred(n)
        return n
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        if (opened) {
            opened = false
            transferEnded()
        }
        spool = null
    }
}
