package com.ftpflix.ui.library

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.ftpflix.BuildConfig
import com.ftpflix.core.config.AgeRatingStore
import com.ftpflix.core.config.RatingWarmup
import com.ftpflix.data.local.FeedItemDao
import com.ftpflix.data.local.FeedItemEntity
import com.ftpflix.data.remote.TmdbMovie
import com.ftpflix.data.remote.TmdbService
import com.ftpflix.data.repository.MetadataRepository
import com.ftpflix.data.repository.TmdbFeedRepository
import com.ftpflix.ui.search.SearchCertifications
import com.ftpflix.ui.search.SearchSort
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.LocalDate
import javax.inject.Inject
import com.google.gson.Gson
import kotlin.time.Duration.Companion.seconds

enum class LibraryTab { Movies, Series }

/** Library browse: seeded from the cached feed snapshot for "All", then extended with paginated TMDB discover pages as the user scrolls. Genre selection is queried server-side by genre id; paging stops at the last page and never re-requests. */
@HiltViewModel
class LibraryViewModel @Inject constructor(
    private val tmdb: TmdbService,
    private val metadata: MetadataRepository,
    private val feedDao: FeedItemDao,
    private val feedRepo: TmdbFeedRepository,
    ageRatings: AgeRatingStore,
    private val warmup: RatingWarmup,
    private val savedState: SavedStateHandle,
) : ViewModel() {

    /** Poster age-rating tags keyed by media id ("movie:123"); empty when unknown. */
    val ageRatings: StateFlow<Map<String, String>> = ageRatings.ratings

    private val apiKey = BuildConfig.TMDB_API_KEY

    private val _tab = MutableStateFlow(
        savedState.get<String>(KEY_TAB)?.let { name ->
            runCatching { LibraryTab.valueOf(name) }.getOrNull()
        } ?: LibraryTab.Movies,
    )
    val tab: StateFlow<LibraryTab> = _tab.asStateFlow()

    /** Complete filter state for the library screen. */
    private val _filters = MutableStateFlow(
        savedState.get<String>(KEY_FILTERS)?.let { json ->
            try {
                normalizeRestoredFilters(Gson().fromJson(json, LibraryFilters::class.java))
            } catch (_: Exception) {
                LibraryFilters()
            }
        } ?: LibraryFilters()
    )
    val filters: StateFlow<LibraryFilters> = _filters.asStateFlow()

    private val _refreshing = MutableStateFlow(value = false)
    val isRefreshing: StateFlow<Boolean> = _refreshing.asStateFlow()

    private val _items = MutableStateFlow<List<FeedItemEntity>>(emptyList())
    val items: StateFlow<List<FeedItemEntity>> = _items.asStateFlow()

    /** True until the first content (seed or page) lands for the current filters. */
    private val _initialLoading = MutableStateFlow(value = true)
    val initialLoading: StateFlow<Boolean> = _initialLoading.asStateFlow()

    private val _loadingMore = MutableStateFlow(value = false)
    val loadingMore: StateFlow<Boolean> = _loadingMore.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    /** All canonical TMDB genre names (movie + tv). */
    private val _genres = MutableStateFlow<List<String>>(emptyList())
    private var movieGenreNames: Set<String> = emptySet()
    private var tvGenreNames: Set<String> = emptySet()

    /** Genre names resolvable for the active tab; the rail only ever shows these. */
    val genres: StateFlow<List<String>> = combine(_tab, _genres) { tab, all ->
        val allowed = if (tab == LibraryTab.Movies) movieGenreNames else tvGenreNames
        if (allowed.isEmpty()) all else all.filter { it in allowed }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private var page = 0
    private var totalPages = Int.MAX_VALUE
    private var endReached = false
    private val seenKeys = mutableSetOf<String>()
    private var loadJob: Job? = null
    /** Monotonic rank for paged titles so a reseed cannot reuse an existing rank. */
    private var rankCounter = 0
    /** True while an explicit pull-to-refresh is in flight. */
    private var manualRefresh = false
    private var lastAppliedTab: LibraryTab? = null
    private var lastAppliedFilters: LibraryFilters? = null

    init {
        viewModelScope.launch { loadGenres() }
        viewModelScope.launch {
            combine(feedDao.all(), _tab, _filters) { list, tab, filters ->
                Triple(list, tab, filters)
            }.distinctUntilChanged().collect { (list, tab, filters) ->
                reseed(list, tab, filters)
            }
        }
    }

    private suspend fun loadGenres() {
        val movies = runCatching { metadata.getMovieGenres() }.getOrDefault(emptyList())
        val tv = runCatching { metadata.getTvGenres() }.getOrDefault(emptyList())
        movieGenreNames = movies.map { it.name.trim() }.filter { it.isNotBlank() }.toSet()
        tvGenreNames = tv.map { it.name.trim() }.filter { it.isNotBlank() }.toSet()
        val canonical = movieGenreNames + tvGenreNames
        val kept = sanitizeGenres(_filters.value.genreNames, canonical)
        if (kept != _filters.value.genreNames) {
            _filters.value = _filters.value.copy(genreNames = kept)
            savedState[KEY_FILTERS] = Gson().toJson(_filters.value)
        }
        val merged = (movieGenreNames + tvGenreNames).sorted()
        if (merged.isNotEmpty()) _genres.value = merged
    }

    fun setTab(value: LibraryTab) {
        if (_tab.value == value) return
        beginReload()
        // Reset genre and certification on Movies/Series switch so selections
        // never leak across id spaces (movie certs are invalid for TV).
        _filters.value = _filters.value.copy(genreNames = emptySet(), certification = emptySet())
        savedState[KEY_FILTERS] = Gson().toJson(_filters.value)
        _tab.value = value
        savedState[KEY_TAB] = value.name
    }

    /** Single-select genre from the library rail; null clears to All. */
    fun selectGenre(name: String?) {
        val next = if (name.isNullOrBlank()) emptySet() else setOf(name)
        if (next == _filters.value.genreNames) return
        beginReload()
        _filters.value = _filters.value.copy(genreNames = next)
        savedState[KEY_FILTERS] = Gson().toJson(_filters.value)
    }

    /** Updates filters from the bottom sheet. */
    fun onFiltersChange(value: LibraryFilters) {
        if (value == _filters.value) return
        beginReload()
        _filters.value = value
        savedState[KEY_FILTERS] = Gson().toJson(value)
    }

    /** Clears the advanced sheet filters but keeps the selected genre. */
    fun clearFilters() {
        onFiltersChange(clearAdvancedFilters(_filters.value))
    }

    /** Clears every filter including the selected genre. */
    fun clearAll() {
        onFiltersChange(LibraryFilters())
    }

    fun refresh() {
        viewModelScope.launch {
            _refreshing.value = true
            manualRefresh = true
            try {
                feedRepo.refresh()
            } catch (_: Exception) {
            } finally {
                _refreshing.value = false
                // Clear the flag if no reseed consumed it (e.g. offline refresh).
                viewModelScope.launch {
                    delay(2.seconds)
                    manualRefresh = false
                }
            }
        }
    }

    /** Cancels in-flight work and shows the shimmer while a requery runs. */
    private fun beginReload() {
        loadJob?.cancel()
        _loadingMore.value = false
        _items.value = emptyList()
        _initialLoading.value = true
        _error.value = null
    }

    /** Appends the next discover page; no-op while a page is in flight or done. */
    fun loadMore() {
        if (_loadingMore.value || endReached || (page >= totalPages)) return
        // Wait for an explicit retry instead of hammering a failing endpoint on every scroll.
        if (_error.value != null) return
        if (loadJob?.isActive == true) return
        loadJob = viewModelScope.launch {
            _loadingMore.value = true
            try {
                fetchNextPage()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _error.value = "Couldn't load more titles. Check your connection."
            } finally {
                _loadingMore.value = false
                _initialLoading.value = false
            }
        }
    }

    /** Retries the failed page load. */
    fun retry() {
        _error.value = null
        endReached = false
        loadMore()
    }

    /**
     * Reloads the grid from the current feed snapshot. Genre and content filters
     * (plus the Rating sort) are applied server side, so they skip the seed
     * entirely. Tab/filter changes and explicit refreshes do a full reseed;
     * background feed swaps only replace the seed rows and keep the paged
     * session intact.
     */
    private fun reseed(list: List<FeedItemEntity>, tab: LibraryTab, filters: LibraryFilters) {
        val manual = manualRefresh
        manualRefresh = false
        if (requiresServerOnly(filters)) {
            beginReload()
            page = 0
            totalPages = Int.MAX_VALUE
            endReached = false
            seenKeys.clear()
            _initialLoading.value = true
            loadMore()
            lastAppliedTab = tab
            lastAppliedFilters = filters
            return
        }
        val seed = buildSeed(list, tab, filters)
        val tabOrFiltersChanged = tab != lastAppliedTab || filters != lastAppliedFilters
        if (manual || tabOrFiltersChanged || _items.value.isEmpty()) {
            fullReseed(seed, filters)
        } else {
            quietReseed(seed)
        }
        lastAppliedTab = tab
        lastAppliedFilters = filters
    }

    private fun buildSeed(list: List<FeedItemEntity>, tab: LibraryTab, filters: LibraryFilters): List<FeedItemEntity> =
        list.asSequence()
            .filter { it.inTab(tab) }
            .filter { it.hasAllGenres(filters.genreNames) }
            .distinctBy { it.entryKey() }
            .toList()

    private fun fullReseed(seed: List<FeedItemEntity>, filters: LibraryFilters) {
        loadJob?.cancel()
        page = 0
        totalPages = Int.MAX_VALUE
        endReached = false
        _error.value = null
        seenKeys.clear()
        seenKeys += seed.map { it.entryKey() }
        rankCounter = maxOf(rankCounter, seed.size)
        _items.value = applySort(seed, filters.sortBy)
        requestWarmup()
        _initialLoading.value = seed.isEmpty()
        loadMore()
    }

    /** Keep the paged rows; replace only the seed portion when it actually changed. */
    private fun quietReseed(seed: List<FeedItemEntity>) {
        val seedKeys = seed.map { it.entryKey() }.toSet()
        val currentKeys = _items.value.filter { it.shelfId != PAGED_SHELF }.map { it.entryKey() }.toSet()
        if (seedKeys == currentKeys) return
        val paged = _items.value.filter { it.shelfId == PAGED_SHELF }
        seenKeys += seedKeys
        _items.value = mergeSeedWithPaged(seed, paged)
        requestWarmup()
    }

    private suspend fun fetchNextPage() {
        val tab = _tab.value
        val filters = _filters.value
        val genreIds = genreIdsFor(tab, filters.genreNames)
        // A selected genre must always constrain the grid.
        if (filters.genreNames.isNotEmpty() && genreIds.isEmpty()) {
            _items.value = emptyList()
            _initialLoading.value = false
            endReached = true
            return
        }
        val next = page + 1
        val apiKindValue = apiKind(tab)
        val localKindValue = localKind(tab)
        val today = LocalDate.now().toString()
        val country = filters.certificationCountry
        val selectedCerts = filters.certification
        // A kind is only browsable when one of the selected ratings belongs to it.
        val certs = if (selectedCerts.isEmpty()) {
            listOf<String?>(null)
        } else {
            certsFor(apiKindValue, country).filter { it in selectedCerts }.map { it as String? }
        }
        val yearGte = filters.yearFrom?.let { "$it-01-01" }
        val yearLte = filters.yearTo?.let { "$it-12-31" }
        // TMDB accepts one original language per query, so fan out per combo.
        val combos = languageCertCombos(filters.languages, certs)
        val outcomes = coroutineScope {
            combos.chunked(FANOUT_BATCH).flatMap { batch ->
                batch.map { (lang, cert) ->
                    async {
                        runCatching {
                            tmdb.discover(
                                apiKindValue, apiKey,
                                sortBy = discoverSortFor(apiKindValue, filters.sortBy),
                                withGenres = genreIds.takeIf { it.isNotEmpty() }?.joinToString(","),
                                page = next,
                                primaryReleaseDateGte = if (apiKindValue == "movie") yearGte else null,
                                primaryReleaseDateLte = if (apiKindValue == "movie") yearLte else null,
                                firstAirDateGte = if (apiKindValue == "tv") yearGte else null,
                                firstAirDateLte = if (apiKindValue == "tv") yearLte else null,
                                voteAverageGte = filters.minRating.takeIf { it > 0 },
                                withOriginalLanguage = lang,
                                certification = cert,
                                certificationCountry = if (cert != null) country else null,
                            )
                        }
                    }
                }.awaitAll()
            }
        }
        // Ignore stale responses when the user switched tab/filters mid-request.
        if (tab != _tab.value || filters != _filters.value) return
        if (outcomes.isEmpty()) {
            endReached = true
            return
        }
        val success = outcomes.filter { it.isSuccess }
        if (success.isEmpty()) {
            _error.value = "Couldn't load more titles. Check your connection."
            return
        }
        val allResults = success.flatMap { it.getOrThrow().results }
        val maxTotalPages = success.maxOf { it.getOrThrow().totalPages }
        page = next
        totalPages = maxTotalPages.coerceAtLeast(1)
        if (allResults.isEmpty() || (page >= totalPages)) endReached = true
        val fresh = allResults.asSequence()
            .mapNotNull { it.toFeedItem(localKindValue, today, rankCounter++) }
            .filter { seenKeys.add(it.entryKey()) }
            .toList()
        if (fresh.isNotEmpty()) {
            // Keep server page order.
            _items.update { it + fresh }
            requestWarmup()
        }
    }
    private fun FeedItemEntity.inTab(tab: LibraryTab): Boolean = kind == localKind(tab)

    /** Empty selection = all; else the title must carry every selected genre. */
    private fun FeedItemEntity.hasAllGenres(selected: Set<String>): Boolean =
        selected.isEmpty() || selected.all { sel ->
            genres.split(',').any { g -> g.trim().equals(sel, ignoreCase = true) }
        }

    /** Resolves ids for the selected genres; unresolvable names are dropped (never errors). */
    private suspend fun genreIdsFor(tab: LibraryTab, names: Set<String>): List<Int> {
        if (names.isEmpty()) return emptyList()
        val movies = metadata.getMovieGenres()
        val tv = metadata.getTvGenres()
        return names.mapNotNull { name ->
            when (tab) {
                LibraryTab.Movies -> movies.firstOrNull { it.name == name }?.id
                LibraryTab.Series -> tv.firstOrNull { it.name == name }?.id
            }
        }
    }

    /** Certification values that apply to a media kind in the given country. */
    private fun certsFor(kind: String, country: String): List<String> =
        if (kind == "movie") SearchCertifications.movieCerts(country)
        else SearchCertifications.tvCerts(country)

    /** Queue the visible titles' age ratings for background enrichment. */
    private fun requestWarmup() {
        val ids = _items.value.map { (_, _, _, kind, tmdbId, _, _, _, _, _, _) ->
            ageRatingKey(kind, tmdbId)
        }
        warmup.request(ids)
    }

    /** Same shape as the feed mapper; unreleased titles are dropped. */
    private fun TmdbMovie.toFeedItem(kind: String, today: String, rank: Int): FeedItemEntity? {
        val date = if (kind == "series") firstAirDate else releaseDate
        if ((date != null) && (date > today)) return null
        val title = (if (kind == "series") name else title).ifBlank { return null }
        return FeedItemEntity(
            id = "library_paged:$kind:$id",
            shelfId = PAGED_SHELF,
            rank = rank,
            kind = kind,
            tmdbId = id,
            title = title,
            year = date?.take(4)?.toIntOrNull(),
            posterUrl = posterPath?.let { "https://image.tmdb.org/t/p/w500$it" },
            backdropUrl = backdropPath?.let { "https://image.tmdb.org/t/p/w1280$it" },
            genres = "",
            popularity = popularity,
        )
    }

    private companion object {
        private const val KEY_TAB = "library_tab"
        private const val KEY_FILTERS = "library_filters"
        private const val PAGED_SHELF = "library_paged"
        private const val FANOUT_BATCH = 4
    }
}

private fun apiKind(tab: LibraryTab): String = when (tab) {
    LibraryTab.Movies -> "movie"
    LibraryTab.Series -> "tv"
}

/** Local kind label stored on feed/grid rows. */
private fun localKind(tab: LibraryTab): String = when (tab) {
    LibraryTab.Movies -> "movie"
    LibraryTab.Series -> "series"
}

/** TMDB sort keys differ between movies and TV. */
private fun discoverSortFor(kind: String, sort: SearchSort): String = when (sort) {
    SearchSort.Popularity -> "popularity.desc"
    SearchSort.Rating -> "vote_average.desc"
    SearchSort.ReleaseDate -> if (kind == "movie") "primary_release_date.desc" else "first_air_date.desc"
    SearchSort.Title -> if (kind == "movie") "original_title.asc" else "original_name.asc"
    SearchSort.Relevance -> "popularity.desc"
}
