package com.ftpflix.core.config

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.Json
import javax.inject.Inject
import javax.inject.Singleton

private val Context.playbackDataStore by preferencesDataStore(name = "playback_settings")

/** How the video fills the screen; drives the player surface size (see PlayerScreen.fitModifier). */
enum class FitMode { Fit, Crop, Stretch, Original }

@Singleton
class PlaybackSettings @Inject constructor(
    @ApplicationContext private val context: Context,
    private val json: Json,
) {
    private val KEY_SPEED = floatPreferencesKey("playback_speed")
    private val KEY_FIT = stringPreferencesKey("fit_mode")
    private val KEY_SUBTITLES = stringPreferencesKey("subtitle_prefs")

    val playbackSpeed: Flow<Float> = context.playbackDataStore.data.map {
        it[KEY_SPEED] ?: 1f
    }

    suspend fun setPlaybackSpeed(speed: Float) {
        context.playbackDataStore.edit { it[KEY_SPEED] = speed }
    }

    // Persisted fit mode; restored on player open.
    val fitMode: Flow<FitMode> = context.playbackDataStore.data.map { prefs ->
        prefs[KEY_FIT]?.let { name ->
            runCatching { FitMode.valueOf(name) }.getOrNull()
        } ?: FitMode.Fit
    }

    suspend fun setFitMode(mode: FitMode) {
        context.playbackDataStore.edit { it[KEY_FIT] = mode.name }
    }

    /** Saved subtitle track key for a movie/episode, or null when nothing was chosen yet. */
    suspend fun subtitlePreference(key: String): String? {
        val raw = context.playbackDataStore.data.first()[KEY_SUBTITLES] ?: return null
        return runCatching { json.decodeFromString<Map<String, String>>(raw)[key] }.getOrNull()
    }

    suspend fun setSubtitlePreference(key: String, value: String) {
        context.playbackDataStore.edit { prefs ->
            val current = prefs[KEY_SUBTITLES]?.let {
                runCatching { json.decodeFromString<Map<String, String>>(it) }.getOrNull()
            } ?: emptyMap()
            prefs[KEY_SUBTITLES] = json.encodeToString(current + (key to value))
        }
    }
}
