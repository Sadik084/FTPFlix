package com.ftpflix

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ftpflix.core.config.AppearanceConfig
import com.ftpflix.core.config.AppearanceSettings
import com.ftpflix.ui.navigation.AppNavHost
import com.ftpflix.ui.theme.FtpFlixTheme
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

@AndroidEntryPoint
class MainActivity : ComponentActivity() {

    @Inject
    lateinit var appearanceSettings: AppearanceSettings

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent {
            val appearance by appearanceSettings.config
                .collectAsStateWithLifecycle(initialValue = AppearanceConfig())
            FtpFlixTheme(dynamicColor = appearance.dynamicColor) {
                AppNavHost(appearance = appearance)
            }
        }
    }
}
