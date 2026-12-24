package com.ftpflix.blur

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLUtils
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import android.view.Surface
import android.view.SurfaceView
import android.view.TextureView
import android.view.View
import androidx.media3.common.Player
import java.lang.reflect.Proxy
import kotlin.math.max
import kotlin.math.min

/** Everything the renderer needs to pull a frame from a source; called on the GL thread only. */
interface GlThread {
    fun requestRender()
}

interface BlurSource {
    fun prepare(glThread: GlThread)
    fun update(): Boolean
    val textureId: Int
    val isExternalOes: Boolean
    val width: Int
    val height: Int
    val texMatrix: FloatArray?
    fun release()
}

class BitmapSource(bitmap: Bitmap? = null) : BlurSource {
    private var bitmap: Bitmap? = bitmap
    private var tex = 0
    private var texW = 0
    private var texH = 0
    private var dirty = true

    override val isExternalOes = false
    override val textureId: Int get() = tex
    override val texMatrix: FloatArray? = null
    override var width = 0
        private set
    override var height = 0
        private set

    override fun prepare(glThread: GlThread) {
        tex = createTexture2D()
        dirty = true
    }

    override fun update(): Boolean {
        if (!dirty) return false
        val bmp = bitmap ?: return false
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex)
        if (bmp.width != texW || bmp.height != texH) {
            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0)
            texW = bmp.width
            texH = bmp.height
        } else {
            GLUtils.texSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, bmp)
        }
        width = bmp.width
        height = bmp.height
        dirty = false
        return true
    }

    fun setBitmap(value: Bitmap?) {
        bitmap = value
        dirty = true
    }

    override fun release() {
        if (tex != 0) GLES20.glDeleteTextures(1, intArrayOf(tex), 0)
        tex = 0
    }
}

/** Typed mirror of android.view.SurfaceTexture; keeps OES plumbing out of VideoSource. */
internal class SurfaceTextureHandle private constructor(private val impl: Any) {

    private val updateTexImage = impl.javaClass.getMethod("updateTexImage")
    private val getTransformMatrix = impl.javaClass.getMethod("getTransformMatrix", FloatArray::class.java)
    private val setListener = impl.javaClass.methods.first { it.name == "setOnFrameAvailableListener" }
    private val releaseMethod = impl.javaClass.getMethod("release")

    fun updateTexImage() {
        updateTexImage.invoke(impl)
    }

    fun getTransformMatrix(matrix: FloatArray) {
        getTransformMatrix.invoke(impl, matrix)
    }

    fun setOnFrameAvailableListener(listener: Any) {
        setListener.invoke(impl, listener)
    }

    fun release() {
        releaseMethod.invoke(impl)
    }

    fun toSurface(): Surface {
        val surfaceClass = Class.forName("android.view.Surface")
        return surfaceClass.getConstructor(impl.javaClass).newInstance(impl) as Surface
    }

    companion object {
        val LISTENER_TYPE: Class<*> = Class.forName("android.view.SurfaceTexture\$OnFrameAvailableListener")

        fun create(textureId: Int): SurfaceTextureHandle {
            val cls = Class.forName("android.view.SurfaceTexture")
            return SurfaceTextureHandle(cls.getConstructor(Int::class.javaPrimitiveType).newInstance(textureId))
        }
    }
}

