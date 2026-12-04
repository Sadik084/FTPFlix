package com.ftpflix.sources

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/** Cheap HEAD probes for cached stream URLs (liveness + size). */
@Singleton
class HttpProbe @Inject constructor(okHttp: OkHttpClient) {

    private val client = okHttp.newBuilder()
        .connectTimeout(2, TimeUnit.SECONDS)
        .readTimeout(2, TimeUnit.SECONDS)
        .build()

    suspend fun headOk(url: String, headers: Map<String, String> = emptyMap()): Boolean =
        withContext(Dispatchers.IO) {
            runCatching {
                val req = Request.Builder().url(url).head()
                headers.forEach { (k, v) -> req.header(k, v) }
                client.newCall(req.build()).execute().use { it.isSuccessful }
            }.getOrDefault(defaultValue = false)
        }

    /** Range-GET liveness; some hosts (presigned) reject HEAD. */
    suspend fun canOpen(url: String, headers: Map<String, String> = emptyMap()): Boolean =
        withContext(Dispatchers.IO) {
            runCatching {
                val req = Request.Builder().url(url).header("Range", "bytes=0-0")
                headers.forEach { (k, v) -> req.header(k, v) }
                client.newCall(req.build()).execute().use { resp ->
                    resp.isSuccessful || resp.code == 206
                }
            }.getOrDefault(defaultValue = false)
        }

    /** Content-Length of a direct media URL, or null when unavailable. */
    suspend fun contentLength(url: String, headers: Map<String, String> = emptyMap()): Long? =
        withContext(Dispatchers.IO) {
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
                val req = Request.Builder().url(url).header("Range", "bytes=0-0")
                headers.forEach { (k, v) -> req.header(k, v) }
                client.newCall(req.build()).execute().use { it.code }
            }.getOrNull()
        }
}
