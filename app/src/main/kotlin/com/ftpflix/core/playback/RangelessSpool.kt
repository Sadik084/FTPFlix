package com.ftpflix.core.playback

import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** HTTP failure on the spool path, carrying the status code so callers can detect dead URLs. */
class SpoolHttpException(val code: Int) : IOException("HTTP $code")

@OptIn(UnstableApi::class)
class RangelessSpool(
    private val client: OkHttpClient,
    private val url: String,
    private val headers: Map<String, String>,
    dir: File,
) {
    private val lock = ReentrantLock()
    private val cond = lock.newCondition()
    private val file = File.createTempFile("spool_", ".tmp", dir)
    private val writer = RandomAccessFile(file, "rw")
    private val reader = RandomAccessFile(file, "r")
    private var downloaded = 0L
    private var done = false
    private var error: IOException? = null
    @Volatile private var released = false
    @Volatile var totalLength: Long = C.LENGTH_UNSET.toLong()
        private set
    private var response: Response? = null

    @Synchronized
    fun start() {
        if (response != null) return
        if (released) throw IOException("Spool released")
        val builder = Request.Builder().url(url)
        headers.forEach { (k, v) -> builder.header(k, v) }
        val resp = client.newCall(builder.build()).execute()
        if (!resp.isSuccessful) {
            val code = resp.code
            resp.close()
            throw SpoolHttpException(code)
        }
        val length = resp.body.contentLength()
        if (length > MAX_SPOOL_BYTES) {
            resp.close()
            throw IOException("Spool size limit reached")
        }
        response = resp
        totalLength = length.takeIf { it > 0 } ?: C.LENGTH_UNSET.toLong()
        Thread({ pump(resp) }, "SpoolDownloader").apply { isDaemon = true }.start()
    }

    private fun pump(resp: Response) {
        try {
            val body = resp.body
            body.byteStream().use { input ->
                val buf = ByteArray(64 * 1024)
                while (!released) {
                    if (file.freeSpace < MIN_FREE_DISK_BYTES) throw IOException("Spool disk low")
                    val n = input.read(buf)
                    if (n == -1) break
                    if (downloaded + n > MAX_SPOOL_BYTES) throw IOException("Spool size limit reached")
                    writer.write(buf, 0, n)
                    lock.withLock {
                        downloaded += n
                        cond.signalAll()
                    }
                }
            }
        } catch (e: IOException) {
            if (!released) lock.withLock { error = e }
        } finally {
            lock.withLock {
                done = true
                cond.signalAll()
            }
        }
    }

    fun readAt(pos: Long, dst: ByteArray, off: Int, len: Int): Int {
        var avail: Long
        lock.withLock {
            val deadline = System.nanoTime() + STALL_TIMEOUT_NANOS
            while (pos >= downloaded && !done && !released) {
                if (System.nanoTime() > deadline) throw IOException("Spool stalled")
                cond.await(250, TimeUnit.MILLISECONDS)
            }
            error?.let { if (pos >= downloaded) throw it }
            if (released) throw IOException("Spool released")
            avail = downloaded - pos
        }
        if (avail <= 0) return C.RESULT_END_OF_INPUT
        val n = minOf(len.toLong(), avail).toInt()
        return synchronized(reader) {
            reader.seek(pos)
            reader.read(dst, off, n)
        }
    }

    fun release() {
        if (released) return
        released = true
        lock.withLock { cond.signalAll() }
        runCatching { response?.close() }
        runCatching { writer.close() }
        runCatching { reader.close() }
        file.delete()
    }

    companion object {
        const val MAX_SPOOL_BYTES = 4L * 1024 * 1024 * 1024
        private const val STALL_TIMEOUT_NANOS = 60_000_000_000L
        private const val MIN_FREE_DISK_BYTES = 128L * 1024 * 1024
    }
}
