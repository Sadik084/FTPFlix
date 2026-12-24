package com.ftpflix.blur

import android.content.Context
import android.graphics.Bitmap
import android.util.AttributeSet
import android.widget.FrameLayout
import kotlin.collections.ArrayDeque

/**
 * Offscreen GPU blur engine backed by a dual Kawase chain on its own EGL thread.
 * Setters are thread-safe; they dispatch to the GL thread via the EGL host.
 */
class KawaseBlurView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : FrameLayout(context, attrs) {

    private val renderer = KawaseBlurRenderer(context)
    private val host = EglHost(
        object : GlSurfaceProvider {
            override val nativeWindow: Any? = null
            override val width: Int = 0
            override val height: Int = 0
            override val wantsWindow: Boolean = false
        },
        renderer,
    )
    private val pending = ArrayDeque<() -> Unit>()
    private var started = false

    init {
        renderer.attachGlThread(host)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        startEngine()
    }

    override fun onDetachedFromWindow() {
        stopEngine()
        super.onDetachedFromWindow()
    }

    fun startEngine() {
        if (started) return
        started = true
        host.start()
        host.requestRender()
        while (pending.isNotEmpty()) host.post(pending.removeFirst())
    }

    fun stopEngine() {
        if (!started) return
        started = false
        host.stop()
    }

    private fun runOnGl(action: () -> Unit) {
        if (started) host.post(action) else pending.addLast(action)
    }

    fun setSource(source: BlurSource) {
        runOnGl { renderer.setSource(source) }
        host.requestRender()
    }

    fun setSource(bitmap: Bitmap) {
        runOnGl { renderer.setBitmapSource(bitmap) }
        host.requestRender()
    }

    fun setStrength(strength: Float) {
        runOnGl { renderer.setStrength(strength) }
        host.requestRender()
    }

    fun applyConfig(config: BlurEngineConfig) {
        runOnGl { renderer.applyConfig(config) }
        host.requestRender()
    }

    fun release() {
        if (started) {
            host.post { renderer.release() }
            stopEngine()
        }
    }

    fun snapshot(onResult: (Bitmap?) -> Unit) {
        host.snapshot(onResult)
    }

    /** Uploads [source] and takes one blurred snapshot in a single GL-thread turn. */
    fun snapshot(source: Bitmap, onResult: (Bitmap?) -> Unit) {
        host.snapshot(source, onResult)
    }
}
