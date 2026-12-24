package com.ftpflix.core.playback

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

object RangeProbe {
    private data class Verdict(val supportsRange: Boolean, val atMillis: Long)

    private data class Status(val code: Int, val atMillis: Long)

    private val verdicts = ConcurrentHashMap<String, Verdict>()
    private val statuses = ConcurrentHashMap<String, Status>()

    /** Request headers are part of the identity: same URL with other headers can answer differently. */
    private fun key(url: String, headers: Map<String, String>): String =
        if (headers.isEmpty()) url
        else url + "|" + headers.toSortedMap().entries.joinToString(";") { "${it.key}=${it.value}" }

    private fun fresh(v: Verdict?): Boolean = v != null && System.currentTimeMillis() - v.atMillis <= TTL_MILLIS

    private fun fresh(s: Status?): Boolean = s != null && System.currentTimeMillis() - s.atMillis <= TTL_MILLIS

    fun verdict(url: String, headers: Map<String, String> = emptyMap()): Boolean? {
        val v = verdicts[key(url, headers)] ?: return null
        if (!fresh(v)) return null
        return v.supportsRange
    }

    fun status(url: String, headers: Map<String, String> = emptyMap()): Int? {
        val s = statuses[key(url, headers)] ?: return null
        if (!fresh(s)) return null
        return s.code
    }

    internal fun record(url: String, supportsRange: Boolean, code: Int? = null) {
        val now = System.currentTimeMillis()
        verdicts[url] = Verdict(supportsRange, now)
        if (code != null) statuses[url] = Status(code, now)
    }

    suspend fun warmup(client: OkHttpClient, url: String, headers: Map<String, String>) {
        val cacheKey = key(url, headers)
        if (fresh(verdicts[cacheKey]) && fresh(statuses[cacheKey])) return
        val result = withContext(Dispatchers.IO) { probe(client, url, headers) } ?: return
        val now = System.currentTimeMillis()
        result.supportsRange?.let { verdicts[cacheKey] = Verdict(it, now) }
        statuses[cacheKey] = Status(result.code, now)
        evictIfNeeded()
    }

    private fun probe(client: OkHttpClient, url: String, headers: Map<String, String>): ProbeResult? {
        val req = Request.Builder().url(url).header("Range", "bytes=0-0")
        headers.forEach { (k, v) -> req.header(k, v) }
        return try {
            client.newCall(req.build()).execute().use { resp ->
                ProbeResult(
                    code = resp.code,
                    supportsRange = when {
                        resp.code == 206 && resp.header("Content-Range") != null -> true
                        resp.code in 200..299 -> false
                        else -> null
                    },
                )
            }
        } catch (_: IOException) {
            null
        }
    }

    private class ProbeResult(val code: Int, val supportsRange: Boolean?)

    private fun evictIfNeeded() {
        if (statuses.size <= MAX_ENTRIES) return
        val oldest = statuses.minByOrNull { it.value.atMillis } ?: return
        statuses.remove(oldest.key)
        verdicts.remove(oldest.key)
    }

    private const val MAX_ENTRIES = 512
    private const val TTL_MILLIS = 30 * 60_000L
}
