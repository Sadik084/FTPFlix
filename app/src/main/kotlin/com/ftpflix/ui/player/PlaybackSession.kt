package com.ftpflix.ui.player

import com.ftpflix.sources.resolve.EpisodeStream
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

// In-memory series episodes so the player can switch episodes without huge nav args.
@Singleton
class PlaybackSession @Inject constructor() {

    private val _revision = MutableStateFlow(0)
    /** Bumped on every change so Compose panels and the player stay in sync. */
    val revision: StateFlow<Int> = _revision.asStateFlow()

    @Volatile
    var seriesTitle: String = ""

    @Volatile
    var contentKey: String = ""

    @Volatile
    var posterUrl: String? = null

    @Volatile
    var episodes: List<EpisodeStream> = emptyList()
        set(value) {
            field = value
            bump()
        }

    /** season -> (episodeNumber -> TMDB episode name) */
    @Volatile
    var episodeNames: Map<Int, Map<Int, String>> = emptyMap()
        set(value) {
            field = value
            bump()
        }

    /** season -> (episodeNumber -> ISO air date) */
    @Volatile
    var episodeDates: Map<Int, Map<Int, String>> = emptyMap()
        set(value) {
            field = value
            bump()
        }

    @Volatile
    var currentIndex: Int = -1
        set(value) {
            field = value
            bump()
        }

    val hasEpisodes: Boolean get() = episodes.isNotEmpty()

    fun current(): EpisodeStream? = episodes.getOrNull(currentIndex)

    fun next(): EpisodeStream? = episodes.getOrNull(currentIndex + 1)

    fun nameFor(season: Int?, episode: Int?): String? =
        episodeNames[season]?.get(episode)

    @Synchronized
    fun set(
        seriesTitle: String,
        contentKey: String,
        posterUrl: String?,
        episodes: List<EpisodeStream>,
        episodeNames: Map<Int, Map<Int, String>>,
        episodeDates: Map<Int, Map<Int, String>> = emptyMap(),
        currentIndex: Int
    ) {
        this.seriesTitle = seriesTitle
        this.contentKey = contentKey
        this.posterUrl = posterUrl
        this.episodes = episodes
        this.episodeNames = episodeNames
        this.episodeDates = episodeDates
        this.currentIndex = currentIndex
    }

    @Synchronized
    fun clear() {
        seriesTitle = ""
        contentKey = ""
        posterUrl = null
        episodes = emptyList()
        episodeNames = emptyMap()
        episodeDates = emptyMap()
        currentIndex = -1
    }

    private fun bump() {
        _revision.value = _revision.value + 1
    }
}
