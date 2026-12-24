package com.ftpflix.core.config

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

private val Context.appearanceDataStore by preferencesDataStore(name = "appearance_settings")

enum class BlurQuality { AUTO, LOW, MEDIUM, HIGH }

enum class NavBarStyle { ISLAND, CLASSIC }

private const val DEFAULT_BLUR_STRENGTH = 0.35f
private const val STRENGTH_VERSION = 2

data class AppearanceConfig(
    val blurEnabled: Boolean = true,
    /** 0.2 = clearer glass, 0.95 = stronger blur. */
    val blurStrength: Float = DEFAULT_BLUR_STRENGTH,
    val blurQuality: BlurQuality = BlurQuality.AUTO,
    val navBarStyle: NavBarStyle = NavBarStyle.ISLAND,
    val navBlur: Boolean = true,
    val dynamicColor: Boolean = true,
)

@Singleton
class AppearanceSettings @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val KEY_BLUR_ENABLED = booleanPreferencesKey("blur_enabled")
    private val KEY_BLUR_STRENGTH = floatPreferencesKey("blur_strength")
    private val KEY_STRENGTH_VERSION = intPreferencesKey("blur_strength_version")
    private val KEY_BLUR_QUALITY = stringPreferencesKey("blur_quality")
    private val KEY_NAV_STYLE = stringPreferencesKey("nav_bar_style")
    private val KEY_NAV_BLUR = booleanPreferencesKey("nav_blur")
    private val KEY_DYNAMIC_COLOR = booleanPreferencesKey("dynamic_color")

    val config: Flow<AppearanceConfig> = context.appearanceDataStore.data.map { prefs ->
        // Version 1 stored the old stronger default; reset it to the clearer default once.
        val strengthVersion = prefs[KEY_STRENGTH_VERSION] ?: 1
        val storedStrength = if (strengthVersion >= STRENGTH_VERSION) {
            prefs[KEY_BLUR_STRENGTH] ?: DEFAULT_BLUR_STRENGTH
        } else {
            DEFAULT_BLUR_STRENGTH
        }
        AppearanceConfig(
            blurEnabled = prefs[KEY_BLUR_ENABLED] ?: true,
            blurStrength = storedStrength.coerceIn(0.2f, 0.95f),
            blurQuality = prefs[KEY_BLUR_QUALITY]
                ?.let { name -> runCatching { BlurQuality.valueOf(name) }.getOrNull() }
                ?: BlurQuality.AUTO,
            navBarStyle = prefs[KEY_NAV_STYLE]
                ?.let { name -> runCatching { NavBarStyle.valueOf(name) }.getOrNull() }
                ?: NavBarStyle.ISLAND,
            navBlur = prefs[KEY_NAV_BLUR] ?: true,
            dynamicColor = prefs[KEY_DYNAMIC_COLOR] ?: true,
        )
    }

    suspend fun setBlurEnabled(enabled: Boolean) {
        context.appearanceDataStore.edit { it[KEY_BLUR_ENABLED] = enabled }
    }

    suspend fun setBlurStrength(strength: Float) {
        context.appearanceDataStore.edit {
            it[KEY_BLUR_STRENGTH] = strength.coerceIn(0.2f, 0.95f)
            it[KEY_STRENGTH_VERSION] = STRENGTH_VERSION
        }
    }

    suspend fun setBlurQuality(quality: BlurQuality) {
        context.appearanceDataStore.edit { it[KEY_BLUR_QUALITY] = quality.name }
    }

    suspend fun setNavBarStyle(style: NavBarStyle) {
        context.appearanceDataStore.edit { it[KEY_NAV_STYLE] = style.name }
    }

    suspend fun setNavBlur(enabled: Boolean) {
        context.appearanceDataStore.edit { it[KEY_NAV_BLUR] = enabled }
    }

    suspend fun setDynamicColor(enabled: Boolean) {
        context.appearanceDataStore.edit { it[KEY_DYNAMIC_COLOR] = enabled }
    }
}
