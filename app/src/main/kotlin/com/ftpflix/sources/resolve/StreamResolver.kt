package com.ftpflix.sources.resolve

import android.net.Uri
import android.util.Log
import androidx.media3.common.util.UnstableApi
import com.ftpflix.core.config.SourceHealthStore
import com.ftpflix.core.config.SourceSettingsStore
import com.ftpflix.data.local.ResolvedStreamDao
import com.ftpflix.data.local.ResolvedStreamEntity
import com.ftpflix.domain.parser.TitleNormalizer
import com.ftpflix.sources.HttpProbe
import com.ftpflix.sources.circleapi.CircleFtpApi
import com.ftpflix.sources.circleapi.CircleFtpResolver
import com.ftpflix.sources.hdhub.HdHubApi
import com.ftpflix.sources.hdhub.HdHubResolver
import com.ftpflix.sources.roarzone.RoarZoneApi
import com.ftpflix.sources.roarzone.RoarZoneResolver
import com.ftpflix.sources.hyper.HyperApi
import com.ftpflix.sources.hyper.HyperResolver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration.Companion.milliseconds

/**
 * Runs [block] for every source in parallel, but returns the first hit in user order.
 * Once a hit exists, earlier sources get a short grace window before the rest are cancelled.
 */
internal suspend fun <T : Any> firstInOrder(
    items: List<StreamSource>,
    graceMs: Long = 600L,
    block: suspend (StreamSource) -> T?,
): T? = coroutineScope {
    if (items.isEmpty()) return@coroutineScope null
    val pending = items.map { s -> s to async { block(s) } }.toMutableList()
    var result: T? = null
    var resultIndex = Int.MAX_VALUE
    while (pending.isNotEmpty()) {
        if (result != null && pending.none { items.indexOf(it.first) < resultIndex }) break
        val timeout = if (result == null) Long.MAX_VALUE else graceMs
        val completed = withTimeoutOrNull(timeout) {
            select<Pair<StreamSource, Deferred<T?>>> {
                pending.forEach { entry -> entry.second.onAwait { entry } }
            }
        } ?: break
        pending.remove(completed)
        val value = runCatching { completed.second.await() }.getOrNull()
        if (value != null) {
            val index = items.indexOf(completed.first)
            if (index < resultIndex) {
                result = value
                resultIndex = index
            }
        }
    }
    pending.forEach { it.second.cancel() }
    result
}

data class ResolvedStream(
    val url: String,
    val host: String,
    val sizeDisplay: String,
    val headers: Map<String, String> = emptyMap(),
)