/** Wraps a Media3 player's video output as an external OES texture for the first downsample pass. */
class VideoSource(
    private val player: Player,
) : BlurSource {
    private var tex = 0
    private var textureHandle: SurfaceTextureHandle? = null
    private var surface: Surface? = null
    private var glThread: GlThread? = null
    @Volatile
    private var framePending = false
    private val transform = FloatArray(16)
    private val listenerProxy: Any = Proxy.newProxyInstance(
        SurfaceTextureHandle.LISTENER_TYPE.classLoader,
        arrayOf(SurfaceTextureHandle.LISTENER_TYPE),
    ) { _, method, _ ->
        if (method.name == "onFrameAvailable") {
            framePending = true
            glThread?.requestRender()
        }
        null
    }

    override val isExternalOes = true
    override val textureId: Int get() = tex
    override var width = 0
        private set
    override var height = 0
        private set
    override val texMatrix: FloatArray get() = transform

    override fun prepare(glThread: GlThread) {
        this.glThread = glThread
        tex = createExternalTexture()
        val handle = SurfaceTextureHandle.create(tex)
        textureHandle = handle
        handle.setOnFrameAvailableListener(listenerProxy)
        surface = handle.toSurface()
        player.setVideoSurface(surface)
        val size = player.videoSize
        width = size.width
        height = size.height
    }

    override fun update(): Boolean {
        val size = player.videoSize
        if (size.width > 0 && size.height > 0) {
            width = size.width
            height = size.height
        }
        if (!framePending) return false
        framePending = false
        val handle = textureHandle ?: return false
        handle.updateTexImage()
        handle.getTransformMatrix(transform)
        return true
    }

    override fun release() {
        player.setVideoSurface(null)
        surface?.release()
        surface = null
        textureHandle?.release()
        textureHandle = null
        glThread = null
        if (tex != 0) GLES20.glDeleteTextures(1, intArrayOf(tex), 0)
        tex = 0
    }
}

/** Small downscaled frame handed to the blur stream; call [release] when consumed. */
class CapturedFrame(val bitmap: Bitmap, private val onRelease: () -> Unit) {
    private var released = false

    fun release() {
        if (!released) {
            released = true
            onRelease()
        }
    }
}

/**
 * Vsync-friendly frame source for the player. Reuses the PixelCopy target and a small
 * pool of downscaled bitmaps so a 60 fps stream does not allocate per frame.
 * Call again only after the previous [onResult] fires.
 */
class SurfaceBlurCapturer(private val maxEdge: Int = 480) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val worker = android.os.HandlerThread("BlurCapture").apply { start() }
    private val workerHandler = Handler(worker.looper)
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
    private val outPool = ArrayDeque<Bitmap>()
    private val destPool = ArrayDeque<Bitmap>()
    private var destTotal = 0

    fun capture(view: View, onResult: (CapturedFrame?) -> Unit) {
        when (view) {
            is SurfaceView -> {
                val surface = view.holder.surface
                val w = view.width
                val h = view.height
                if (w <= 0 || h <= 0 || surface == null || !surface.isValid) {
                    onResult(null)
                    return
                }
                val dest = acquireDest(w, h) ?: run {
                    onResult(null)
                    return
                }
                try {
                    PixelCopy.request(surface, dest, { result ->
                        val scaled = if (result == PixelCopy.SUCCESS) scaleInto(dest, w, h) else null
                        releaseDest(dest)
                        onResult(scaled)
                    }, mainHandler)
                } catch (_: Throwable) {
                    releaseDest(dest)
                    onResult(null)
                }
            }
            is TextureView -> {
                val w = view.width
                val h = view.height
                if (w <= 0 || h <= 0) {
                    onResult(null)
                    return
                }
                val scale = min(1f, maxEdge.toFloat() / max(w, h))
                val ow = max(1, (w * scale).toInt())
                val oh = max(1, (h * scale).toInt())
                workerHandler.post {
                    val frame = runCatching { view.getBitmap(ow, oh) }.getOrNull()
                    mainHandler.post {
                        if (frame == null) {
                            onResult(null)
                            return@post
                        }
                        onResult(CapturedFrame(frame) { })
                    }
                }
            }
            else -> onResult(null)
        }
    }

    private fun acquireDest(w: Int, h: Int): Bitmap? {
        val it = destPool.iterator()
        while (it.hasNext()) {
            val candidate = it.next()
            if (candidate.width == w && candidate.height == h) {
                it.remove()
                return candidate
            }
        }
        if (destTotal >= MAX_IN_FLIGHT) return null
        val created = runCatching { Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888) }.getOrNull()
            ?: return null
        destTotal++
        return created
    }

    private fun releaseDest(bitmap: Bitmap) {
        destPool.addLast(bitmap)
    }

    private fun scaleInto(source: Bitmap, w: Int, h: Int): CapturedFrame? {
        val scale = min(1f, maxEdge.toFloat() / max(w, h))
        val ow = max(1, (w * scale).toInt())
        val oh = max(1, (h * scale).toInt())
        var out: Bitmap? = null
        while (outPool.isNotEmpty()) {
            val candidate = outPool.removeFirst()
            if (candidate.width == ow && candidate.height == oh) {
                out = candidate
                break
            }
        }
        if (out == null) {
            out = runCatching { Bitmap.createBitmap(ow, oh, Bitmap.Config.ARGB_8888) }.getOrNull()
                ?: return null
        }
        val canvas = Canvas(out)
        canvas.drawBitmap(source, null, Rect(0, 0, ow, oh), paint)
        return CapturedFrame(out) { outPool.addLast(out) }
    }

    fun release() {
        destPool.clear()
        outPool.clear()
        destTotal = 0
        worker.quitSafely()
    }

    companion object {
        const val MAX_IN_FLIGHT = 2
    }
}

