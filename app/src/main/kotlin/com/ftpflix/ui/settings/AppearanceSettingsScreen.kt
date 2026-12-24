package com.ftpflix.ui.settings

import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ftpflix.core.config.BlurQuality
import com.ftpflix.core.config.NavBarStyle
import com.ftpflix.ui.components.SingleSelectSegmentedRow
import com.ftpflix.ui.theme.Spacing
import kotlin.math.roundToInt

@Composable
fun AppearanceSettingsScreen(
    onBack: () -> Unit,
    vm: AppearanceViewModel = hiltViewModel(),
) {
    val config by vm.config.collectAsStateWithLifecycle()
    var strengthDraft by remember(config.blurStrength) { mutableFloatStateOf(config.blurStrength) }
    val supportsDynamicColor = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S

    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .statusBarsPadding(),
        ) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(start = Spacing.sm, end = Spacing.lg, top = Spacing.sm, bottom = Spacing.md),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Spacing.xs),
            ) {
                IconButton(onClick = onBack) {
                    Icon(
                        Icons.AutoMirrored.Rounded.ArrowBack,
                        contentDescription = "Back",
                        tint = MaterialTheme.colorScheme.onSurface,
                    )
                }
                Column {
                    Text(
                        "Appearance",
                        style = MaterialTheme.typography.headlineSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        "Glass blur, bottom navigation & colors",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            // Order: blur first (the main setting), then navigation, then colors.
            AppearanceSectionLabel("Blur & Glass")
            AppearanceCard {
                AppearanceSwitchRow(
                    title = "Enable blur",
                    subtitle = "Frosted glass behind player controls, panels and navigation",
                    checked = config.blurEnabled,
                    onCheckedChange = vm::setBlurEnabled,
                )
                if (config.blurEnabled) {
                    AppearanceDivider()
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = Spacing.md, vertical = 12.dp)
                    ) {
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                "Blur strength",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                strengthLabel(strengthDraft),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                        Text(
                            "Clearer keeps more detail visible. Stronger hides more of the video.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.height(4.dp))
                        Slider(
                            value = strengthDraft,
                            onValueChange = { strengthDraft = it },
                            onValueChangeFinished = { vm.setBlurStrength(strengthDraft) },
                            valueRange = 0.2f..0.95f,
                        )
                    }
                    AppearanceDivider()
                    AppearanceChoiceBlock(
                        title = "Blur quality",
                        subtitle = "Higher quality uses more GPU. Auto is best for low-end devices.",
                        options = listOf("Auto", "Low", "Medium", "High"),
                        selectedIndex = config.blurQuality.ordinal,
                        onSelect = { vm.setBlurQuality(BlurQuality.entries[it]) },
                    )
                }
            }

            Spacer(Modifier.height(Spacing.xl))

            AppearanceSectionLabel("Bottom Navigation")
            AppearanceCard {
                AppearanceChoiceBlock(
                    title = "Bar style",
                    subtitle = if (config.navBarStyle == NavBarStyle.ISLAND) {
                        "Island floats over content. Hold it, then swipe to move the glass."
                    } else {
                        "Classic solid bar with icons and labels."
                    },
                    options = listOf("Island", "Classic"),
                    selectedIndex = config.navBarStyle.ordinal,
                    onSelect = { vm.setNavBarStyle(NavBarStyle.entries[it]) },
                )
                if (config.navBarStyle == NavBarStyle.ISLAND) {
                    AppearanceDivider()
                    AppearanceSwitchRow(
                        title = "Navigation blur",
                        subtitle = if (config.blurEnabled) {
                            "Real-time blurred content behind the island"
                        } else {
                            "Turn on Enable blur to use navigation blur"
                        },
                        checked = config.navBlur && config.blurEnabled,
                        enabled = config.blurEnabled,
                        onCheckedChange = vm::setNavBlur,
                    )
                }
            }

            Spacer(Modifier.height(Spacing.xl))

            AppearanceSectionLabel("Colors")
            AppearanceCard {
                AppearanceSwitchRow(
                    title = "Dynamic colors",
                    subtitle = if (supportsDynamicColor) {
                        "Follow your wallpaper palette"
                    } else {
                        "Requires Android 12 or newer"
                    },
                    checked = supportsDynamicColor && config.dynamicColor,
                    enabled = supportsDynamicColor,
                    onCheckedChange = vm::setDynamicColor,
                )
            }

            Spacer(Modifier.height(Spacing.huge))
        }
    }
}

private fun strengthLabel(value: Float): String {
    val name = when {
        value < 0.4f -> "Clear"
        value < 0.62f -> "Balanced"
        value < 0.8f -> "Soft"
        else -> "Strong"
    }
    return "$name · ${(value * 100).roundToInt()}%"
}

@Composable
private fun AppearanceSectionLabel(text: String) {
    Text(
        text.uppercase(),
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(horizontal = Spacing.lg, vertical = Spacing.xs),
    )
}

@Composable
private fun AppearanceCard(content: @Composable () -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = Spacing.lg)
            .clip(RoundedCornerShape(24.dp))
            .background(MaterialTheme.colorScheme.surfaceContainer),
    ) {
        content()
    }
}

@Composable
private fun AppearanceDivider() {
    HorizontalDivider(
        modifier = Modifier.padding(start = Spacing.md),
        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f),
    )
}

@Composable
private fun AppearanceSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    enabled: Boolean = true,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .alpha(if (enabled) 1f else 0.5f)
            .padding(horizontal = Spacing.md, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.md),
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                title,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            enabled = enabled,
        )
    }
}

@Composable
private fun AppearanceChoiceBlock(
    title: String,
    subtitle: String,
    options: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
) {
    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = Spacing.md, vertical = 12.dp)
    ) {
        Text(
            title,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Text(
            subtitle,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(Spacing.sm))
        SingleSelectSegmentedRow(
            options = options,
            selectedIndex = selectedIndex.coerceAtLeast(0),
            onSelect = onSelect,
        )
    }
}
