package com.ftpflix.data.repository

import android.content.Context
import com.ftpflix.BuildConfig
import com.ftpflix.data.local.FeedItemDao
import com.ftpflix.data.local.FeedItemEntity
import com.ftpflix.data.remote.TmdbMovie
import com.ftpflix.data.remote.TmdbService
import dagger.hilt.android.qualifiers.ApplicationContext
import androidx.core.content.edit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.time.LocalDate
import kotlin.random.Random
import kotlin.time.Duration.Companion.milliseconds
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class TmdbFeedRepository @Inject constructor(
    private val tmdb: TmdbService,
    private val feedDao: FeedItemDao,
    @ApplicationContext private val context: Context
) {
    private val apiKey = BuildConfig.TMDB_API_KEY

    private val prefs = context.getSharedPreferences("feed_state", Context.MODE_PRIVATE)
    private val keyRefreshedAt = "refreshed_at"
    private val keyShelfStamps = "shelf_stamps"

    // Cached snapshot is stale after 12h.
    private val staleTtlMs = 12L * 60 * 60 * 1000

    fun lastRefreshedAt(): Long = prefs.getLong(keyRefreshedAt, 0L)

    /** Last successful refresh time for a specific shelf; 0 when never refreshed. */
    @Suppress("unused")
    fun shelfRefreshedAt(shelfId: String): Long =
        prefs.getStringSet(keyShelfStamps, emptySet())
            ?.firstOrNull { it.substringBefore(':') == shelfId }
            ?.substringAfter(':')?.toLongOrNull() ?: 0L

    private fun recordShelfRefreshed(shelfId: String) {
        prefs.edit {
            val stamps = prefs.getStringSet(keyShelfStamps, emptySet())!!.toMutableSet()
            stamps.removeAll { it.substringBefore(':') == shelfId }
            stamps += "$shelfId:${System.currentTimeMillis()}"
            putStringSet(keyShelfStamps, stamps)
        }
    }

    suspend fun needsRefresh(): Boolean {
        if (feedDao.count() == 0) return true
        return CORE_SHELF_IDS.any { feedDao.countForShelf(it) == 0 } ||
            System.currentTimeMillis() - lastRefreshedAt() > staleTtlMs
    }


    // Random page per refresh for variety.
    suspend fun refresh() = withContext(Dispatchers.IO) {
        val now = LocalDate.now()
        val today = now.toString()
        val movieWindowStart = now.minusDays(NEW_MOVIE_WINDOW_DAYS).toString()
        val tvWindowStart = now.minusDays(NEW_TV_WINDOW_DAYS).toString()
        val page = Random.nextInt(1, 7)
        val watchRegion = WATCH_REGIONS[Random.nextInt(WATCH_REGIONS.size)]

        data class ShelfFetch(val id: String, val kind: String, val result: Result<List<TmdbMovie>>)

        coroutineScope {
            val movieGenresD = async { safeCall { tmdb.movieGenres(apiKey).genres } }
            val tvGenresD = async { safeCall { tmdb.tvGenres(apiKey).genres } }

            val shelfFetches = listOf(
                async { ShelfFetch("trending", "movie", fetchWithRetry { tmdb.trending("movie", apiKey, page).results }) },
                async { ShelfFetch("trending_tv", "series", fetchWithRetry { tmdb.trending("tv", apiKey, page).results }) },
                async { ShelfFetch("popular", "movie", fetchWithRetry { tmdb.discover("movie", apiKey, sortBy = "popularity.desc", page = page, primaryReleaseDateLte = today, withReleaseType = MOVIE_RELEASE_TYPES, withRuntimeGte = MIN_MOVIE_RUNTIME_MIN, withWatchProviders = WATCH_PROVIDERS, watchRegion = watchRegion).results }) },
                async { ShelfFetch("new", "movie", fetchWithRetry { tmdb.discover("movie", apiKey, sortBy = "primary_release_date.desc", primaryReleaseDateGte = movieWindowStart, primaryReleaseDateLte = today, withReleaseType = MOVIE_RELEASE_TYPES, withRuntimeGte = MIN_MOVIE_RUNTIME_MIN, withWatchProviders = WATCH_PROVIDERS, watchRegion = watchRegion).results }) },
                async { ShelfFetch("popular_tv", "series", fetchWithRetry { tmdb.discover("tv", apiKey, sortBy = "popularity.desc", page = page, firstAirDateLte = today, withType = TV_TYPES, withWatchProviders = WATCH_PROVIDERS, watchRegion = watchRegion).results }) },
                async {
                    val onAir = fetchWithRetry {
                        tmdb.discover("tv", apiKey, sortBy = "first_air_date.desc", withStatus = RETURNING_SERIES_STATUS, firstAirDateGte = tvWindowStart, firstAirDateLte = today, withType = TV_TYPES, withWatchProviders = WATCH_PROVIDERS, watchRegion = watchRegion).results
                    }.getOrDefault(emptyList())
                    val window = fetchWithRetry {
                        tmdb.discover("tv", apiKey, sortBy = "first_air_date.desc", firstAirDateGte = tvWindowStart, firstAirDateLte = today, withType = TV_TYPES, withWatchProviders = WATCH_PROVIDERS, watchRegion = watchRegion).results
                    }.getOrDefault(emptyList())
                    ShelfFetch("new_tv", "series", Result.success((onAir + window).distinctBy { it.id }))
                },
            )

            val movieGenreNames = movieGenresD.await().getOrDefault(emptyList()).associateBy({ it.id }, { it.name })
            val tvGenreNames = tvGenresD.await().getOrDefault(emptyList()).associateBy({ it.id }, { it.name })

            fun buildShelf(fetch: ShelfFetch): List<FeedItemEntity> {
                val raw = fetch.result.getOrNull() ?: return emptyList()
                val genreNames = if (fetch.kind == "series") tvGenreNames else movieGenreNames
                val currentYear = today.take(4)

                fun collect(minVotes: Int, sameYearOnly: Boolean): List<FeedItemEntity> {
                    val entries = mutableListOf<FeedItemEntity>()
                    var rank = 0
                    for (m in raw) {
                        val date = if (fetch.kind == "series") m.firstAirDate else m.releaseDate
                        if (date != null && date > today) continue
                        if (m.voteCount < minVotes) continue
                        if (sameYearOnly && date?.take(4) != currentYear) continue
                        val title = if (fetch.kind == "series") m.name.ifBlank { m.title } else m.title.ifBlank { m.name }
                        if (title.isBlank()) continue
                        if (m.posterPath == null || m.backdropPath == null) continue
                        if (m.overview.isBlank()) continue
                        entries += FeedItemEntity(
                            id = "${fetch.id}:${m.id}",
                            shelfId = fetch.id,
                            rank = rank++,
                            kind = fetch.kind,
                            tmdbId = m.id,
                            title = title,
                            year = date?.take(4)?.toIntOrNull(),
                            posterUrl = "https://image.tmdb.org/t/p/w500${m.posterPath}",
                        backdropUrl = "https://image.tmdb.org/t/p/w1280${m.backdropPath}",
                            genres = m.genreIds.mapNotNull { genreNames[it] }.joinToString(","),
                            popularity = m.popularity
                        )
                    }
                    return entries
                }

                val preferred = collect(minVotesFor(fetch.id, fetch.kind), sameYearOnly = false)
                if (preferred.isNotEmpty()) return preferred.take(PER_SHELF_CAP)
                // New shelves fall back to same-year releases.
                val fallbackSameYear = fetch.id == "new" || fetch.id == "new_tv"
                return collect(0, sameYearOnly = fallbackSameYear).take(PER_SHELF_CAP)
            }

            var committedAny = false
            for (fetch in shelfFetches.awaitAll()) {
                val entries = buildShelf(fetch)
                if (entries.isNotEmpty()) {
                    feedDao.replaceShelf(fetch.id, entries.distinctBy { it.id })
                    recordShelfRefreshed(fetch.id)
                    committedAny = true
                }
            }
            if (committedAny) {
                prefs.edit { putLong(keyRefreshedAt, System.currentTimeMillis()) }
            }
        }
    }

    private suspend fun <T> safeCall(block: suspend () -> T): Result<T> = try {
        Result.success(block())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Result.failure(e)
    }

    // Retry once after a brief delay.
    private suspend fun <T> fetchWithRetry(block: suspend () -> T): Result<T> {
        var result = safeCall(block)
        if (result.isFailure) {
            delay(RETRY_DELAY)
            result = safeCall(block)
        }
        return result
    }

    private fun minVotesFor(shelfId: String, kind: String): Int = when {
        shelfId == "new" || shelfId == "new_tv" ->
            if (kind == "series") MIN_TV_VOTES_NEW else MIN_MOVIE_VOTES_NEW
        kind == "series" -> MIN_TV_VOTES
        else -> MIN_MOVIE_VOTES
    }

    companion object {
        // Vote thresholds keep low-quality entries out.
        private const val MIN_MOVIE_VOTES = 50
        private const val MIN_TV_VOTES = 30

        // New releases rarely have many votes; require only a little to avoid noise.
        private const val MIN_MOVIE_VOTES_NEW = 10
        private const val MIN_TV_VOTES_NEW = 5

        // Recency windows so old releases don't show as new.
        private const val NEW_MOVIE_WINDOW_DAYS = 90L
        private const val NEW_TV_WINDOW_DAYS = 365L
        private const val RETURNING_SERIES_STATUS = "0"

        // Spam/AI-slop guards for the discover shelves.
        private const val MOVIE_RELEASE_TYPES = "2|3|4"
        private const val MIN_MOVIE_RUNTIME_MIN = 60
        private const val TV_TYPES = "2|4"
        private const val WATCH_PROVIDERS = "8|9|337|350"
        private val WATCH_REGIONS = listOf(
            "US", "GB", "CA", "AU", "NZ", "IE", "DE", "FR", "ES", "IT",
            "NL", "SE", "NO", "DK", "FI", "PL", "BR", "MX", "AR", "JP",
            "KR", "IN", "ZA"
        )

        // Cap each shelf so one page can't crowd out another.
        private const val PER_SHELF_CAP = 24
        private val RETRY_DELAY = 750.milliseconds
        private val CORE_SHELF_IDS = listOf("trending", "trending_tv", "popular", "popular_tv", "new", "new_tv")
    }
}
