package com.ftpflix.ui.library

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.VideoLibrary
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ftpflix.data.local.FeedItemEntity
import com.ftpflix.data.model.CatalogEntry
import com.ftpflix.ui.components.EmptyState
import com.ftpflix.ui.components.ErrorState
import com.ftpflix.ui.components.PosterCard
import com.ftpflix.ui.components.PosterSkeleton
import com.ftpflix.ui.components.SingleSelectSegmentedRow
import com.ftpflix.ui.library.LibraryFilterBottomSheet
import com.ftpflix.ui.theme.Spacing
import com.ftpflix.ui.theme.FtpTypography
import com.ftpflix.ui.search.SearchCertifications
import com.ftpflix.ui.search.SearchSort

@Composable
fun LibraryScreen(
    onOpen: (CatalogEntry) -> Unit,
    vm: LibraryViewModel = hiltViewModel(),
) {
    val items by vm.items.collectAsStateWithLifecycle()
    val tab by vm.tab.collectAsStateWithLifecycle()
    val genres by vm.genres.collectAsStateWithLifecycle()
    val filters by vm.filters.collectAsStateWithLifecycle()
    val showFilterSheet = remember { mutableStateOf(false) }
    val ageRatings by vm.ageRatings.collectAsStateWithLifecycle()
    val isRefreshing by vm.isRefreshing.collectAsStateWithLifecycle()
    val initialLoading by vm.initialLoading.collectAsStateWithLifecycle()
    val loadingMore by vm.loadingMore.collectAsStateWithLifecycle()
    val error by vm.error.collectAsStateWithLifecycle()
    val selectedGenre = filters.genreNames.firstOrNull()
    // Per-genre scroll states so each genre keeps its own position.
    val gridStates = remember { mutableStateMapOf<String?, LazyGridState>() }
    val gridState = gridStates.getOrPut(selectedGenre) { LazyGridState() }
    // Every genre/filter change is a fresh query; start at the top of the grid.
    LaunchedEffect(selectedGenre, filters) { gridState.scrollToItem(0) }
    // Slide only after the first frame so opening the tab never plays an entrance animation.
    var animStarted by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { animStarted = true }

    // Infinite scroll: fetch the next page while 8 cards from the end so new rows are
    // usually ready before they scroll in.
    val nearEnd by remember(gridState) {
        derivedStateOf {
            val info = gridState.layoutInfo
            val lastVisible = info.visibleItemsInfo.lastOrNull()?.index ?: 0
            (items.isNotEmpty()) && (lastVisible >= (items.size - 8))
        }
    }
    // Also keyed on items.size so appends can re-trigger near the end.
    LaunchedEffect(nearEnd, items.size) {
        if (nearEnd) vm.loadMore()
    }

    // Filter badge count for the Filters control
    val filterBadgeCount = remember(filters) {
        filters.certification.size +
            filters.languages.size +
            (if (filters.yearFrom != null || filters.yearTo != null) 1 else 0) +
            (if (filters.minRating > 0) 1 else 0)
    }

    Column(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .statusBarsPadding(),
    ) {
        // ZONE 1: Primary Media Switcher
        SingleSelectSegmentedRow(
            options = LibraryTab.entries.map { it.name },
            selectedIndex = LibraryTab.entries.indexOf(tab).coerceAtLeast(0),
            onSelect = { vm.setTab(LibraryTab.entries[it]) },
            modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.lg, vertical = Spacing.md),
        )

        // ZONE 2: Genre Rail + Filter Control + Active Summary
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Spacing.lg),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Spacing.xs),
        ) {
            if (genres.isNotEmpty()) {
                GenreRail(
                    genres = genres,
                    selected = selectedGenre,
                    onSelect = vm::selectGenre,
                    modifier = Modifier.weight(1f),
                )
            }
            FiltersControl(
                badgeCount = filterBadgeCount,
                onClick = { showFilterSheet.value = true },
            )
        }
        if (filterBadgeCount > 0) {
            ActiveFilterSummaryBar(
                filters = filters,
                onClick = { showFilterSheet.value = true },
                onClear = { vm.clearFilters() },
            )
        }

        Box(Modifier.height(Spacing.md))

        // ZONE 3: Content Grid (the Library page shows the whole catalog; each genre is its own page)
        val showSkeletons = items.isEmpty() && initialLoading

        val gridPane: @Composable (LazyGridState) -> Unit = { paneState ->
            PullToRefreshBox(
                isRefreshing = isRefreshing,
                onRefresh = vm::refresh,
                modifier = Modifier.fillMaxSize(),
            ) {
            when {
                showSkeletons -> {
                    LazyVerticalGrid(
                        columns = GridCells.Adaptive(minSize = 120.dp),
                        horizontalArrangement = Arrangement.spacedBy(Spacing.md),
                        verticalArrangement = Arrangement.spacedBy(Spacing.lg),
                        contentPadding = androidx.compose.foundation.layout.PaddingValues(
                            start = Spacing.lg, end = Spacing.lg, bottom = Spacing.huge,
                        ),
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        items(12) { PosterSkeleton() }
                    }
                }
                items.isEmpty() && (error != null) -> {
                    ErrorState(
                        message = error.orEmpty(),
                        onRetry = vm::retry,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
                items.isEmpty() -> {
                    EmptyState(
                        icon = Icons.Rounded.VideoLibrary,
                        title = if (filters.hasActiveFilters) "No titles match your filters" else "Nothing here yet",
                        message = if (filters.hasActiveFilters)
                            "Try different filters or clear them."
                        else "Pull to refresh the library, or check back later.",
                        actionLabel = if (filters.hasActiveFilters) "Clear filters" else null,
                        onAction = if (filters.hasActiveFilters) { { vm.clearAll() } } else null,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
                else -> {
                    LazyVerticalGrid(
                        state = paneState,
                        columns = GridCells.Adaptive(minSize = 120.dp),
                        horizontalArrangement = Arrangement.spacedBy(Spacing.md),
                        verticalArrangement = Arrangement.spacedBy(Spacing.lg),
                        contentPadding = androidx.compose.foundation.layout.PaddingValues(
                            start = Spacing.lg, end = Spacing.lg, bottom = Spacing.huge,
                        ),
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        items(items, key = FeedItemEntity::id, contentType = FeedItemEntity::kind) {
                            (_, _, _, kind, tmdbId, title, year, posterUrl, _, _, _) ->
                            PosterCard(
                                title = title,
                                year = year,
                                posterUrl = posterUrl,
                                ageRating = ageRatings[ageRatingKey(kind, tmdbId)],
                                onClick = {
                                    onOpen(
                                        CatalogEntry(
                                            id = "tmdb:${if (kind == "series") "tv" else "movie"}:$tmdbId",
                                            kind = kind,
                                            title = title,
                                            year = year,
                                            posterUrl = posterUrl,
                                            hasFile = false,
                                        )
                                    )
                                },
                            )
                        }
                        if (loadingMore) {
                            item(key = "loading-more", span = { GridItemSpan(maxLineSpan) }) {
                                Box(
                                    Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = Spacing.lg),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    CircularProgressIndicator(
                                        Modifier.size(24.dp),
                                        strokeWidth = 2.dp,
                                    )
                                }
                            }
                        }
                        if ((error != null) && !loadingMore) {
                            item(key = "error-more", span = { GridItemSpan(maxLineSpan) }) {
                                Row(
                                    Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = Spacing.sm),
                                    horizontalArrangement = Arrangement.Center,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        error.orEmpty(),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    TextButton(onClick = vm::retry) { Text("Retry") }
                                }
                            }
                        }
                    }
                }
            }
        }
        }

        if (!animStarted) {
            Box(Modifier.fillMaxWidth().weight(1f)) { gridPane(gridState) }
        } else {
            Box(Modifier.fillMaxWidth().weight(1f)) {
                AnimatedContent(
                    targetState = selectedGenre,
                    modifier = Modifier.fillMaxSize(),
                    transitionSpec = {
                        // Pure crossfade for the grid area: no horizontal movement, so a genre
                        // switch never reads as scrolling. Shimmer signals the requery.
                        fadeIn(tween(180)) togetherWith fadeOut(tween(180))
                    },
                    label = "genreArea",
                ) { targetGenre ->
                    gridPane(gridStates.getOrPut(targetGenre) { LazyGridState() })
                }
            }
        }

        // ZONE 4: Modal Bottom Sheet
        if (showFilterSheet.value) {
            LibraryFilterBottomSheet(
                tab = tab,
                filters = filters,
                onApply = vm::onFiltersChange,
                onDismiss = { showFilterSheet.value = false },
            )
        }
    }
}