// Movie stream resolution in user-defined order, with HEAD-validated caching.
@UnstableApi
@Singleton
class StreamResolver @Inject constructor(
    private val circleApi: CircleFtpResolver,
    private val roarZone: RoarZoneResolver,
    private val hdhub: HdHubResolver,
    private val hyper: HyperResolver,
    private val sourceHealth: SourceHealthStore,
    private val sourceSettings: SourceSettingsStore,
    private val httpProbe: HttpProbe,
    private val resolvedStreamDao: ResolvedStreamDao,
    private val json: Json,
) {
    private val l1ResolveCache = MemoryCache<String, ResolvedStream>(64, L1_RESOLVE_TTL_MS)
    private val negativeCache = ConcurrentHashMap<String, Long>()

    suspend fun resolve(
        title: String,
        year: Int?,
        imdbId: String? = null,
        tmdbId: String? = null,
        force: Boolean = false,
        source: StreamSource = StreamSource.AUTO,
        preferredHeight: Int? = null,
    ): ResolvedStream? {
        val startedAt = System.currentTimeMillis()
        val baseKey = TitleNormalizer.key(title, year)
        // Source order/enabled changes must not reuse stale cached results.
        val settingsTag = sourceFingerprint()
        val roomKey = "$baseKey@$settingsTag"
        // Per-source cache slot so a pinned source/quality doesn't collide with AUTO.
        val cacheKey =
            if (source == StreamSource.AUTO && preferredHeight == null) roomKey
            else "$baseKey|${source.name}|${preferredHeight ?: "best"}@$settingsTag"
        Log.d(TAG, "Resolving stream for title='$title', year=$year, key='$cacheKey', source=$source, force=$force")

        if (!force) {
            l1ResolveCache.get(cacheKey)?.let {
                Log.d(TAG, "L1 cache hit for '$title' (${System.currentTimeMillis() - startedAt} ms)")
                return it
            }
            // Room cache for plain AUTO only.
            if (source == StreamSource.AUTO && preferredHeight == null) {
                val entity = resolvedStreamDao.get(roomKey)
                // RoarZone URLs embed a ~30 min token; skip if the host is disabled.
                val ttl = if (entity?.host == RoarZoneApi.HOST_LABEL) ROARZONE_TTL_MS else RESOLVED_TTL_MS
                val fresh = (entity != null) && ((System.currentTimeMillis() - entity.resolvedAt) <= ttl)
                val hostEnabled = (entity == null) || isHostEnabled(entity.host)
                val cachedHeaders = decodeHeaders(entity?.headers)
                // Trust a fresh cached URL: the player re-resolves on 401/403/404, so resolving
                // does not wait on a probe that presigned hosts often reject.
                if ((entity != null) && fresh && hostEnabled) {
                    Log.d(TAG, "Room cache hit for '$title' (${System.currentTimeMillis() - startedAt} ms)")
                    val cached = ResolvedStream(entity.url, entity.host, entity.sizeDisplay, cachedHeaders)
                    l1ResolveCache.put(cacheKey, cached)
                    return cached
                }
                if (entity != null) Log.d(TAG, "Cached URL stale/disabled for '$title'; re-resolving")
            }
        }

        // Forced resolves always hit the API, skipping the negative cache.
        if (!force) {
            negativeCache[cacheKey]?.let { ts ->
                if ((System.currentTimeMillis() - ts) <= NEGATIVE_TTL_MS) {
                    Log.d(TAG, "Negative cache hit for '$title'")
                    return null
                }
            }
        }

        val stream = resolveFromSources(title, year, imdbId, tmdbId, source, preferredHeight)

        if (stream == null) {
            Log.w(TAG, "FAILED to resolve stream for '$title' [${source.name}] (${System.currentTimeMillis() - startedAt} ms)")
            negativeCache[cacheKey] = System.currentTimeMillis()
            return null
        }

        Log.d(TAG, "SUCCESS resolved '$title' [${source.name}]: ${stream.url} (${System.currentTimeMillis() - startedAt} ms)")
        l1ResolveCache.put(cacheKey, stream)
        // Quality picks are not persisted.
        if (source == StreamSource.AUTO && preferredHeight == null) {
            resolvedStreamDao.upsert(
                ResolvedStreamEntity(
                    key = roomKey,
                    title = title,
                    year = year,
                    url = stream.url,
                    host = stream.host,
                    sizeDisplay = stream.sizeDisplay,
                    resolvedAt = System.currentTimeMillis(),
                    headers = encodeHeaders(stream.headers),
                ),
            )
        }
        return stream
    }

    /** Next best playable stream after [exclude] URLs failed to decode. */
    suspend fun resolveAlternate(
        title: String,
        year: Int?,
        imdbId: String? = null,
        tmdbId: String? = null,
        exclude: Set<String>,
        excludeHosts: Set<String> = emptySet(),
    ): ResolvedStream? {
        val order = sourceSettings.sourceOrder.first()
        val enabled = sourceSettings.enabledSources.first()
        val active = order.filter { it in enabled && it != StreamSource.AUTO }
        if (active.isEmpty()) return null
        suspend fun attempt(preferredHeight: Int?): ResolvedStream? =
            firstInOrder(active) { s ->
                val hit = runSource(s, title, year, imdbId, preferredHeight) ?: return@firstInOrder null
                if (hit.url in exclude || isHostExcluded(hit, excludeHosts)) return@firstInOrder null
                if (!likelyAlive(hit)) return@firstInOrder null
                Log.d(TAG, "resolveAlternate ${s.name} '$title' -> ${hit.url}")
                hit
            }
        // Smaller encodes are often real H.264 even when the 1080p one is mislabeled HEVC.
        attempt(720)?.let { return it }
        return attempt(null)
    }

    /** Prefer attempts over HEAD: only definitive refusals are skipped. */
    private suspend fun likelyAlive(stream: ResolvedStream): Boolean {
        val code = httpProbe.responseCode(stream.url, stream.headers) ?: return true
        return code !in DEAD_HTTP_CODES
    }

    private fun isHostExcluded(stream: ResolvedStream, excludeHosts: Set<String>): Boolean {
        if (stream.host.lowercase() in excludeHosts) return true
        val domain = runCatching { Uri.parse(stream.url).host }.getOrNull()?.lowercase() ?: return false
        return domain in excludeHosts
    }

    // Resolve enabled sources in parallel; wait for all, then pick the first hit in user order.
    private suspend fun resolveFromSources(
        title: String,
        year: Int?,
        imdbId: String?,
        tmdbId: String?,
        source: StreamSource,
        preferredHeight: Int?,
    ): ResolvedStream? {
        // Skip sources disabled in Settings.
        if (source != StreamSource.AUTO && source !in sourceSettings.enabledSources.first()) return null
        when (source) {
            StreamSource.AUTO -> {
                val order = sourceSettings.sourceOrder.first()
                val enabled = sourceSettings.enabledSources.first()
                val active = order.filter { it in enabled }
                if (active.isEmpty()) return null
                val hit = firstInOrder(active) { s ->
                    runSource(s, title, year, imdbId, preferredHeight)?.also {
                        Log.d(TAG, "${s.name} resolved '$title'")
                    }
                }
                if (hit != null) return hit
            }
            StreamSource.CIRCLE_FTP -> tryCircle(title, year, preferredHeight)?.let { return it }
            StreamSource.ROAR_ZONE -> tryRoar(imdbId, title, year, preferredHeight)?.let { return it }
            StreamSource.HD_HUB -> tryHdHub(imdbId, preferredHeight)?.let { return it }
            StreamSource.HYPER -> tryHyper(imdbId, preferredHeight)?.let { return it }
        }
        return null
    }

    private suspend fun runSource(
        s: StreamSource,
        title: String,
        year: Int?,
        imdbId: String?,
        preferredHeight: Int?,
    ): ResolvedStream? = when (s) {
        StreamSource.CIRCLE_FTP -> tryCircle(title, year, preferredHeight)
        StreamSource.ROAR_ZONE -> tryRoar(imdbId, title, year, preferredHeight)
        StreamSource.HD_HUB -> tryHdHub(imdbId, preferredHeight)
        StreamSource.HYPER -> tryHyper(imdbId, preferredHeight)
        StreamSource.AUTO -> null
    }

    private suspend fun tryCircle(title: String, year: Int?, preferredHeight: Int?): ResolvedStream? =
        if (sourceHealth.circleFtpEnabled.first()) {
            runCatchingSuspend {
                withTimeoutOrNull(API_TIMEOUT_MS.milliseconds) {
                    circleApi.resolveMovie(title, year, preferredHeight)
                }
            }.getOrNull()
        } else null

    private suspend fun tryRoar(
        imdbId: String?,
        title: String,
        year: Int?,
        preferredHeight: Int?
    ): ResolvedStream? =
        if (sourceHealth.roarZoneEnabled.first()) {
            runCatchingSuspend {
                withTimeoutOrNull(API_TIMEOUT_MS.milliseconds) {
                    roarZone.resolveMovie(imdbId, title, year, preferredHeight)
                }
            }.getOrNull()
        } else null

    private suspend fun tryHdHub(imdbId: String?, preferredHeight: Int?): ResolvedStream? =
        runCatchingSuspend {
            withTimeoutOrNull(API_TIMEOUT_MS.milliseconds) {
                hdhub.resolveMovie(imdbId, preferredHeight)
            }
        }.getOrNull()

    private suspend fun tryHyper(imdbId: String?, preferredHeight: Int?): ResolvedStream? =
        runCatchingSuspend {
            withTimeoutOrNull(API_TIMEOUT_MS.milliseconds) {
                hyper.resolveMovie(imdbId, preferredHeight)
            }
        }.getOrNull()

    private suspend fun sourceFingerprint(): String {
        val order = sourceSettings.sourceOrder.first()
        val enabled = sourceSettings.enabledSources.first()
        return order.joinToString(",") { it.name } + "|" +
            enabled.sortedBy { it.ordinal }.joinToString(",") { it.name }
    }

    private suspend fun isHostEnabled(host: String): Boolean = when (host) {
        CircleFtpApi.HOST_LABEL -> sourceHealth.circleFtpEnabled.first()
        RoarZoneApi.HOST_LABEL -> sourceHealth.roarZoneEnabled.first()
        // Addon results (HdHub, Hyper) have no health gate.
        HdHubApi.HOST_LABEL, HyperApi.HOST_LABEL -> true
        else -> true
    }

    private inline fun <T> runCatchingSuspend(block: () -> T): Result<T> = try {
        Result.success(block())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Result.failure(e)
    }

    private fun encodeHeaders(headers: Map<String, String>): String? =
        if (headers.isEmpty()) null else runCatching { json.encodeToString(headers) }.getOrNull()

    private fun decodeHeaders(raw: String?): Map<String, String> =
        raw?.let { runCatching { json.decodeFromString<Map<String, String>>(it) }.getOrNull() } ?: emptyMap()

    private class MemoryCache<K, V>(private val capacity: Int, private val ttlMs: Long) {
        private val map = object : LinkedHashMap<K, Pair<Long, V>>(capacity, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, Pair<Long, V>>?): Boolean =
                size > capacity
        }

        @Synchronized
        fun get(key: K): V? {
            val (timestamp, value) = map[key] ?: return null
            if ((System.currentTimeMillis() - timestamp) > ttlMs) {
                map.remove(key)
                return null
            }
            return value
        }

        @Synchronized
        fun put(key: K, value: V) {
            map[key] = System.currentTimeMillis() to value
        }
    }

    companion object {
        private const val TAG = "StreamResolver"
        private const val API_TIMEOUT_MS = 15_000L
        private const val NEGATIVE_TTL_MS = 30_000L
        private const val RESOLVED_TTL_MS = 6 * 60 * 60_000L
        /** RoarZone stream URLs embed the Emby access token; keep them well under its life. */
        private const val ROARZONE_TTL_MS = 25 * 60_000L
        private const val L1_RESOLVE_TTL_MS = 60_000L
        private val DEAD_HTTP_CODES = setOf(401, 403, 404, 410)
    }
}
