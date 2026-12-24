package com.ftpflix.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.ftpflix.core.config.AppearanceConfig
import com.ftpflix.core.config.AppearanceSettings
import com.ftpflix.core.config.BlurQuality
import com.ftpflix.core.config.NavBarStyle
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class AppearanceViewModel @Inject constructor(
    private val settings: AppearanceSettings,
) : ViewModel() {

    val config: StateFlow<AppearanceConfig> = settings.config
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), AppearanceConfig())

    fun setBlurEnabled(enabled: Boolean) {
        viewModelScope.launch { settings.setBlurEnabled(enabled) }
    }

    fun setBlurStrength(strength: Float) {
        viewModelScope.launch { settings.setBlurStrength(strength) }
    }

    fun setBlurQuality(quality: BlurQuality) {
        viewModelScope.launch { settings.setBlurQuality(quality) }
    }

    fun setNavBarStyle(style: NavBarStyle) {
        viewModelScope.launch { settings.setNavBarStyle(style) }
    }

    fun setNavBlur(enabled: Boolean) {
        viewModelScope.launch { settings.setNavBlur(enabled) }
    }

    fun setDynamicColor(enabled: Boolean) {
        viewModelScope.launch { settings.setDynamicColor(enabled) }
    }
}
