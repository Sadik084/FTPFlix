package com.ftpflix.ui.components

import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import com.ftpflix.blur.BlurEngineConfig
import com.ftpflix.blur.KawaseBlurView
import com.ftpflix.blur.Quality
import com.ftpflix.core.config.BlurQuality
import kotlin.math.roundToInt

/** Captured frame plus where it sits on screen, in Compose root pixels. */
data class BlurSourceFrame(
    val bitmap: Bitmap,
    val left: Float,
    val top: Float,
    val width: Float,
    val height: Float,
)

/** GPU-blurred frame positioned in Compose root pixels; glass elements sample their own slice. */
data class BlurBackdrop(
    val image: ImageBitmap,
    val left: Float,
    val top: Float,
    val width: Float,
    val height: Float,
)

fun BlurQuality.toEngineQuality(): Quality = when (this) {
    BlurQuality.AUTO -> Quality.AUTO
    BlurQuality.LOW -> Quality.LOW
    BlurQuality.MEDIUM -> Quality.MEDIUM
    BlurQuality.HIGH -> Quality.HIGH
}

/** Runs the GPU blur engine once per captured frame and returns a positioned backdrop. */
@Composable
fun rememberBlurredBackdrop(
    frame: BlurSourceFrame?,
    config: BlurEngineConfig,
    enabled: Boolean = true,
): BlurBackdrop? {
    val context = LocalContext.current
    val engine = remember {
        KawaseBlurView(context).apply {
            applyConfig(config)
            startEngine()
        }
    }
    DisposableEffect(Unit) {
        onDispose { engine.release() }
    }
    LaunchedEffect(config) {
        engine.applyConfig(config)
    }
    var backdrop by remember { mutableStateOf<BlurBackdrop?>(null) }
    LaunchedEffect(frame, enabled) {
        if (!enabled) return@LaunchedEffect
        val source = frame ?: return@LaunchedEffect
        engine.setSource(source.bitmap)
        engine.snapshot { blurred ->
            val image = blurred?.asImageBitmap() ?: return@snapshot
            Handler(Looper.getMainLooper()).post {
                backdrop = BlurBackdrop(
                    image = image,
                    left = source.left,
                    top = source.top,
                    width = source.width,
                    height = source.height,
                )
            }
        }
    }
    return if (enabled) backdrop else null
}

/** Frosted glass container: clips the GPU-blurred frame to [shape], then lays [tint] over it. */
@Composable
fun GlassBox(
    backdrop: BlurBackdrop?,
    modifier: Modifier = Modifier,
    shape: Shape = RectangleShape,
    tint: Color = Color.Black.copy(alpha = 0.35f),
    onClick: (() -> Unit)? = null,
    content: @Composable BoxScope.() -> Unit = {},
) {
    var origin by remember { mutableStateOf(Offset.Zero) }
    val interaction = remember { MutableInteractionSource() }
    Box(
        modifier = modifier
            .clip(shape)
            .then(
                if (onClick != null) {
                    // No ripple: a bounded ripple ignores the shape clip and shows as a square.
                    Modifier.clickable(
                        interactionSource = interaction,
                        indication = null,
                        onClick = onClick,
                    )
                } else {
                    Modifier
                }
            )
            .onGloballyPositioned { origin = it.positionInRoot() }
            .drawBehind {
                val b = backdrop
                if (b != null) {
                    drawImage(
                        image = b.image,
                        srcOffset = IntOffset.Zero,
                        srcSize = IntSize(b.image.width, b.image.height),
                        dstOffset = IntOffset(
                            (b.left - origin.x).roundToInt(),
                            (b.top - origin.y).roundToInt(),
                        ),
                        dstSize = IntSize(b.width.roundToInt(), b.height.roundToInt()),
                        filterQuality = FilterQuality.Low,
                    )
                }
                drawRect(tint)
            },
        content = content,
    )
}