/**
 * Scrollable genre rail: single-select text tabs.
 */
@Composable
private fun GenreRail(
    genres: List<String>,
    selected: String?,
    onSelect: (String?) -> Unit,
    modifier: Modifier = Modifier,
) {
    LazyRow(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(end = Spacing.sm),
    ) {
        item(key = "__all") {
            GenreTab(
                label = "All",
                selected = selected == null,
                onClick = { onSelect(null) },
            )
        }
        items(genres, key = { it }) { genre ->
            GenreTab(
                label = genre,
                selected = genre == selected,
                onClick = { onSelect(genre) },
            )
        }
    }
}

/**
 * Pinned, labeled Filters control beside the rail. Distinct from Search's icon.
 */
@Composable
private fun FiltersControl(
    badgeCount: Int,
    onClick: () -> Unit,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(MaterialTheme.colorScheme.surfaceContainerHighest)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp)
            .semantics {
                contentDescription = if (badgeCount > 0) "Filters, $badgeCount active" else "Filters"
            },
    ) {
        Text("Filters", style = FtpTypography.labelMedium)
        if (badgeCount > 0) {
            Text(
                badgeCount.toString(),
                style = FtpTypography.labelSmall,
                color = MaterialTheme.colorScheme.primary,
            )
        }
    }
}

