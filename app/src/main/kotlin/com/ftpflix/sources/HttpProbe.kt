package com.ftpflix.sources

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/** Cheap ranged GET probes for stream URLs (liveness + size). */
@Singleton
class HttpProbe @Inject constructor(okHttp: OkHttpClient) {

    private val client = okHttp.newBuilder()
        .connectTimeout(2, TimeUnit.SECONDS)
        .readTimeout(2, TimeUnit.SECONDS)
        .build()

    /** Range-GET liveness; many CDNs and presigned links reject HEAD. */
    suspend fun headOk(url: String, headers: Map<String, String> = emptyMap()): Boolean =
        canOpen(url, headers)

    /** Range-GET liveness. */
    suspend fun canOpen(url: String, headers: Map<String, String> = emptyMap()): Boolean =
        withContext(Dispatchers.IO) {
            runCatching {
                client.newCall(rangeRequest(url, headers)).execute().use { resp ->
                    resp.isSuccessful || resp.code == 206
                }
            }.getOrDefault(defaultValue = false)
        }

    /** Content-Length (or Content-Range total) of a direct media URL, or null when unavailable. */
    suspend fun contentLength(url: String, headers: Map<String, String> = emptyMap()): Long? =
        withContext(Dispatchers.IO) {
            val ranged = runCatching {
                client.newCall(rangeRequest(url, headers)).execute().use { resp ->
                    if (!resp.isSuccessful && resp.code != 206) return@use null
                    val total = resp.header("Content-Range")
                        ?.substringAfterLast('/', "")
                        ?.toLongOrNull()
                        ?.takeIf { it > 0 }
                    if (total != null) return@use total
                    if (resp.code == 206) return@use null
                    resp.header("content-length")?.toLongOrNull()?.takeIf { it > 0 }
                }
            }.getOrNull()
            if (ranged != null) return@withContext ranged
            // Fallback for hosts that only answer HEAD with a length.
            runCatching {
                val req = Request.Builder().url(url).head()
                headers.forEach { (k, v) -> req.header(k, v) }
                client.newCall(req.build()).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    resp.header("content-length")?.toLongOrNull()?.takeIf { it > 0 }
                }
            }.getOrNull()
        }

    /** HTTP status of a ranged GET probe, or null when the request itself failed. */
    suspend fun responseCode(url: String, headers: Map<String, String> = emptyMap()): Int? =
        withContext(Dispatchers.IO) {
            runCatching {
                client.newCall(rangeRequest(url, headers)).execute().use { it.code }
            }.getOrNull()
        }

    private fun rangeRequest(url: String, headers: Map<String, String>): Request {
        val req = Request.Builder().url(url).header("Range", "bytes=0-0")
        headers.forEach { (k, v) -> req.header(k, v) }
        return req.build()
    }
}
