package com.ftpflix.ui.library

import com.ftpflix.data.local.FeedItemEntity
import com.ftpflix.ui.search.SearchSort

/** ISO 639-1 -> English label pairs shown in the language picker. */
internal val LIBRARY_LANGUAGE_OPTIONS: List<Pair<String, String>> = listOf(
    "en" to "English",
    "es" to "Spanish",
    "fr" to "French",
    "de" to "German",
    "it" to "Italian",
    "pt" to "Portuguese",
    "ja" to "Japanese",
    "ko" to "Korean",
    "hi" to "Hindi",
    "ta" to "Tamil",
    "te" to "Telugu",
)

internal fun languageLabel(code: String): String =
    LIBRARY_LANGUAGE_OPTIONS.firstOrNull { it.first == code }?.second ?: code.uppercase()

/** True when filters are resolved server side rather than from the local seed. */
internal fun requiresServerOnly(filters: LibraryFilters): Boolean =
    filters.genreNames.isNotEmpty() ||
        (filters.yearFrom != null || filters.yearTo != null) ||
        filters.minRating > 0 || filters.languages.isNotEmpty() ||
        filters.certification.isNotEmpty() || filters.sortBy == SearchSort.Rating

/** Age-rating store key for a grid row. */
internal fun ageRatingKey(kind: String, tmdbId: Long): String =
    "${if (kind == "series") "tv" else "movie"}:$tmdbId"

/** Drop genre names that are not in the canonical TMDB lists. */
internal fun sanitizeGenres(selected: Set<String>, canonical: Set<String>): Set<String> =
    if (canonical.isEmpty()) selected else selected.intersect(canonical)

/** Stable client-side ordering for rows we already hold (seed + pages). */
internal fun applySort(items: List<FeedItemEntity>, sort: SearchSort): List<FeedItemEntity> =
    when (sort) {
        SearchSort.Title -> items.sortedBy { item -> item.title.lowercase() }
        SearchSort.ReleaseDate -> items.sortedByDescending { it.year ?: Int.MIN_VALUE }
        SearchSort.Popularity -> items.sortedByDescending { it.popularity }
        // Rating is unavailable locally; server order is authoritative.
        SearchSort.Rating -> items
        SearchSort.Relevance -> items.sortedByDescending { it.popularity }
    }

internal fun FeedItemEntity.entryKey(): String = "$kind:$tmdbId"

/** Replace the seed portion of a grid while keeping its paged rows, deduping by media key. */
internal fun mergeSeedWithPaged(
    seed: List<FeedItemEntity>,
    paged: List<FeedItemEntity>,
): List<FeedItemEntity> = (seed + paged).distinctBy { it.entryKey() }

internal fun sortLabelFor(sort: SearchSort): String = when (sort) {
    SearchSort.Relevance -> "Popular"
    SearchSort.Popularity -> "Popular"
    SearchSort.Rating -> "Top Rated"
    SearchSort.ReleaseDate -> "Newest"
    SearchSort.Title -> "A-Z"
}

/** Rebuild committed filters while preserving fields the sheet does not edit (sortBy). */
internal fun buildLibraryFilters(
    current: LibraryFilters,
    genreNames: Set<String>,
    languages: Set<String>,
    yearFrom: Int?,
    yearTo: Int?,
    minRating: Double,
    certification: Set<String>,
    certificationCountry: String,
): LibraryFilters = LibraryFilters(
    genreNames = genreNames,
    languages = languages,
    yearFrom = yearFrom,
    yearTo = yearTo,
    minRating = minRating,
    sortBy = current.sortBy,
    certification = certification,
    certificationCountry = certificationCountry,
)

/** Clear only the advanced sheet filters and keep the genre rail selection. */
internal fun clearAdvancedFilters(current: LibraryFilters): LibraryFilters =
    LibraryFilters(genreNames = current.genreNames)

/** Fill defaults for fields that may deserialize as null from saved state. */
internal fun normalizeRestoredFilters(filters: LibraryFilters?): LibraryFilters =
    if (filters == null) {
        LibraryFilters()
    } else {
        // Gson bypasses Kotlin defaults and can leave these non-null fields null.
        val sortBy = filters.sortBy as SearchSort?
        val country = filters.certificationCountry as String?
        filters.copy(
            sortBy = sortBy ?: SearchSort.Relevance,
            certificationCountry = country ?: "US",
        )
    }

/** Expand language and certification selections into one discover request per combo. */
internal fun languageCertCombos(
    languages: Set<String>,
    certs: List<String?>,
): List<Pair<String?, String?>> {
    val langOptions = languages.takeIf { it.isNotEmpty() }?.toList() ?: listOf(null)
    return langOptions.flatMap { lang -> certs.map { cert -> lang to cert } }
}
