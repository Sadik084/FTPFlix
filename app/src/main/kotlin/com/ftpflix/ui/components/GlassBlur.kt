package com.ftpflix.ui.components

import android.content.Context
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
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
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
import androidx.compose.ui.graphics.RenderEffect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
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
    val onConsumed: (() -> Unit)? = null,
)

/** GPU-blurred frame positioned in Compose root pixels; glass elements sample their own slice. */
data class BlurBackdrop(
    val image: ImageBitmap,
    val left: Float,
    val top: Float,
    val width: Float,
    val height: Float,
)

/** Draw-phase readable backdrop holder so 60 fps updates do not recompose callers. */
@Stable
class BlurBackdropState {
    var value by mutableStateOf<BlurBackdrop?>(null)
}

/**
 * Backdrop drawn directly from a [GraphicsLayer] with a platform RenderEffect blur.
 * [frame] ticks each display frame so glass elements redraw without CPU readback.
 */
@Stable
class LayerBlurBackdrop(
    val layer: GraphicsLayer,
) {
    var left: Float = 0f
    var top: Float = 0f
    var width: Float = 0f
    var height: Float = 0f
    var frame by mutableLongStateOf(0L)
    var effect by mutableStateOf<RenderEffect?>(null)
}

fun BlurQuality.toEngineQuality(): Quality = when (this) {
    BlurQuality.AUTO -> Quality.AUTO
    BlurQuality.LOW -> Quality.LOW
    BlurQuality.MEDIUM -> Quality.MEDIUM
    BlurQuality.HIGH -> Quality.HIGH
}

/**
 * Owns one offscreen GPU blur engine. Callers feed frames at vsync with [submit];
 * the newest pending frame replaces older waiting ones so the queue stays short.
 */
@Stable
class BlurBackdropController(context: Context) {
    val state = BlurBackdropState()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val engine = KawaseBlurView(context).apply { startEngine() }
    @Volatile
    private var busy = false
    private var enabled = true
    private var released = false
    private var activeFrame: BlurSourceFrame? = null
    private var pendingFrame: BlurSourceFrame? = null

    val isBusy: Boolean get() = busy

    fun applyConfig(config: BlurEngineConfig) {
        engine.applyConfig(config)
    }

    fun setEnabled(value: Boolean) {
        enabled = value
        if (!value) {
            state.value = null
            pendingFrame?.onConsumed?.invoke()
            pendingFrame = null
        }
    }

    /**
     * Hands the newest frame to the engine. If a snapshot is in flight the frame waits
     * in a single latest-wins slot, so the engine stream stays continuous at display rate.
     */
    fun submit(frame: BlurSourceFrame) {
        if (!enabled || released) {
            frame.onConsumed?.invoke()
            return
        }
        if (busy) {
            pendingFrame?.onConsumed?.invoke()
            pendingFrame = frame
            return
        }
        start(frame)
    }

    private fun start(frame: BlurSourceFrame) {
        busy = true
        activeFrame = frame
        engine.snapshot(frame.bitmap) { blurred ->
            mainHandler.post {
                val finished = activeFrame
                activeFrame = null
                if (!released && enabled && blurred != null) {
                    state.value = BlurBackdrop(
                        image = blurred.asImageBitmap(),
                        left = frame.left,
                        top = frame.top,
                        width = frame.width,
                        height = frame.height,
                    )
                }
                busy = false
                finished?.onConsumed?.invoke()
                val next = pendingFrame
                pendingFrame = null
                if (next != null) {
                    if (released || !enabled) next.onConsumed?.invoke() else start(next)
                }
            }
        }
    }

    fun release() {
        released = true
        pendingFrame?.onConsumed?.invoke()
        pendingFrame = null
        engine.release()
    }
}

@Composable
fun rememberBlurBackdropController(
    config: BlurEngineConfig,
    enabled: Boolean,
): BlurBackdropController {
    val context = LocalContext.current
    val controller = remember { BlurBackdropController(context) }
    LaunchedEffect(config) {
        controller.applyConfig(config)
    }
    LaunchedEffect(enabled) {
        controller.setEnabled(enabled)
    }
    DisposableEffect(Unit) {
        onDispose { controller.release() }
    }
    return controller
}

/** Frosted glass container: clips the GPU-blurred frame to [shape], then lays [tint] over it. */
@Composable
fun GlassBox(
    backdrop: BlurBackdropState?,
    modifier: Modifier = Modifier,
    shape: Shape = RectangleShape,
    tint: Color = Color.Black.copy(alpha = 0.35f),
    onClick: (() -> Unit)? = null,
    layerBackdrop: LayerBlurBackdrop? = null,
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
            .onGloballyPositioned { origin = it.positionInRoot() },
    ) {
        if (layerBackdrop != null) {
            // A Compose graphicsLayer applies the blur effect to the drawn snapshot layer.
            Box(
                Modifier
                    .matchParentSize()
                    .graphicsLayer { renderEffect = layerBackdrop.effect }
                    .drawBehind {
                        layerBackdrop.frame
                        val lb = layerBackdrop
                        val layerW = lb.layer.size.width
                        val layerH = lb.layer.size.height
                        if (layerW > 0 && layerH > 0 && lb.width > 0f && lb.height > 0f) {
                            withTransform({
                                translate(-origin.x + lb.left, -origin.y + lb.top)
                                scale(
                                    scaleX = lb.width / layerW,
                                    scaleY = lb.height / layerH,
                                    pivot = Offset.Zero,
                                )
                            }) {
                                drawLayer(lb.layer)
                            }
                        }
                    }
            )
            Box(
                Modifier
                    .matchParentSize()
                    .drawBehind { drawRect(tint) }
            )
        } else {
            Box(
                Modifier
                    .matchParentSize()
                    .drawBehind {
                        val b = backdrop?.value
                        if (b != null && b.width > 0f && b.height > 0f && b.image.width > 0) {
                            // Draw only the slice behind this element instead of clipping a full-screen quad.
                            val imgW = b.image.width.toFloat()
                            val imgH = b.image.height.toFloat()
                            val scaleX = imgW / b.width
                            val scaleY = imgH / b.height
                            val relLeft = (origin.x - b.left) * scaleX
                            val relTop = (origin.y - b.top) * scaleY
                            val relRight = relLeft + size.width * scaleX
                            val relBottom = relTop + size.height * scaleY
                            val cl = relLeft.coerceIn(0f, imgW)
                            val ct = relTop.coerceIn(0f, imgH)
                            val cr = relRight.coerceIn(0f, imgW)
                            val cb = relBottom.coerceIn(0f, imgH)
                            val srcW = (cr - cl).roundToInt()
                            val srcH = (cb - ct).roundToInt()
                            if (srcW > 0 && srcH > 0) {
                                val dstLeft = ((cl - relLeft) / scaleX).roundToInt()
                                val dstTop = ((ct - relTop) / scaleY).roundToInt()
                                val dstW = (srcW / scaleX).roundToInt().coerceAtLeast(1)
                                val dstH = (srcH / scaleY).roundToInt().coerceAtLeast(1)
                                drawImage(
                                    image = b.image,
                                    srcOffset = IntOffset(cl.roundToInt(), ct.roundToInt()),
                                    srcSize = IntSize(srcW, srcH),
                                    dstOffset = IntOffset(dstLeft, dstTop),
                                    dstSize = IntSize(dstW, dstH),
                                    filterQuality = FilterQuality.Low,
                                )
                            }
                        }
                        drawRect(tint)
                    }
            )
        }
        content()
    }
}
