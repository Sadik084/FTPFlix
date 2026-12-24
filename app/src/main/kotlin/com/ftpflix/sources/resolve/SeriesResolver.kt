package com.ftpflix.sources.resolve

import android.util.Log
import androidx.media3.common.util.UnstableApi
import com.ftpflix.core.config.SourceHealthStore
import com.ftpflix.core.config.SourceSettingsStore
import com.ftpflix.domain.parser.TitleNormalizer
import com.ftpflix.sources.circleapi.CircleFtpResolver
import com.ftpflix.sources.hdhub.HdHubApi
import com.ftpflix.sources.hdhub.HdHubResolver
import com.ftpflix.sources.roarzone.RoarZoneApi
import com.ftpflix.sources.roarzone.RoarZoneResolver
import com.ftpflix.sources.hyper.HyperApi
import com.ftpflix.sources.hyper.HyperResolver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration.Companion.milliseconds

// TV series resolution, same user-ordered cascade as movies.
@UnstableApi
@Singleton
class SeriesResolver @Inject constructor(
    private val circleApi: CircleFtpResolver,
    private val roarZone: RoarZoneResolver,
    private val hdhub: HdHubResolver,
    private val hyper: HyperResolver,
    private val sourceHealth: SourceHealthStore,
    private val sourceSettings: SourceSettingsStore,
) {
    private val catalogCache = MemoryCache<String, SeriesCatalog>(32, CATALOG_TTL_MS)

    suspend fun resolveSeries(
        title: String,
        year: Int?,
        imdbId: String? = null,
        seasonCount: Int? = null,
    ): SeriesCatalog? {
        val startedAt = System.currentTimeMillis()
        val key = TitleNormalizer.key(title, year) + "@" + sourceFingerprint()
        Log.d(TAG, "resolveSeries title='$title', year=$year, key='$key'")

        catalogCache.get(key)?.let {
            Log.d(TAG, "Catalog cache hit for '$title' (${it.seasons.size} seasons)")
            return it
        }

        // Ask all browse sources at once, then keep the first one in user order that has episodes.
        val order = sourceSettings.sourceOrder.first()
        val enabled = sourceSettings.enabledSources.first()
        val browse = order.filter { it == StreamSource.CIRCLE_FTP || it == StreamSource.ROAR_ZONE }
            .filter { it in enabled }
        val winner = firstInOrder(browse) { s ->
            rawEpisodesFrom(s, title, year, imdbId, seasonCount)
                .takeIf { it.isNotEmpty() }
                ?.let { s to it }
        } ?: return null
        val episodes = winner.second

        val catalog = buildCatalog(title, episodes)
        catalogCache.put(key, catalog)
        val catalogSeasons = catalog.seasons.size
        val catalogStreams = episodes.size
        val elapsedMs = System.currentTimeMillis() - startedAt
        Log.d(TAG, "Series '$title' from ${winner.first.name}: $catalogSeasons seasons, $catalogStreams episode streams ($elapsedMs ms)")
        return catalog
    }

    // Rebuilds a catalog from a pinned source; HdHub returns null (resolves per episode).
    suspend fun resolveSeriesPinned(
        source: StreamSource,
        title: String,
        year: Int?,
        imdbId: String?,
        seasonCount: Int?,
    ): SeriesCatalog? {
        if (source == StreamSource.AUTO) {
            return resolveSeries(title, year, imdbId, seasonCount)
        }
        // Respect the user's enabled set: a source disabled in Settings is skipped entirely.
        if (source !in sourceSettings.enabledSources.first()) return null
        // Bypass the AUTO cache so a pinned source doesn't get another source's URLs.
        val episodes = when (source) {
            StreamSource.CIRCLE_FTP -> {
                if (!sourceHealth.circleFtpEnabled.first()) emptyList()
                else runCatchingSuspend {
                    withTimeoutOrNull(API_TIMEOUT_MS.milliseconds) {
                        circleApi.resolveSeries(title, year, null)
                    }
                }.getOrNull().orEmpty()
            }
            StreamSource.ROAR_ZONE -> {
                if (!sourceHealth.roarZoneEnabled.first()) emptyList()
                else runCatchingSuspend {
                    withTimeoutOrNull(API_TIMEOUT_MS.milliseconds) {
                        roarZone.resolveSeries(imdbId, title, seasonCount, null)
                    }
                }.getOrNull().orEmpty()
            }
            else -> emptyList() // HdHub has no browse endpoint; resolves per episode at play time.
        }

        if (episodes.isEmpty()) {
            Log.w(TAG, "No episodes from ${source.name} for series '$title'")
            return null
        }
        val catalog = buildCatalog(title, episodes)
        return catalog
    }

    /** Raw episode list from one source, not collapsed to the best-per-episode stream. */
    private suspend fun rawEpisodesFrom(
        source: StreamSource,
        title: String,
        year: Int?,
        imdbId: String?,
        seasonCount: Int?,
    ): List<EpisodeStream> = when (source) {
        StreamSource.CIRCLE_FTP ->
            if (sourceHealth.circleFtpEnabled.first()) {
                runCatchingSuspend {
                    withTimeoutOrNull(API_TIMEOUT_MS.milliseconds) {
                        circleApi.resolveSeries(title, year, null)
                    }
                }.getOrNull().orEmpty()
            } else emptyList()
        StreamSource.ROAR_ZONE ->
            if (sourceHealth.roarZoneEnabled.first()) {
                runCatchingSuspend {
                    withTimeoutOrNull(API_TIMEOUT_MS.milliseconds) {
                        roarZone.resolveSeries(imdbId, title, seasonCount, null)
                    }
                }.getOrNull().orEmpty()
            } else emptyList()
        else -> emptyList()
    }

    private val resolutionTag = Regex("""\b(2160|1440|1080|720|576|480)p\b""")

    private fun resolutionOf(text: String): String? =
        resolutionTag.find(text)?.groupValues?.get(1)?.toIntOrNull()?.let { "${it}p" }

    private fun sourceForHost(url: String): StreamSource? = when {
        url.contains("circleftp", ignoreCase = true) -> StreamSource.CIRCLE_FTP
        url.contains("roarzone", ignoreCase = true) -> StreamSource.ROAR_ZONE
        else -> null
    }

    private suspend fun sourceFingerprint(): String {
        val order = sourceSettings.sourceOrder.first()
        val enabled = sourceSettings.enabledSources.first()
        return order.joinToString(",") { it.name } + "|" +
            enabled.sortedBy { it.ordinal }.joinToString(",") { it.name }
    }

    /** Resolves a catalog episode that was listed without a play URL (RoarZone). */
    suspend fun resolvePendingEpisode(episode: EpisodeStream): EpisodeStream? {
        val itemId = episode.lazyItemId ?: return null
        if (episode.host != RoarZoneApi.HOST_LABEL) return null
        return roarZone.hydrate(episode, itemId)
    }

    /** Another playable stream for the same episode, preferring the failed resolution in the same source. */
    suspend fun alternateEpisode(
        title: String,
        year: Int?,
        imdbId: String?,
        seasonCount: Int?,
        season: Int?,
        episode: Int?,
        failedUrl: String,
        exclude: Set<String>,
    ): EpisodeStream? {
        if (season == null || episode == null) return null
        val order = sourceSettings.sourceOrder.first()
        val enabled = sourceSettings.enabledSources.first()
        val failedSource = sourceForHost(failedUrl)

        suspend fun pick(candidates: List<EpisodeStream>, preferRes: String?): EpisodeStream? {
            val fit = candidates.filter {
                it.season == season && it.episode == episode &&
                    it.url !in exclude && (it.url.isNotBlank() || it.lazyItemId != null)
            }
            val ordered = fit.sortedByDescending { preferRes != null && resolutionOf(it.title) == preferRes }
            for (candidate in ordered) {
                val ready = if (candidate.url.isBlank() && candidate.lazyItemId != null) {
                    resolvePendingEpisode(candidate)
                } else candidate
                if (ready != null && ready.url.isNotBlank() && ready.url !in exclude) return ready
            }
            return null
        }

        if (failedSource != null && failedSource in enabled) {
            val sameSource = rawEpisodesFrom(failedSource, title, year, imdbId, seasonCount)
            pick(sameSource, resolutionOf(failedUrl))?.let { return it }
        }

        for (s in order) {
            if (s !in enabled || s == failedSource) continue
            val candidates = rawEpisodesFrom(s, title, year, imdbId, seasonCount)
            pick(candidates, null)?.let { return it }
        }

        // Addons resolve one episode on demand; walk them in the user's order.
        if (imdbId == null) return null
        for (s in order) {
            if (!s.isAddon || s !in enabled) continue
            val episodeResolved = when (s) {
                StreamSource.HD_HUB ->
                    runCatchingSuspend {
                        withTimeoutOrNull(API_TIMEOUT_MS.milliseconds) {
                            hdhub.resolveEpisode(imdbId, season, episode, null)
                        }
                    }.getOrNull()
                StreamSource.HYPER ->
                    runCatchingSuspend {
                        withTimeoutOrNull(API_TIMEOUT_MS.milliseconds) {
                            hyper.resolveEpisode(imdbId, season, episode, null)
                        }
                    }.getOrNull()
                else -> null
            }
            if (episodeResolved != null && episodeResolved.url !in exclude) {
                return EpisodeStream(
                    url = episodeResolved.url,
                    host = if (s == StreamSource.HYPER) HyperApi.HOST_LABEL else HdHubApi.HOST_LABEL,
                    title = "",
                    season = season,
                    episode = episode,
                    sizeDisplay = episodeResolved.sizeDisplay,
                    score = 300,
                    headers = episodeResolved.headers,
                )
            }
        }
        return null
    }

    private fun EpisodeStream.isValidPlacement(): Boolean =
        (season != null) && (season > 0) && (score > 0)

    private fun EpisodeStream.requiredSeason(): Int = season!!

    private fun buildCatalog(title: String, episodes: List<EpisodeStream>): SeriesCatalog {
        val validEpisodes = episodes.filter { it.isValidPlacement() }
        if (validEpisodes.isEmpty()) {
            return SeriesCatalog(title = title, seasons = emptyMap(), bestGuess = null)
        }

        val groupedBySeason = validEpisodes.groupBy { it.requiredSeason() }
        val seasonsMap = LinkedHashMap<Int, SeriesSeason>()

        for ((seasonNum, seasonStreams) in groupedBySeason.entries.sortedBy { (key, _) -> key }) {
            val groupedByEpisode = seasonStreams.groupBy(EpisodeStream::episode)
            val cleanEpisodes = ArrayList<EpisodeStream>()

            for ((_, epStreams) in groupedByEpisode.entries.sortedBy { (key, _) -> key ?: Int.MAX_VALUE }) {
                val bestStream = epStreams.maxByOrNull(EpisodeStream::score) ?: continue
                val displayTitle = formatEpisodeDisplayTitle(bestStream.title, bestStream.episode ?: 0)
                cleanEpisodes.add(bestStream.copy(title = displayTitle))
            }

            seasonsMap[seasonNum] = SeriesSeason(number = seasonNum, episodes = cleanEpisodes)
        }

        val bestGuess = seasonsMap.values.firstOrNull()?.episodes?.firstOrNull()
        return SeriesCatalog(title = title, seasons = seasonsMap, bestGuess = bestGuess)
    }

    private fun formatEpisodeDisplayTitle(rawFileName: String, episode: Int): String {
        val epNumStr = "Episode $episode"

        val titlePatterns = listOf(
            Regex("""(?i)\b(?:episode|ep)\.?\s*\d{1,3}\s*[-:–—\s]+\s*([A-Za-z0-9][^\-]*?)\s*$"""),
            Regex("""(?i)-\s*\d{1,3}[.\s-]+\s*([A-Za-z0-9][^\-]*?)\s*$"""),
            Regex("""(?i)\b(?:episode|ep)\.?\s*\d{1,3}\s*[-:–—\s]+\s*(.*)$"""),
        )
        for (pattern in titlePatterns) {
            val m = pattern.find(rawFileName) ?: continue
            var title = m.groupValues[1].trim()
            title = title.replace(Regex("""(?i)\b(1080p|720p|480p|bluray|hdtv|web[- ]?dl|webrip|dvdrip|h264|x264|x265|hevc|10bit|ddp?5\.1|aac|ac3|dts|atmos|ingot|nodlabs|rovers|shortbrehd|hd4u|cinefeel|deflate|smurf|ggwp|b2b|caffeine|imagine|mkv|mp4|avi|webm)\b"""), "")
                .replace(Regex("""\s+"""), " ").trim(' ', '-', '_', '.', ',')
            if (title.length >= 3) {
                return "$epNumStr - ${title.replaceFirstChar { it.uppercase() }}"
            }
        }

        return epNumStr
    }

    private inline fun <T> runCatchingSuspend(block: () -> T): Result<T> = try {
        Result.success(block())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Result.failure(e)
    }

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
        private const val TAG = "SeriesResolver"
        private const val API_TIMEOUT_MS = 15_000L
        private const val CATALOG_TTL_MS = 600_000L
    }
}