object BlurSnapshots {
    /** Draws a view into a small bitmap, for one-shot overlay blurs. */
    fun capture(view: View, maxEdge: Int = 480): Bitmap {
        val scale = min(1f, maxEdge.toFloat() / max(view.width, view.height))
        val w = max(1, (view.width * scale).toInt())
        val h = max(1, (view.height * scale).toInt())
        val result = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(result)
        canvas.scale(scale, scale)
        view.draw(canvas)
        return result
    }

    /** Captures hardware content: PixelCopy for SurfaceView, getBitmap for TextureView; falls back to View.draw. */
    fun captureHardwareAsync(view: View, maxEdge: Int = 480, onResult: (Bitmap?) -> Unit) {
        when (view) {
            is TextureView -> {
                val bmp = try {
                    view.bitmap
                } catch (_: Throwable) {
                    null
                }
                if (bmp == null) android.util.Log.w("KawaseBlur", "texture capture returned null")
                onResult(bmp?.let { scaleDown(it, maxEdge) })
            }
            is SurfaceView -> {
                val surface = view.holder.surface
                if (view.width <= 0 || view.height <= 0 || surface == null || !surface.isValid) {
                    android.util.Log.w("KawaseBlur", "surface capture skipped, invalid: w=${view.width} h=${view.height}")
                    onResult(null)
                    return
                }
                val w = view.width
                val h = view.height
                val dest = try {
                    Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                } catch (t: Throwable) {
                    android.util.Log.w("KawaseBlur", "createBitmap failed", t)
                    null
                }
                if (dest == null) {
                    onResult(null)
                    return
                }
                val handler = Handler(Looper.getMainLooper())
                try {
                    PixelCopy.request(surface, dest, { result ->
                        if (result == PixelCopy.SUCCESS) {
                            val scaled = scaleDown(dest, maxEdge)
                            android.util.Log.d("KawaseBlur", "PixelCopy SUCCESS captured ${scaled.width}x${scaled.height}")
                            onResult(scaled)
                        } else {
                            android.util.Log.w("KawaseBlur", "PixelCopy failed result=$result")
                            onResult(null)
                        }
                    }, handler)
                } catch (t: Throwable) {
                    android.util.Log.w("KawaseBlur", "PixelCopy exception", t)
                    onResult(null)
                }
            }
            else -> onResult(capture(view, maxEdge))
        }
    }

    private fun scaleDown(src: Bitmap, maxEdge: Int): Bitmap {
        if (src.width <= maxEdge && src.height <= maxEdge) return src
        val scale = min(1f, maxEdge.toFloat() / max(src.width, src.height))
        val w = max(1, (src.width * scale).toInt())
        val h = max(1, (src.height * scale).toInt())
        return Bitmap.createScaledBitmap(src, w, h, true)
    }
}

internal fun createTexture2D(): Int {
    val ids = IntArray(1)
    GLES20.glGenTextures(1, ids, 0)
    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, ids[0])
    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
    return ids[0]
}

internal fun createExternalTexture(): Int {
    val ids = IntArray(1)
    GLES20.glGenTextures(1, ids, 0)
    GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, ids[0])
    GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
    GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
    GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
    GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
    return ids[0]
}