@Composable
private fun GenreTab(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .clickable(onClick = onClick)
            .semantics { this.selected = selected }
            .padding(horizontal = 14.dp, vertical = 8.dp),
    ) {
        Text(
            text = label,
            style = FtpTypography.labelMedium,
            color = if (selected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(4.dp))
        Box(
            modifier = Modifier
                .width(24.dp)
                .height(2.dp)
                .background(
                    color = if (selected) MaterialTheme.colorScheme.primary else Color.Transparent,
                    shape = RoundedCornerShape(1.dp),
                ),
        )
    }
}

/**
 * Compact one-line summary of applied advanced filters, shown only when any are set.
 */
@Composable
private fun ActiveFilterSummaryBar(
    filters: LibraryFilters,
    onClick: () -> Unit,
    onClear: () -> Unit,
) {
    val parts = buildList {
        if (filters.yearFrom != null || filters.yearTo != null) {
            add(
                when {
                    filters.yearFrom != null && filters.yearTo != null -> "${filters.yearFrom}–${filters.yearTo}"
                    filters.yearFrom != null -> "from ${filters.yearFrom}"
                    else -> "until ${filters.yearTo}"
                }
            )
        }
        if (filters.minRating > 0) add("★ ${filters.minRating}+")
        if (filters.languages.isNotEmpty()) add(filters.languages.joinToString(" / ") { languageLabel(it) })
        if (filters.certification.isNotEmpty()) {
            val certs = filters.certification.joinToString(" / ")
            val country = SearchCertifications.country(filters.certificationCountry).label
            add(if (filters.certificationCountry != "US") "$certs ($country)" else certs)
        }
        if (filters.sortBy != SearchSort.Relevance) add(sortLabelFor(filters.sortBy))
    }
    if (parts.isEmpty()) return
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Spacing.lg)
            .clip(RoundedCornerShape(10.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHighest)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.xs),
    ) {
        Icon(
            Icons.Rounded.Tune,
            contentDescription = null,
            modifier = Modifier.size(16.dp),
            tint = MaterialTheme.colorScheme.primary,
        )
        Text(
            text = parts.joinToString(" · "),
            style = FtpTypography.bodySmall,
            modifier = Modifier.weight(1f, fill = false),
        )
        TextButton(onClick = onClear) {
            Text("Clear", style = FtpTypography.labelSmall)
        }
    }
}

