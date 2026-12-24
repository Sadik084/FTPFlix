package com.ftpflix.ui.player

import android.app.ActivityManager
import android.content.Context
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.core.net.toUri
import androidx.compose.runtime.Immutable
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import com.ftpflix.core.playback.PlayerFactory
import com.ftpflix.core.playback.RangeProbe
import com.ftpflix.core.playback.ResilientDataSourceFactory
import com.ftpflix.core.playback.SpoolHttpException
import com.ftpflix.core.playback.SpoolRegistry
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.ftpflix.core.config.AppearanceConfig
import com.ftpflix.core.config.AppearanceSettings
import com.ftpflix.core.config.FitMode
import com.ftpflix.core.config.PlaybackSettings
import com.ftpflix.core.util.StreamMeta
import com.ftpflix.core.util.fromRouteToken
import com.ftpflix.data.model.MovieMetadata
import com.ftpflix.data.repository.HistoryRepository
import com.ftpflix.data.repository.MetadataRepository
import com.ftpflix.sources.HttpProbe
import com.ftpflix.sources.resolve.EpisodeStream
import com.ftpflix.sources.resolve.SeriesResolver
import com.ftpflix.sources.resolve.StreamResolver
import com.ftpflix.sources.resolve.withTmdbSeasons
import com.ftpflix.sources.roarzone.RoarZoneResolver
import com.ftpflix.ui.components.isUpcoming
import kotlinx.coroutines.CancellationException
import com.ftpflix.ui.navigation.PlayerRoute
import androidx.navigation.toRoute
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit
import javax.inject.Inject

@Immutable
data class PlayerUi(
    val buffering: Boolean = true,
    val isPlaying: Boolean = false,
    val error: String? = null,
    val notice: String? = null,
    val speed: Float = 1f,
    val videoWidth: Int = 0,
    val videoHeight: Int = 0,
    /** Sample aspect ratio from the container (anamorphic MKVs are ≠1); display width = width * this. */
    val videoPixelAspect: Float = 1f,
    val fitMode: FitMode = FitMode.Fit,
    val locked: Boolean = false,
    val title: String = "",
    /** Server host of the playing stream ("stats for nerds"). */
    val serverHost: String? = null,
    /** File size in bytes, when known ("stats for nerds"). */
    val fileSizeBytes: Long = 0L,
)

/** High-frequency playback position, split from PlayerUi to avoid full-screen recompositions. */
@Immutable
data class Progress(val positionMs: Long = 0L, val durationMs: Long = 0L)

/** Live + static stream stats for the "stats for nerds" Info panel. */
@Immutable
data class PlayerStats(
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val bufferedMs: Long = 0L,
    /** Current video bitrate in kbps. */
    val videoBitrateKbps: Long = 0L,
    val videoCodec: String? = null,
    val videoWidth: Int = 0,
    val videoHeight: Int = 0,
    val audioCodec: String? = null,
    val audioChannels: Int = 0,
    val containerMime: String? = null,
    val isBuffering: Boolean = false,
    /** Recent bitrate samples (kbps) for the sparkline graph. */
    val bitrateHistory: List<Long> = emptyList(),
)



