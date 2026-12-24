package com.ftpflix.ui.components

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.os.Build
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.dp
import com.ftpflix.blur.BlurEngineConfig
import com.ftpflix.core.config.BlurQuality
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

data class BottomNavItem(val icon: ImageVector, val label: String)

/** Shared blur tuning for frosted glass surfaces in the app chrome. */
fun glassBlurConfig(strength: Float, quality: BlurQuality, tintColor: Int = 0x12FFFFFF): BlurEngineConfig =
    BlurEngineConfig(
        strength = strength,
        quality = quality.toEngineQuality(),
        saturation = 1.18f,
        brightness = 0.98f,
        tintColor = tintColor,
    )

/**
 * Blurs the current top-level content layer in near real time, for the
 * floating navigation island. Falls back to tint-only before API 29.
 */
@Composable
fun rememberLiveContentBackdrop(
    layer: GraphicsLayer,
    enabled: Boolean,
    config: BlurEngineConfig,
): BlurBackdrop? {
    var frame by remember { mutableStateOf<BlurSourceFrame?>(null) }
    LaunchedEffect(enabled, layer) {
        if (!enabled || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            frame = null
            return@LaunchedEffect
        }
        while (isActive) {
            val image = runCatching { layer.toImageBitmap() }.getOrNull()
            if (image != null && image.width > 0 && image.height > 0) {
                val source = image.asAndroidBitmap()
                // Layer readback is a hardware bitmap; convert to software before scaling.
                val software = runCatching {
                    source.copy(Bitmap.Config.ARGB_8888, false)
                }.getOrNull()
                if (software != null) {
                    val scale = min(1f, 180f / max(software.width, software.height))
                    val w = max(1, (software.width * scale).toInt())
                    val h = max(1, (software.height * scale).toInt())
                    val small = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                    Canvas(small).drawBitmap(
                        software,
                        null,
                        Rect(0, 0, w, h),
                        Paint(Paint.FILTER_BITMAP_FLAG),
                    )
                    software.recycle()
                    frame = BlurSourceFrame(
                        bitmap = small,
                        left = 0f,
                        top = 0f,
                        width = image.width.toFloat(),
                        height = image.height.toFloat(),
                    )
                }
            }
            delay(180)
        }
    }
    return rememberBlurredBackdrop(frame = frame, config = config, enabled = enabled)
}

/** Floating capsule navigation bar with a moving liquid-glass highlight and long-press drag. */
@Composable
fun IslandNavBar(
    items: List<BottomNavItem>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    backdrop: BlurBackdrop?,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    val haptic = LocalHapticFeedback.current
    val slot = 56.dp
    val slotPx = with(density) { slot.toPx() }
    val maxIndex = (items.size - 1).coerceAtLeast(0)
    var dragging by remember { mutableStateOf(false) }
    var dragX by remember { mutableFloatStateOf(0f) }

    val previewIndex = if (dragging) {
        (dragX / slotPx).roundToInt().coerceIn(0, maxIndex)
    } else {
        selectedIndex.coerceIn(0, maxIndex)
    }
    val dragDp = with(density) { dragX.toDp() }
    val highlightX by animateDpAsState(
        targetValue = if (dragging) dragDp else slot * selectedIndex.coerceIn(0, maxIndex),
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioNoBouncy,
            stiffness = Spring.StiffnessMediumLow,
        ),
        label = "islandHighlight",
    )

    Box(
        modifier = modifier
            .navigationBarsPadding()
            .padding(bottom = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        GlassBox(
            backdrop = backdrop,
            shape = RoundedCornerShape(50),
            tint = Color.Black.copy(alpha = 0.32f),
            modifier = Modifier
                .height(60.dp)
                .border(1.dp, Color.White.copy(alpha = 0.18f), RoundedCornerShape(50)),
        ) {
            Box(
                Modifier
                    .padding(6.dp)
                    .width(slot * items.size)
                    .height(48.dp)
                    .pointerInput(items.size) {
                        detectDragGesturesAfterLongPress(
                            onDragStart = { offset ->
                                dragging = true
                                dragX = offset.x.coerceIn(0f, slotPx * maxIndex)
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            },
                            onDrag = { change, dragAmount ->
                                change.consume()
                                val previous = previewIndex
                                dragX = (dragX + dragAmount.x).coerceIn(0f, slotPx * maxIndex)
                                val next = (dragX / slotPx).roundToInt().coerceIn(0, maxIndex)
                                if (next != previous) {
                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                }
                            },
                            onDragEnd = {
                                val index = (dragX / slotPx).roundToInt().coerceIn(0, maxIndex)
                                dragging = false
                                onSelect(index)
                            },
                            onDragCancel = { dragging = false },
                        )
                    }
            ) {
                // Moving liquid-glass highlight; the blur sits under the whole island.
                Box(
                    Modifier
                        .align(Alignment.CenterStart)
                        .offset(x = highlightX)
                        .size(width = slot, height = 48.dp)
                        .clip(RoundedCornerShape(50))
                        .background(Color.White.copy(alpha = if (dragging) 0.24f else 0.16f))
                        .border(
                            1.dp,
                            Color.White.copy(alpha = if (dragging) 0.38f else 0.24f),
                            RoundedCornerShape(50),
                        )
                )
                Row(Modifier.fillMaxSize()) {
                    items.forEachIndexed { index, item ->
                        val selected = index == previewIndex
                        Box(
                            Modifier
                                .size(width = slot, height = 48.dp)
                                .clip(RoundedCornerShape(50))
                                .clickable(
                                    interactionSource = remember(item) { MutableInteractionSource() },
                                    indication = null,
                                ) { onSelect(index) },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = item.icon,
                                contentDescription = item.label,
                                tint = if (selected) {
                                    Color.White
                                } else {
                                    Color.White.copy(alpha = 0.62f)
                                },
                                modifier = Modifier.size(if (selected) 24.dp else 22.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

/** The previous bottom navigation style: standard Material bar with icon + label. */
@Composable
fun ClassicBottomNav(
    items: List<BottomNavItem>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    NavigationBar(
        modifier = modifier,
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        tonalElevation = 0.dp,
    ) {
        items.forEachIndexed { index, item ->
            NavigationBarItem(
                selected = index == selectedIndex,
                onClick = { onSelect(index) },
                icon = { Icon(item.icon, contentDescription = item.label) },
                label = { Text(item.label) },
            )
        }
    }
}