// Plays a direct media URL with software decoders for AC-3/E-AC-3 audio.
@UnstableApi
@HiltViewModel
class PlayerViewModel @Inject constructor(
    @ApplicationContext private val ctx: Context,
    private val history: HistoryRepository,
    private val streamResolver: StreamResolver,
    private val seriesResolver: SeriesResolver,
    private val roarZoneResolver: RoarZoneResolver,
    private val metadataRepo: MetadataRepository,
    private val httpProbe: HttpProbe,
    okHttp: OkHttpClient,
    private val playbackSession: PlaybackSession,
    private val playbackSettings: PlaybackSettings,
    private val appearanceSettings: AppearanceSettings,
    savedState: SavedStateHandle,
) : ViewModel() {

    // Outlives viewModelScope so the final progress write in onCleared lands.
    private val persistScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val renderersFactory = DefaultRenderersFactory(ctx).apply {
        // FFmpeg software decoders first, hardware fallback; MediaCodec alone can't decode AC-3/E-AC-3 on most devices.
        setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER)
        // Let ExoPlayer retry the software decoder when a hardware one fails.
        setEnableDecoderFallback(true)
    }

    // Fresh HTTP data source per load with a header snapshot: no shared mutable factory state.
    private val upstreamDataSourceFactory = object : DataSource.Factory {
        override fun createDataSource(): DataSource =
            DefaultHttpDataSource.Factory()
                .setConnectTimeoutMs(8_000)
                .setReadTimeoutMs(READ_TIMEOUT_MS)
                // No HTTPS -> HTTP downgrade on redirects.
                .setAllowCrossProtocolRedirects(false)
                .setDefaultRequestProperties(streamHeaders)
                .createDataSource()
    }

    private val resilientDataSourceFactory = ResilientDataSourceFactory(ctx, upstreamDataSourceFactory, okHttp)

    private val probeClient = okHttp.newBuilder()
        .connectTimeout(1500, TimeUnit.MILLISECONDS)
        .readTimeout(1500, TimeUnit.MILLISECONDS)
        .build()

    private val json = Json { ignoreUnknownKeys = true }

    private val audioAttributes = AudioAttributes.Builder()
        .setUsage(C.USAGE_MEDIA)
        .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
        .build()

    val player: ExoPlayer = ExoPlayer.Builder(ctx, renderersFactory)
        .setMediaSourceFactory(DefaultMediaSourceFactory(resilientDataSourceFactory))
        .setLoadControl(PlayerFactory.loadControl())
        // Take audio focus from other apps and pause when headphones disconnect.
        .setAudioAttributes(audioAttributes, true)
        .setHandleAudioBecomingNoisy(true)
        .build()

    init {
        // Must be applied before prepare(): a disabled audio renderer means video-only playback (silence + empty audio list).
        player.trackSelectionParameters = player.trackSelectionParameters
            .buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false)
            .build()
        // Fit modes size the surface; the renderer just fills it (V3).
        player.videoScalingMode = C.VIDEO_SCALING_MODE_SCALE_TO_FIT
        // Low-RAM devices keep the 1080p cap; others can pick 4K tracks.
        val lowRam = (ctx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager)?.isLowRamDevice == true
        val maxWidth = if (lowRam) LOW_RAM_MAX_WIDTH else MAX_VIDEO_WIDTH
        val maxHeight = if (lowRam) LOW_RAM_MAX_HEIGHT else MAX_VIDEO_HEIGHT
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setMaxVideoSize(maxWidth, maxHeight)
            .build()

        // The bandwidth meter feeds the stats graph's bitrate sparkline.
        player.addAnalyticsListener(
            object : AnalyticsListener {
                override fun onBandwidthEstimate(
                    eventTime: AnalyticsListener.EventTime,
                    totalLoadTimeMs: Int,
                    totalBytesLoaded: Long,
                    bitrateEstimate: Long,
                ) {
                    latestBandwidthBps = bitrateEstimate
                }
            }
        )
    }

    private val _ui = MutableStateFlow(PlayerUi())
    val ui: StateFlow<PlayerUi> = _ui.asStateFlow()

    /** Live appearance settings; player glass blur follows them immediately. */
    val appearance: StateFlow<AppearanceConfig> = appearanceSettings.config
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), AppearanceConfig())

    private val _progress = MutableStateFlow(Progress())
    val progress: StateFlow<Progress> = _progress.asStateFlow()

    private val _episodeIndex = MutableStateFlow(-1)
    val currentEpisodeIndex: StateFlow<Int> = _episodeIndex.asStateFlow()

    private val _showNextUp = MutableStateFlow(value = false)
    val showNextUp: StateFlow<Boolean> = _showNextUp.asStateFlow()

    private val _stats = MutableStateFlow(PlayerStats())
    val stats: StateFlow<PlayerStats> = _stats.asStateFlow()

    val hasEpisodes: Boolean get() = playbackSession.hasEpisodes
    val playbackEpisodes: List<EpisodeStream> get() = playbackSession.episodes
    val sessionRevision: StateFlow<Int> = playbackSession.revision

    private var progressLoop: Job? = null
    private var controlsVisible = true
    private var mediaKey: String? = null
    private var contentKey: String = ""
    private var displayTitle: String = ""
    private var displayPosterUrl: String? = null
    private var displayEpisodeLabel: String = ""
    private var displayYear: Int? = null
    private var streamHeaders: Map<String, String> = emptyMap()
    private var retried = false
    private var subtitlePrefApplied = false
    private val rejectedUrls = mutableSetOf<String>()
    private val rejectedHosts = mutableSetOf<String>()
    private var altAttempts = 0
    @Volatile private var altInFlight = false
    @Volatile private var nextUpHidden = false
    @Volatile private var everStarted = false
    /** Monotonic token; bumped on each user-initiated load so stale fallback coroutines can't hijack a newer item. */
    @Volatile private var loadGeneration = 0L

    // Bitrate sampling state ("stats for nerds").
    /** Bitrate declared by the container (Format.bitrate); fallback until a live estimate exists. */
    @Volatile private var declaredKbps = 0L
    /** Shown in the Info panel/graph: measured transfer bitrate, falling back to [declaredKbps]. */
    @Volatile private var currentKbps = 0L
    /** Latest bandwidth estimate from ExoPlayer's network stack (bits/sec), fed by [AnalyticsListener]. */
    @Volatile private var latestBandwidthBps = 0L
    private val bitrateHistory = ArrayDeque<Long>()
    private var videoCodec: String? = null
    private var audioCodec: String? = null
    private var audioChannels = 0
    private var containerMime: String? = null

    // Source of truth for position; ExoPlayer can read 0 during a failed seek/stall.
    @Volatile private var lastKnownPositionMs = 0L
    private val saveMutex = Mutex()

    /** The larger of the player's live position and the last known good position. */
    private fun bestKnownPositionMs(): Long = maxOf(player.currentPosition, lastKnownPositionMs)

    init {
        // Let ExoPlayer match the content frame rate on VRR panels.
        player.videoChangeFrameRateStrategy = C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_ONLY_IF_SEAMLESS
        val route = runCatching {
            savedState.toRoute<PlayerRoute>()
        }.getOrNull()
        mediaKey = route?.mediaKey?.fromRouteToken().orEmpty().ifBlank { "" }
        contentKey = route?.contentKey?.fromRouteToken().orEmpty()
        displayTitle = route?.title.orEmpty()
        displayPosterUrl = route?.posterUrl?.takeIf { it.isNotBlank() }
        displayEpisodeLabel = route?.episodeLabel.orEmpty()
        displayYear = route?.year?.takeIf { it > 0 }
        streamHeaders = runCatching { json.decodeFromString<Map<String, String>>(route?.headers.orEmpty()) }
            .getOrDefault(emptyMap())
        // Scope the shared session to this open: movies clear it, and an episode from another
        // show must not inherit stale episodes, index or next-up state.
        if (displayEpisodeLabel.isBlank() || playbackSession.contentKey != contentKey) {
            playbackSession.clear()
        }
        _episodeIndex.value = playbackSession.currentIndex
        _ui.update {
            it.copy(title = initialTitle())
        }
        viewModelScope.launch {
            val speed = playbackSettings.playbackSpeed.first()
            player.setPlaybackSpeed(speed)
            // Restore the persisted fit mode instead of resetting to Fit on every open (V3).
            val fitMode = playbackSettings.fitMode.first()
            _ui.update { it.copy(speed = speed, fitMode = fitMode) }
            val key = mediaKey ?: ""
            if (key.isBlank()) {
                _ui.update { it.copy(error = "This item does not have a valid direct media URL.") }
            } else {
                open(key)
            }
        }

        player.addListener(
            object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_READY) {
                    retried = false
                    everStarted = true
                }
                _ui.update {
                    it.copy(buffering = (state == Player.STATE_BUFFERING || state == Player.STATE_IDLE))
                }
                // A failed seek/stall can read 0; never let it snap the UI or a save back to the start.
                val position = bestKnownPositionMs()
                if (position > 0) lastKnownPositionMs = position
                _progress.value = Progress(position, player.duration.coerceAtLeast(0L))
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                _ui.update { it.copy(isPlaying = isPlaying) }
                // Poll while playing regardless of controls visibility: Next-Up must trip during the outro, when controls are hidden.
                if (isPlaying) startPositionUpdates()
                if (!isPlaying) saveProgressNow()
            }

            override fun onVideoSizeChanged(videoSize: androidx.media3.common.VideoSize) {
                // Guard VideoSize.UNKNOWN (0x0, e.g. audio-only streams): keep the last known size (V3).
                if (videoSize == androidx.media3.common.VideoSize.UNKNOWN) return
                _ui.update {
                    it.copy(
                        videoWidth = videoSize.width,
                        videoHeight = videoSize.height,
                        videoPixelAspect = videoSize.pixelWidthHeightRatio,
                    )
                }
            }

            override fun onTracksChanged(tracks: androidx.media3.common.Tracks) {
                captureTracks()
                applySavedSubtitlePreference()
            }

            override fun onPlayerError(error: PlaybackException) {
                saveProgressNow()
                // Log the failure type so playable-but-undecodable streams are easy to spot.
                val isDecoderError = error.errorCode in DECODER_ERRORS
                Log.e(
                    TAG,
                    "Playback error code=${error.errorCode} decoderError=$isDecoderError url=${mediaKey ?: "?"} msg=${error.message}",
                    error
                )
                // A reclaimed decoder resource is transient: retry once in place before swapping sources.
                if (error.errorCode == PlaybackException.ERROR_CODE_DECODING_RESOURCES_RECLAIMED && !retried) {
                    retried = true
                    retrySameItem(bestKnownPositionMs())
                    return
                }
                if (isDecoderError) {
                    tryAlternateSource(bestKnownPositionMs())
                    return
                }
                if (!retried) {
                    retried = true
                    val pos = bestKnownPositionMs()
                    val gen = loadGeneration
                    // A 4xx answer means the URL itself is dead; don't trust HEAD or replay it.
                    if (isDeadUrl(error)) {
                        val deadUrl = mediaKey ?: return
                        viewModelScope.launch {
                            val recovered = recoverCurrentStream(deadUrl, pos, gen)
                            if (gen != loadGeneration) return@launch
                            if (!recovered) {
                                tryAlternateSource(pos, notice = SOURCE_RETRY_NOTICE, failedUrl = deadUrl)
                            }
                        }
                        return
                    }
                    // A one-off timeout on the first load usually means the host is not sending bytes.
                    if (!everStarted &&
                        (error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ||
                            error.errorCode == PlaybackException.ERROR_CODE_TIMEOUT)
                    ) {
                        tryAlternateSource(pos, notice = SOURCE_STALL_NOTICE)
                        return
                    }
                    // Retry from the last known position, never from 0.
                    viewModelScope.launch {
                        // Dismiss the retry if the user opened something else while we probed.
                        if (gen != loadGeneration) return@launch
                        val currentUrl = mediaKey ?: return@launch
                        // Probe the current URL first; transient errors re-prepare the same item, never re-resolve.
                        val urlStillAlive = httpProbe.headOk(currentUrl, streamHeaders)
                        if (gen != loadGeneration) return@launch
                        if (urlStillAlive) {
                            retrySameItem(pos)
                            return@launch
                        }
                        val recovered = recoverCurrentStream(currentUrl, pos, gen)
                        if (gen != loadGeneration) return@launch
                        if (!recovered) {
                            // Last resort: re-prepare the current item at the last known position.
                            if (pos > 0) retrySameItem(pos) else _ui.update {
                                it.copy(error = "Could not play this file. Please try again.")
                            }
                        }
                    }
                    return
                }
                _ui.update {
                    it.copy(error = "Could not play this file. Please try again.")
                }
            }
        })

        // Switch sources when buffering makes no progress for a while (also mid-playback).
        viewModelScope.launch {
            var stallSinceMs = -1L
            var lastPosition = -1L
            var lastBuffered = -1L
            while (isActive) {
                delay(1_000)
                val buffering = player.playbackState == Player.STATE_BUFFERING ||
                    (player.playbackState == Player.STATE_IDLE && player.playWhenReady)
                if (!buffering || altInFlight || !player.playWhenReady) {
                    stallSinceMs = -1L
                    lastPosition = -1L
                    lastBuffered = -1L
                    continue
                }
                val position = player.currentPosition
                val buffered = player.bufferedPosition
                if (position != lastPosition || buffered != lastBuffered) {
                    lastPosition = position
                    lastBuffered = buffered
                    stallSinceMs = SystemClock.elapsedRealtime()
                    continue
                }
                if (stallSinceMs < 0) {
                    stallSinceMs = SystemClock.elapsedRealtime()
                    Log.i(TAG, "stall: buffering without progress; will switch after ${STALL_SWITCH_MS}ms")
                } else if (SystemClock.elapsedRealtime() - stallSinceMs >= STALL_SWITCH_MS) {
                    Log.i(TAG, "stall: switching source after ${STALL_SWITCH_MS}ms")
                    stallSinceMs = -1L
                    tryAlternateSource(bestKnownPositionMs(), notice = SOURCE_STALL_NOTICE)
                }
            }
        }

        startProgressSaving()
        startStatsSampling()

        // Netflix-style next-up pill near the end of an episode; hide on seek-back or dismissal.
        viewModelScope.launch {
            _progress.collect { (position, duration) ->
                val inWindow = duration > 0 && position > 0 &&
                    (duration - position) in 1..NEXT_UP_WINDOW_MS
                if (!inWindow) nextUpHidden = false
                val show = inWindow && !nextUpHidden &&
                    playbackSession.next() != null && ui.value.error == null
                if (show != _showNextUp.value) _showNextUp.value = show
            }
        }


    }

    private fun open(key: String) {
        val uri = runCatching { key.toUri() }.getOrNull()
        if (uri != null && uri.scheme in setOf("http", "https") && !uri.host.isNullOrEmpty()) {
            startPlayback(key, uri)
            return
        }
        _ui.update { it.copy(error = "This item does not have a valid direct media URL.") }
    }

    private fun startPlayback(key: String, url: Uri) {
        loadGeneration++
        resetVideoSize()
        lastKnownPositionMs = 0
        everStarted = false
        rejectedUrls.clear()
        rejectedHosts.clear()
        altAttempts = 0
        altInFlight = false
        // Fresh item: drop the previous item's codec/bitrate history.
        declaredKbps = 0L
        currentKbps = 0L
        latestBandwidthBps = 0L
        bitrateHistory.clear()
        videoCodec = null
        audioCodec = null
        audioChannels = 0
        containerMime = null
        applyRequestHeaders()
        subtitlePrefApplied = false
        SpoolRegistry.releaseAllExcept(SpoolRegistry.key(key, streamHeaders))
        _ui.update { it.copy(
            serverHost = url.host?.takeIf { h -> h.isNotBlank() },
            fileSizeBytes = 0L
        ) }
        player.setMediaItem(MediaItem.fromUri(url))
        val gen = loadGeneration
        // Start immediately: only the local history read happens before prepare().
        viewModelScope.launch {
            val resume = resumeKey()
            val resumeMs = history.get(resume)?.let { saved ->
                if (!saved.isFinished && saved.positionMs > 0 &&
                    (saved.durationMs == 0L || saved.positionMs < saved.durationMs)
                ) {
                    saved.positionMs
                } else 0L
            } ?: 0L
            if (gen != loadGeneration) return@launch
            if (redirectIfDeadUrl(key, resumeMs)) return@launch
            if (resumeMs > 0) {
                player.seekTo(resumeMs)
                lastKnownPositionMs = resumeMs
            }
            player.prepare()
            player.playWhenReady = true
            rebuildSeriesSessionIfNeeded()
        }
        // Size and range probes run in the background; they never block playback start.
        viewModelScope.launch {
            val headers = streamHeaders
            val length = withContext(Dispatchers.IO) {
                runCatching { httpProbe.contentLength(key, headers) }.getOrNull()
            }
            if (length != null && gen == loadGeneration) {
                resilientDataSourceFactory.noteLength(key, length)
                _ui.update { it.copy(fileSizeBytes = length) }
            }
            withContext(Dispatchers.IO) { RangeProbe.warmup(probeClient, key, headers) }
        }
    }

    // Clear the previous item's video size so the surface doesn't flash its aspect.
    private fun resetVideoSize() {
        _ui.update { it.copy(videoWidth = 0, videoHeight = 0, videoPixelAspect = 1f) }
    }

    // Details for the content key (Room-cached); supplies IMDb id + season count to resolvers.
    private suspend fun resolveMetadata(): MovieMetadata? =
        runCatching { metadataRepo.details(contentKey.removePrefix("tmdb:")) }.getOrNull()

    // Rebuild the session when an episode launches straight from Continue Watching (session is memory-only).
    private suspend fun rebuildSeriesSessionIfNeeded() {
        if (displayEpisodeLabel.isBlank()) return
        if (playbackSession.hasEpisodes && playbackSession.contentKey == contentKey) return
        if (playbackSession.contentKey != contentKey) playbackSession.clear()
        val title = displayTitle.ifBlank { return }
        val meta = resolveMetadata()
        val catalog = try {
            seriesResolver.resolveSeries(
                title, displayYear,
                imdbId = meta?.imdbId, seasonCount = meta?.numberOfSeasons
            )
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } ?: return
        // TMDB seasons the sources don't list yet.
        val counts = try {
            metadataRepo.seasonEpisodeCounts(contentKey.removePrefix("tmdb:"))
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyMap()
        }
        val merged = catalog.withTmdbSeasons(counts)
        val flat = merged.sortedSeasons().flatMap { it.episodes }
        if (flat.isEmpty()) return
        // Match by url, then by the SxxEyy in the label, then season 1.
        val (labelSeason, labelEpisode) = parseEpisodeLabel(displayEpisodeLabel)
        val index = flat.indexOfFirst { it.url == mediaKey }
            .takeIf { it >= 0 }
            ?: flat.indexOfFirst { it.season == labelSeason && it.episode == labelEpisode }
                .takeIf { it >= 0 }
            ?: flat.indexOfFirst { it.season == 1 } // best effort
        val tmdbId = contentKey.removePrefix("tmdb:").removePrefix("tv:").toLongOrNull()
        val epMeta = if (tmdbId != null) {
            try {
                metadataRepo.seasonEpisodeMeta(tmdbId, merged.sortedSeasons().map { it.number })
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyMap()
            }
        } else emptyMap()
        val names = epMeta.mapValues { (_, eps) ->
            eps.mapNotNull { (num, m) -> m.name?.let { num to it } }.toMap()
        }
        val dates = epMeta.mapValues { (_, eps) ->
            eps.mapNotNull { (num, m) -> m.airDate?.let { num to it } }.toMap()
        }
        playbackSession.set(
            seriesTitle = title,
            contentKey = contentKey,
            posterUrl = displayPosterUrl,
            episodes = flat,
            episodeNames = names,
            episodeDates = dates,
            currentIndex = index.coerceAtLeast(0)
        )
        _episodeIndex.value = index.coerceAtLeast(0)
    }

    // "S03E01 · Name" -> (3, 1); (-1, -1) when absent.
    private fun parseEpisodeLabel(label: String): Pair<Int, Int> {
        val m = Regex("(?i)\\bS(\\d{1,2})E(\\d{1,3})\\b").find(label) ?: return -1 to -1
        return (m.groupValues[1].toIntOrNull() ?: -1) to (m.groupValues[2].toIntOrNull() ?: -1)
    }

    private fun startProgressSaving() {
        viewModelScope.launch {
            while (isActive) {
                delay(10.seconds)
                if (player.isPlaying) saveProgressNow()
            }
        }
    }

    /** Persists the current position; called on pause, background stop and exit. */
    fun saveProgressNow() {
        val key = mediaKey ?: return
        // ExoPlayer must only be touched on the main thread: capture everything before the IO write.
        val position = bestKnownPositionMs()
        val duration = player.duration.coerceAtLeast(0L)
        if (position <= 0L && duration <= 0L) return
        val title = displayTitle.ifBlank {
            runCatching { Uri.decode(key.toUri().lastPathSegment ?: "") }
                .getOrDefault("")
                .ifBlank { "Video" }
        }
        val epLabel = currentEpisodeLabel().ifBlank { null }
        val content = contentKey.ifBlank { key }
        val historyKey = resumeKey()
        val poster = displayPosterUrl
        val year = displayYear
        val headersJson = runCatching { json.encodeToString(streamHeaders.toMap()) }.getOrNull()
        persistScope.launch {
            // Serialized writer: an older position never overwrites a newer one.
            saveMutex.withLock {
                // Never replace real progress with a 0 readout; still record a new buffering entry.
                if (position <= 0L) {
                    val existing = history.get(historyKey)
                    if (existing != null && existing.positionMs > 0L) return@withLock
                }
                history.save(
                    mediaKey = historyKey,
                    groupKey = content,
                    title = title,
                    posterUrl = poster,
                    streamUrl = key,
                    positionMs = position,
                    durationMs = duration,
                    episodeLabel = epLabel,
                    streamHeaders = headersJson,
                    year = year,
                )
            }
        }
    }

    fun pause() {
        player.pause()
        saveProgressNow()
    }

    /** SxxEyy of the episode currently loaded, or null for a movie. */
    private fun currentEpisodeCode(): String? {
        if (playbackSession.contentKey == contentKey) {
            playbackSession.current()?.let { ep ->
                val season = ep.season ?: return@let null
                val episode = ep.episode ?: return@let null
                return episodeCode(season, episode)
            }
        }
        val (season, episode) = parseEpisodeLabel(displayEpisodeLabel)
        return if (season > 0 && episode > 0) episodeCode(season, episode) else null
    }

    private fun episodeCode(season: Int, episode: Int): String =
        "S" + season.toString().padStart(2, '0') +
            "E" + episode.toString().padStart(2, '0')

    /** History key: content key for movies, content key + episode code for series episodes. */
    private fun resumeKey(): String {
        val base = contentKey.ifBlank { mediaKey.orEmpty() }
        val code = currentEpisodeCode() ?: return base
        return "$base#$code"
    }

    /** Display label for the episode currently loaded (real name when known). */
    private fun currentEpisodeLabel(): String {
        val ep = playbackSession.current() ?: return displayEpisodeLabel
        val name = playbackSession.nameFor(ep.season, ep.episode)
            ?: "Episode ${ep.episode ?: (_episodeIndex.value + 1)}"
        val code = "S" + (ep.season ?: 0).toString().padStart(2, '0') +
            "E" + (ep.episode ?: 0).toString().padStart(2, '0')
        return "$code \u00b7 $name"
    }

    /** Player top-bar title: episode label for series, show/movie title otherwise, never the raw source filename. */
    private fun initialTitle(): String = displayEpisodeLabel.ifBlank { displayTitle }

    /** Switches playback to another episode of the session's series. */
    fun playEpisode(index: Int) {
        loadGeneration++
        val episodes = playbackSession.episodes
        if (index !in episodes.indices) return
        val ep = episodes[index]
        if (isEpisodeUpcoming(ep)) {
            _ui.update { it.copy(notice = "This episode hasn't aired yet.", buffering = false) }
            return
        }
        // TMDB-only entry: resolve a stream first.
        if (ep.url.isBlank()) {
            resolveAndPlayEpisode(index)
            return
        }
        saveProgressNow()
        playbackSession.currentIndex = index
        _episodeIndex.value = index
        nextUpHidden = false
        _showNextUp.value = false
        retried = false
        rejectedUrls.clear()
        rejectedHosts.clear()
        altAttempts = 0
        altInFlight = false
        mediaKey = ep.url
        streamHeaders = ep.headers
        subtitlePrefApplied = false
        lastKnownPositionMs = 0
        everStarted = false
        // Fresh episode: drop the previous item's codec/bitrate history.
        declaredKbps = 0L
        currentKbps = 0L
        latestBandwidthBps = 0L
        bitrateHistory.clear()
        videoCodec = null
        audioCodec = null
        audioChannels = 0
        containerMime = null
        _ui.update {
            it.copy(
                title = currentEpisodeLabel(),
                error = null,
                notice = null,
                buffering = true,
                serverHost = ep.url.toUri().host?.takeIf { h -> h.isNotBlank() },
                fileSizeBytes = 0L,
            )
        }
        resetVideoSize()
        val baseKey = contentKey.ifBlank { ep.url }
        val epKey = ep.season?.let { s -> ep.episode?.let { e -> "$baseKey#${episodeCode(s, e)}" } } ?: baseKey
        val gen = loadGeneration
        viewModelScope.launch {
            applyRequestHeaders(ep.headers)
            SpoolRegistry.releaseAllExcept(SpoolRegistry.key(ep.url, ep.headers))
            val resumeMs = history.get(epKey)?.let { saved ->
                if (!saved.isFinished && saved.positionMs > 0 &&
                    (saved.durationMs == 0L || saved.positionMs < saved.durationMs)
                ) {
                    saved.positionMs
                } else 0L
            } ?: 0L
            if (gen != loadGeneration) return@launch
            if (redirectIfDeadUrl(ep.url, resumeMs, ep.headers)) return@launch
            player.setMediaItem(MediaItem.fromUri(ep.url.toUri()))
            if (resumeMs > 0) {
                player.seekTo(resumeMs)
                lastKnownPositionMs = resumeMs
            }
            player.prepare()
            player.playWhenReady = true
        }
        viewModelScope.launch {
            val headers = ep.headers
            val length = withContext(Dispatchers.IO) {
                runCatching { httpProbe.contentLength(ep.url, headers) }.getOrNull()
            }
            if (length != null && gen == loadGeneration) {
                resilientDataSourceFactory.noteLength(ep.url, length)
                _ui.update { it.copy(fileSizeBytes = length) }
            }
            withContext(Dispatchers.IO) { RangeProbe.warmup(probeClient, ep.url, headers) }
        }
    }

    // TMDB-only episode: find a stream, patch the session, then play.
    private fun resolveAndPlayEpisode(index: Int) {
        loadGeneration++
        val gen = loadGeneration
        val ep = playbackSession.episodes.getOrNull(index) ?: return
        _ui.update {
            it.copy(
                title = currentEpisodeLabel(),
                error = null,
                notice = null,
                buffering = true,
                serverHost = ep.url.toUri().host?.takeIf { h -> h.isNotBlank() },
                fileSizeBytes = 0L,
            )
        }
        viewModelScope.launch {
            val meta = resolveMetadata()
            val pending = if (ep.lazyItemId != null) seriesResolver.resolvePendingEpisode(ep) else null
            val resolved = pending ?: seriesResolver.alternateEpisode(
                title = displayTitle,
                year = displayYear,
                imdbId = meta?.imdbId,
                seasonCount = meta?.numberOfSeasons,
                season = ep.season,
                episode = ep.episode,
                failedUrl = "",
                exclude = emptySet(),
            )
            // User picked another episode or item while this resolve was running.
            if (gen != loadGeneration) return@launch
            if (resolved == null) {
                _ui.update {
                    it.copy(buffering = false, error = "No source has this episode yet.")
                }
                return@launch
            }
            playbackSession.episodes = playbackSession.episodes
                .toMutableList()
                .also { it[index] = resolved }
            playEpisode(index)
        }
    }

    fun playNextEpisode() {
        playEpisode(_episodeIndex.value + 1)
    }

    fun dismissNextUp() {
        nextUpHidden = true
        _showNextUp.value = false
    }

    /** Real episode name when TMDB has it, else "Episode N". */
    fun episodeNameFor(ep: EpisodeStream): String =
        playbackSession.nameFor(ep.season, ep.episode)
            ?: "Episode ${ep.episode ?: ""}"

    fun episodeDateFor(ep: EpisodeStream): String? =
        playbackSession.episodeDates[ep.season]?.get(ep.episode)

    fun isEpisodeUpcoming(ep: EpisodeStream): Boolean = isUpcoming(episodeDateFor(ep))

    fun nextEpisodeLabel(): String? {
        val next = playbackSession.next() ?: return null
        val name = playbackSession.nameFor(next.season, next.episode)
            ?: "Episode ${next.episode ?: ""}"
        val code = "S" + (next.season ?: 0).toString().padStart(2, '0') +
            "E" + (next.episode ?: 0).toString().padStart(2, '0')
        return "$code \u00b7 $name"
    }

    fun setControlsVisible(visible: Boolean) {
        controlsVisible = visible
        if (visible && player.isPlaying) startPositionUpdates()
    }

    /** Ticks position while playing, independent of controls (Next-Up needs it). */
    private fun startPositionUpdates() {
        if (progressLoop?.isActive == true) return
        progressLoop = viewModelScope.launch {
            while (isActive && player.isPlaying) {
                delay(500.milliseconds)
                val duration = player.duration.coerceAtLeast(0L)
                if (duration > 0) {
                    val position = player.currentPosition
                    if (position > 0) lastKnownPositionMs = position
                    _progress.value = Progress(if (position > 0) position else lastKnownPositionMs, duration)
                }
            }
        }
    }

    /** Live "stats for nerds" sampling: refresh the current bitrate/position/buffer into stats. */
    private fun startStatsSampling() {
        viewModelScope.launch {
            while (isActive) {
                delay(500.milliseconds)
                refreshStats()
            }
        }
    }

    private fun refreshStats() {
        // Live bitrate from the bandwidth meter, not the container-declared value.
        val measuredKbps = (latestBandwidthBps / 1000L).coerceAtLeast(0L)
        val effectiveKbps = if (measuredKbps > 0) measuredKbps else declaredKbps
        currentKbps = effectiveKbps
        if (effectiveKbps > 0) {
            bitrateHistory.addLast(effectiveKbps)
            if (bitrateHistory.size > MAX_BITRATE_SAMPLES) bitrateHistory.removeFirst()
        }
        _stats.value = PlayerStats(
            positionMs = bestKnownPositionMs(),
            durationMs = player.duration.coerceAtLeast(0L),
            bufferedMs = (player.bufferedPosition - player.currentPosition).coerceAtLeast(0L),
            videoBitrateKbps = effectiveKbps,
            videoCodec = videoCodec,
            videoWidth = player.videoSize.width,
            videoHeight = player.videoSize.height,
            audioCodec = audioCodec,
            audioChannels = audioChannels,
            containerMime = containerMime,
            isBuffering = player.playbackState == Player.STATE_BUFFERING,
            bitrateHistory = bitrateHistory.toList()
        )
    }

    /** Capture video/audio codec + container from the player's track groups (static-ish; refresh each call). */
    private fun captureTracks() {
        val tracks = player.currentTracks
        var vCodec: String? = null
        var vWidth = 0
        var vHeight = 0
        var aCodec: String? = null
        var aCh = 0
        var mime: String? = null
        for (group in tracks.groups) {
            val track = group.mediaTrackGroup.getFormat(0)
            if (group.type == C.TRACK_TYPE_VIDEO) {
                vCodec = track.codecs ?: track.sampleMimeType
                vWidth = track.width
                vHeight = track.height
                mime = track.containerMimeType ?: track.sampleMimeType
                // Format.bitrate is the media's declared bitrate (bps); keep as fallback (kbps).
                if (track.bitrate > 0) {
                    declaredKbps = track.bitrate / 1000L
                }
            } else if (group.type == C.TRACK_TYPE_AUDIO) {
                aCodec = track.codecs ?: track.sampleMimeType
                aCh = track.channelCount
            }
        }
        videoCodec = vCodec
        audioCodec = aCodec
        audioChannels = aCh
        containerMime = mime ?: containerMime
        _stats.update { it.copy(
            videoCodec = vCodec,
            videoWidth = vWidth,
            videoHeight = vHeight,
            audioCodec = aCodec,
            audioChannels = aCh,
            containerMime = mime ?: it.containerMime
        ) }
    }

    fun togglePlayPause() {
        if (player.isPlaying) {
            player.pause()
            saveProgressNow()
        } else if (player.playbackState == Player.STATE_ENDED) {
            // At ENDED, play() alone is a no-op; restart from the beginning.
            player.seekTo(0)
            lastKnownPositionMs = 0
            player.play()
        } else {
            player.play()
        }
    }

    fun seekBy(deltaMs: Long) {
        // bestKnown: a transient 0 readout (mid-recovery) must not turn a forward skip into a jump to ~10s.
        seekTo((bestKnownPositionMs() + deltaMs).coerceAtLeast(0L))
    }

    fun seekTo(positionMs: Long) {
        player.seekTo(positionMs)
        lastKnownPositionMs = positionMs
        _progress.value = Progress(positionMs, player.duration.coerceAtLeast(0L))
    }

    fun setSpeed(speed: Float) {
        player.setPlaybackSpeed(speed)
        _ui.update { it.copy(speed = speed) }
        viewModelScope.launch { playbackSettings.setPlaybackSpeed(speed) }
    }

    // Fit modes drive surface size; the renderer fills whatever rect it gets.
    fun setFitMode(mode: FitMode) {
        _ui.update { it.copy(fitMode = mode) }
        viewModelScope.launch { playbackSettings.setFitMode(mode) }
    }

    fun toggleLock() {
        _ui.update { it.copy(locked = !it.locked) }
    }

    /** Applies track picks; subtitles are only touched when [touchSubtitles], so an audio-only pick never disables them. */
    fun selectTracks(
        audioGroupIndex: Int?,
        audioTrackIndex: Int?,
        subtitleGroupIndex: Int?,
        subtitleTrackIndex: Int?,
        touchSubtitles: Boolean
    ) {
        val tracks = player.currentTracks
        player.trackSelectionParameters = player.trackSelectionParameters
            .buildUpon()
            .apply {
                    // Only touch audio overrides when the user actually picked an audio track;
                    // subtitle-only selections must not reset a manual audio choice.
                    if (audioGroupIndex != null && audioTrackIndex != null &&
                        audioGroupIndex in tracks.groups.indices
                    ) {
                        val group = tracks.groups[audioGroupIndex]
                        if (audioTrackIndex in 0 until group.length) {
                            clearOverridesOfType(C.TRACK_TYPE_AUDIO)
                            addOverride(
                                androidx.media3.common.TrackSelectionOverride(
                                    group.mediaTrackGroup,
                                    audioTrackIndex
                                )
                            )
                        }
                    }
                    if (touchSubtitles) {
                        clearOverridesOfType(C.TRACK_TYPE_TEXT)
                        // "Off" disables the text type so embedded subtitles stay off.
                        setTrackTypeDisabled(C.TRACK_TYPE_TEXT, subtitleGroupIndex == null)
                        if (subtitleGroupIndex != null && subtitleTrackIndex != null &&
                            subtitleGroupIndex in tracks.groups.indices
                        ) {
                            val group = tracks.groups[subtitleGroupIndex]
                            if (subtitleTrackIndex in 0 until group.length) {
                                addOverride(
                                    androidx.media3.common.TrackSelectionOverride(
                                        group.mediaTrackGroup,
                                        subtitleTrackIndex
                                    )
                                )
                            }
                        }
                        // Remember the choice for this movie/episode.
                        subtitlePrefApplied = true
                        val selectedKey = if (subtitleGroupIndex == null || subtitleTrackIndex == null) {
                            SUBTITLE_PREF_OFF
                        } else {
                            tracks.groups.getOrNull(subtitleGroupIndex)
                                ?.takeIf { subtitleTrackIndex in 0 until it.length }
                                ?.let { subtitleTrackKey(it.getTrackFormat(subtitleTrackIndex)) }
                                ?: SUBTITLE_PREF_OFF
                        }
                        val prefKey = resumeKey()
                        viewModelScope.launch { playbackSettings.setSubtitlePreference(prefKey, selectedKey) }
                    }
                }
            .build()
    }

    private fun subtitleTrackKey(format: Format): String =
        listOfNotNull(format.language, format.label).joinToString("|").ifBlank { format.id.orEmpty() }

    /** Applies the saved subtitle choice for this movie/episode once per load. */
    private fun applySavedSubtitlePreference() {
        if (subtitlePrefApplied) return
        val tracks = player.currentTracks
        if (tracks.groups.none { it.type == C.TRACK_TYPE_TEXT }) return
        subtitlePrefApplied = true
        val prefKey = resumeKey()
        viewModelScope.launch {
            val pref = playbackSettings.subtitlePreference(prefKey) ?: return@launch
            val params = player.trackSelectionParameters.buildUpon()
            params.clearOverridesOfType(C.TRACK_TYPE_TEXT)
            if (pref == SUBTITLE_PREF_OFF) {
                params.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                player.trackSelectionParameters = params.build()
                return@launch
            }
            val current = player.currentTracks
            for (group in current.groups) {
                if (group.type != C.TRACK_TYPE_TEXT) continue
                var matched = false
                for (i in 0 until group.length) {
                    if (subtitleTrackKey(group.getTrackFormat(i)) == pref) {
                        params.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                        params.addOverride(
                            androidx.media3.common.TrackSelectionOverride(group.mediaTrackGroup, i)
                        )
                        matched = true
                        break
                    }
                }
                if (matched) {
                    player.trackSelectionParameters = params.build()
                    return@launch
                }
            }
        }
    }

    /** Re-prepares the current item after a play failure. */
    fun retryPlayback() {
        _ui.update { it.copy(error = null, buffering = true) }
        retried = false
        if (player.currentMediaItem != null) {
            if (player.playbackState == Player.STATE_ENDED) player.seekTo(0)
            player.prepare()
            player.playWhenReady = true
        } else {
            mediaKey?.let { key -> viewModelScope.launch { open(key) } }
        }
    }

    private fun playUrl(url: String, positionMs: Long, headers: Map<String, String> = streamHeaders) {
        resetVideoSize()
        subtitlePrefApplied = false
        lastKnownPositionMs = positionMs
        latestBandwidthBps = 0L
        everStarted = false
        applyRequestHeaders(headers)
        SpoolRegistry.releaseAllExcept(SpoolRegistry.key(url, headers))
        _ui.update {
            it.copy(
                error = null,
                notice = null,
                serverHost = url.toUri().host?.takeIf { h -> h.isNotBlank() },
                fileSizeBytes = 0L,
            )
        }
        warmupRange(url, headers)
        player.clearMediaItems()
        player.setMediaItem(MediaItem.fromUri(url.toUri()))
        player.seekTo(positionMs)
        player.prepare()
        player.playWhenReady = true
        // Refresh the reported file size for the new source.
        viewModelScope.launch {
            val size = runCatching { httpProbe.contentLength(url, headers) }.getOrNull()
            resilientDataSourceFactory.noteLength(url, size ?: 0L)
            _ui.update { it.copy(fileSizeBytes = size ?: 0L) }
        }
    }

    private fun retrySameItem(positionMs: Long) {
        val item = player.currentMediaItem ?: return
        resetVideoSize()
        subtitlePrefApplied = false
        lastKnownPositionMs = positionMs
        latestBandwidthBps = 0L
        everStarted = false
        mediaKey?.let { key ->
            SpoolRegistry.releaseAllExcept(SpoolRegistry.key(key, streamHeaders))
            warmupRange(key)
        }
        player.clearMediaItems()
        player.setMediaItem(item)
        player.seekTo(positionMs)
        player.prepare()
        player.playWhenReady = true
    }

    /** True when the failure is the server rejecting the URL (401/403/404/410). */
    private fun isDeadUrl(error: PlaybackException): Boolean {
        var cause: Throwable? = error
        while (cause != null) {
            if (cause is HttpDataSource.InvalidResponseCodeException && cause.responseCode in DEAD_HTTP_CODES) return true
            if (cause is SpoolHttpException && cause.code in DEAD_HTTP_CODES) return true
            cause = cause.cause
        }
        return false
    }

    /** Series season/episode of the item currently being played, or null for movies. */
    private fun currentEpisodeRef(): Pair<Int, Int>? {
        if (playbackSession.contentKey == contentKey) {
            playbackSession.current()?.let { ep ->
                val season = ep.season
                val episode = ep.episode
                if (season != null && episode != null) return season to episode
            }
        }
        val (season, episode) = parseEpisodeLabel(displayEpisodeLabel)
        return if (season > 0 && episode > 0) season to episode else null
    }

    /**
     * Re-resolves the same item after its URL dies: refreshes the RoarZone token, or asks the
     * series/movie resolver again. Only accepts a URL for the same episode or movie.
     */
    private suspend fun recoverCurrentStream(url: String, pos: Long, gen: Long): Boolean {
        // RoarZone/Emby URLs embed a short-lived token: re-auth and rebuild the HLS URL first.
        if (roarZoneResolver.isRoarStream(url)) {
            val fresh = runCatching { roarZoneResolver.refreshUrl(url) }.getOrNull()
            if (gen != loadGeneration) return true
            if (!fresh.isNullOrBlank() && fresh != url && fresh !in rejectedUrls) {
                rejectedUrls += url
                mediaKey = fresh
                streamHeaders = emptyMap()
                retried = false
                _ui.update { it.copy(notice = null) }
                playUrl(fresh, pos, emptyMap())
                return true
            }
        }
        val title = displayTitle.ifBlank { displayEpisodeLabel.ifBlank { "" } }
        if (title.isBlank()) return false
        val meta = resolveMetadata()
        val episode = currentEpisodeRef()
        if (episode != null) {
            val alt = runCatching {
                seriesResolver.alternateEpisode(
                    title = title,
                    year = displayYear,
                    imdbId = meta?.imdbId,
                    seasonCount = meta?.numberOfSeasons,
                    season = episode.first,
                    episode = episode.second,
                    failedUrl = url,
                    exclude = rejectedUrls + url,
                )
            }.getOrNull()
            if (gen != loadGeneration) return true
            if (alt != null && alt.url.isNotBlank() && alt.url !in rejectedUrls) {
                rejectedUrls += url
                mediaKey = alt.url
                streamHeaders = alt.headers
                retried = false
                _ui.update { it.copy(notice = null) }
                playUrl(alt.url, pos, alt.headers)
                return true
            }
            return false
        }
        val fresh = runCatching {
            streamResolver.resolve(title, displayYear, imdbId = meta?.imdbId, force = true)
        }.getOrNull()
        if (gen != loadGeneration) return true
        // Accept a different URL only when it is the same movie.
        if (fresh != null && fresh.url != url && fresh.url !in rejectedUrls &&
            StreamMeta.sameMovieTitle(url, fresh.url)
        ) {
            rejectedUrls += url
            mediaKey = fresh.url
            streamHeaders = fresh.headers
            retried = false
            _ui.update { it.copy(notice = null) }
            playUrl(fresh.url, pos, fresh.headers)
            return true
        }
        return false
    }

    /** Routes to an alternate source when the server refuses the URL. */
    private fun redirectIfDeadUrl(
        url: String,
        positionMs: Long = 0L,
        headers: Map<String, String> = streamHeaders,
    ): Boolean {
        val code = RangeProbe.status(url, headers)
        if (code == null || code !in DEAD_HTTP_CODES) return false
        rejectedUrls += url
        val gen = loadGeneration
        viewModelScope.launch {
            val recovered = recoverCurrentStream(url, positionMs, gen)
            if (gen != loadGeneration) return@launch
            if (!recovered) {
                tryAlternateSource(positionMs, notice = SOURCE_RETRY_NOTICE, failedUrl = url)
            }
        }
        return true
    }

    /** Tries another source/quality after a decoder or dead-URL failure. */
    private fun tryAlternateSource(pos: Long, notice: String = DECODER_ALT_NOTICE, failedUrl: String = mediaKey ?: "") {
        val failed = failedUrl
        if (failed.isBlank()) return
        if (altInFlight) return
        altInFlight = true
        rejectedUrls += failed
        runCatching { failed.toUri().host?.lowercase() }.getOrNull()?.let { rejectedHosts += it }
        if (altAttempts++ >= MAX_ALT_ATTEMPTS) {
            altInFlight = false
            _ui.update {
                it.copy(error = "No playable version found for this device.", notice = null, buffering = false)
            }
            return
        }
        _ui.update {
            it.copy(
                buffering = true,
                notice = notice,
            )
        }
        viewModelScope.launch {
            try {
                val gen = loadGeneration
                val title = displayTitle.ifBlank { displayEpisodeLabel.ifBlank { "" } }
                if (title.isBlank()) {
                    _ui.update {
                        it.copy(
                            error = "No playable version found for this device.",
                            notice = null,
                            buffering = false
                        )
                    }
                    return@launch
                }
                val meta = resolveMetadata()
                val episode = currentEpisodeRef()
                val alt = if (episode != null) {
                    seriesResolver.alternateEpisode(
                        title = title,
                        year = displayYear,
                        imdbId = meta?.imdbId,
                        seasonCount = meta?.numberOfSeasons,
                        season = episode.first,
                        episode = episode.second,
                        failedUrl = failed,
                        exclude = rejectedUrls,
                    )?.let { it.url to it.headers }
                } else {
                    streamResolver.resolveAlternate(
                        title = title,
                        year = displayYear,
                        imdbId = meta?.imdbId,
                        exclude = rejectedUrls,
                        excludeHosts = rejectedHosts.toSet(),
                    )?.let { it.url to it.headers }
                }
                if (alt == null) {
                    _ui.update {
                        it.copy(
                            error = "No playable version found for this device.",
                            notice = null,
                            buffering = false
                        )
                    }
                } else {
                    // Another title started while we resolved; don't yank playback away from it.
                    if (gen != loadGeneration) return@launch
                    val (altUrl, altHeaders) = alt
                    mediaKey = altUrl
                    streamHeaders = altHeaders
                    retried = false
                    _ui.update { it.copy(notice = null) }
                    playUrl(altUrl, pos, altHeaders)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _ui.update {
                    it.copy(error = "Could not play this file. Please try again.", notice = null, buffering = false)
                }
            } finally {
                altInFlight = false
            }
        }
    }

    private fun applyRequestHeaders(headers: Map<String, String> = streamHeaders) {
        streamHeaders = headers.toMap()
        resilientDataSourceFactory.requestHeaders = streamHeaders
    }

    private fun warmupRange(url: String, headers: Map<String, String> = streamHeaders) {
        viewModelScope.launch { RangeProbe.warmup(probeClient, url, headers) }
    }

    override fun onCleared() {
        // Player is still valid on the main thread here; capture then persist.
        saveProgressNow()
        player.release()
        SpoolRegistry.releaseAll()
    }

    private companion object {
        const val NEXT_UP_WINDOW_MS = 75_000L
        const val READ_TIMEOUT_MS = 25_000
        private const val MAX_BITRATE_SAMPLES = 120
        const val MAX_VIDEO_WIDTH = 3840
        const val MAX_VIDEO_HEIGHT = 2160
        const val LOW_RAM_MAX_WIDTH = 1920
        const val LOW_RAM_MAX_HEIGHT = 1080
        private val DEAD_HTTP_CODES = setOf(401, 403, 404, 410)
        private const val TAG = "PlayerViewModel"
        /** Decoder-related PlaybackException codes (video/audio codec failures, not network). */
        private val DECODER_ERRORS =
            PlaybackException.ERROR_CODE_DECODER_INIT_FAILED..
                PlaybackException.ERROR_CODE_DECODING_RESOURCES_RECLAIMED
        private const val MAX_ALT_ATTEMPTS = 3
        private const val SUBTITLE_PREF_OFF = "off"
        private const val DECODER_ALT_NOTICE =
            "Your device can't decode this video format. Trying an alternate source..."
        private const val SOURCE_RETRY_NOTICE =
            "This stream is not responding. Trying an alternate source..."
        private const val SOURCE_STALL_NOTICE =
            "This stream is stalling. Trying another source..."
        private const val STALL_SWITCH_MS = 2_500L
    }
}
