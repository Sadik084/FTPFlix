package com.ftpflix.blur

import android.graphics.Bitmap
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.os.Message
import java.util.concurrent.CountDownLatch

/** Supplies the native window (a Surface or SurfaceTexture) and its size to the EGL host. */
internal interface GlSurfaceProvider {
    val nativeWindow: Any?
    val width: Int
    val height: Int
    /** False for offscreen-only engines that never paint to a window (snapshot mode). */
    val wantsWindow: Boolean get() = true
}

/**
 * Minimal EGL 1.4 host driving the renderer on a dedicated GL thread.
 * Renders to a window surface when one is available, and supports offscreen
 * snapshots via a pbuffer for Compose-visible blur images.
 */
internal class EglHost(
    private val provider: GlSurfaceProvider,
    private val renderer: KawaseBlurRenderer,
) : GlThread {

    private var thread: GlThread? = null
    @Volatile
    private var running = false

    private var eglDisplay: EGLDisplay? = null
    private var eglConfig: EGLConfig? = null
    private var eglContext: EGLContext? = null
    private var eglSurface: EGLSurface? = null
    private var eglPbuffer: EGLSurface? = null
    private var currentSurface: EGLSurface? = null
    private var attachedWindow: Any? = null
    private var eglWidth = 0
    private var eglHeight = 0
    private var setBufferSize: java.lang.reflect.Method? = null
    private var pbufferReady = false
    private var rendererReady = false

    private val retry = Runnable { if (running) requestRender() }

    fun start() {
        if (running) return
        running = true
        val t = GlThread()
        thread = t
        t.start()
        try {
            t.ready.await()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    fun stop() {
        val t = thread ?: return
        if (!running) return
        running = false
        thread = null
        t.handler.sendMessage(t.handler.obtainMessage(MSG_DESTROY))
        t.quitSafely()
    }

    override fun requestRender() {
        val t = thread ?: return
        if (running) t.handler.sendEmptyMessage(MSG_DRAW)
    }

    fun post(action: () -> Unit) {
        val t = thread ?: return
        if (running) t.handler.post(action)
    }

    /** Renders the blur offscreen and returns a CPU bitmap on the GL thread. */
    fun snapshot(onResult: (Bitmap?) -> Unit) {
        post {
            if (!ensurePbuffer()) {
                onResult(null)
                return@post
            }
            onResult(renderer.captureFrame())
        }
    }

    /** Uploads [source] and renders one blur snapshot in a single GL-thread turn. */
    fun snapshot(source: Bitmap, onResult: (Bitmap?) -> Unit) {
        post {
            renderer.setBitmapSource(source)
            if (!ensurePbuffer()) {
                onResult(null)
                return@post
            }
            onResult(renderer.captureFrame())
        }
    }

    private fun draw() {
        val window = provider.nativeWindow
        val w = provider.width
        val h = provider.height
        if (window == null || w <= 0 || h <= 0) {
            if (provider.wantsWindow) scheduleRetry()
            return
        }
        if (eglDisplay == null) {
            if (!initEgl(window, w, h)) {
                scheduleRetry()
                return
            }
        } else if (attachedWindow !== window || eglWidth != w || eglHeight != h) {
            teardownWindowSurface()
            if (!createWindowSurface(window, w, h)) {
                scheduleRetry()
                return
            }
        } else if (currentSurface !== eglSurface) {
            val surface = eglSurface ?: return
            val display = eglDisplay ?: return
            if (!EGL14.eglMakeCurrent(display, surface, surface, eglContext)) {
                teardownWindowSurface()
                return
            }
            currentSurface = eglSurface
        }
        // transparent by default so an empty backdrop never paints black over video
        GLES20.glClearColor(0f, 0f, 0f, 0f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        renderer.drawFrame()
        val surface = eglSurface ?: return
        val display = eglDisplay ?: return
        val swapped = try {
            EGL14.eglSwapBuffers(display, surface)
        } catch (_: Throwable) {
            false
        }
        val error = EGL14.eglGetError()
        if (!swapped && error == EGL_BAD_SURFACE) {
            // surface was destroyed underneath us; recreate on the next frame
            teardownWindowSurface()
            return
        }
        if (swapped) BlurDebugState.swaps++
        if (error == EGL_CONTEXT_LOST) {
            android.util.Log.w("KawaseBlur", "EGL context lost")
            renderer.onGlLost()
            teardownAll(resetOnly = true)
        }
    }

    private fun scheduleRetry() {
        val t = thread ?: return
        if (!running) return
        t.handler.removeCallbacks(retry)
        t.handler.postDelayed(retry, 100)
    }

    private fun ensurePbuffer(): Boolean {
        if (pbufferReady) {
            if (currentSurface !== eglPbuffer) {
                val surface = eglPbuffer ?: return false
                val display = eglDisplay ?: return false
                if (EGL14.eglMakeCurrent(display, surface, surface, eglContext)) {
                    currentSurface = surface
                } else {
                    return logFail("eglMakeCurrent(pbuffer rebind)")
                }
            }
            return true
        }
        if (eglDisplay == null) {
            val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            if (display == EGL14.EGL_NO_DISPLAY) return logFail("eglGetDisplay(pbuffer)")
            val version = IntArray(2)
            if (!EGL14.eglInitialize(display, version, 0, version, 1)) return logFail("eglInitialize(pbuffer)")

            val attrs = intArrayOf(
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                EGL14.EGL_NONE,
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val num = IntArray(1)
            if (!EGL14.eglChooseConfig(display, attrs, 0, configs, 0, 1, num, 0) || num[0] < 1) {
                return logFail("eglChooseConfig(pbuffer)")
            }
            val config = configs[0] ?: return logFail("eglChooseConfig(pbuffer) empty")
            val context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, CONTEXT_ATTRS, 0)
            if (context == EGL14.EGL_NO_CONTEXT) return logFail("eglCreateContext(pbuffer)")

            eglDisplay = display
            eglConfig = config
            eglContext = context
        }

        val surface = eglPbuffer ?: run {
            val attrs = intArrayOf(
                EGL14.EGL_WIDTH, 1,
                EGL14.EGL_HEIGHT, 1,
                EGL14.EGL_NONE,
            )
            val s = EGL14.eglCreatePbufferSurface(eglDisplay, eglConfig, attrs, 0)
            if (s == EGL14.EGL_NO_SURFACE) {
                logFail("eglCreatePbufferSurface")
                return false
            }
            eglPbuffer = s
            s
        }
        if (!EGL14.eglMakeCurrent(eglDisplay, surface, surface, eglContext)) {
            return logFail("eglMakeCurrent(pbuffer)")
        }
        currentSurface = surface
        pbufferReady = true
        if (!rendererReady) {
            renderer.onGlReady(1, 1)
            rendererReady = true
        }
        return true
    }

    private fun initEgl(window: Any, w: Int, h: Int): Boolean {
        val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (display == EGL14.EGL_NO_DISPLAY) return logFail("eglGetDisplay")
        val version = IntArray(2)
        if (!EGL14.eglInitialize(display, version, 0, version, 1)) return logFail("eglInitialize")

        val attrs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_DEPTH_SIZE, 0,
            EGL14.EGL_STENCIL_SIZE, 0,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
            EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val num = IntArray(1)
        if (!EGL14.eglChooseConfig(display, attrs, 0, configs, 0, 1, num, 0) || num[0] < 1) {
            return logFail("eglChooseConfig")
        }
        val config = configs[0] ?: return logFail("eglChooseConfig empty")
        val context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, CONTEXT_ATTRS, 0)
        if (context == EGL14.EGL_NO_CONTEXT) return logFail("eglCreateContext")

        eglDisplay = display
        eglConfig = config
        eglContext = context
        attachedWindow = window
        return createWindowSurface(window, w, h)
    }

    private fun createWindowSurface(window: Any, w: Int, h: Int): Boolean {
        val display = eglDisplay ?: return false
        setDefaultBufferSize(window, w, h)
        val surface = try {
            // SurfaceTexture windows require a non-null attrib list
            EGL14.eglCreateWindowSurface(display, eglConfig, window, WINDOW_ATTRS, 0)
        } catch (t: Throwable) {
            android.util.Log.w("KawaseBlur", "eglCreateWindowSurface threw", t)
            null
        }
        if (surface == null || surface == EGL14.EGL_NO_SURFACE) return logFail("eglCreateWindowSurface")
        if (!EGL14.eglMakeCurrent(display, surface, surface, eglContext)) {
            EGL14.eglDestroySurface(display, surface)
            return logFail("eglMakeCurrent")
        }
        eglSurface = surface
        currentSurface = surface
        attachedWindow = window
        eglWidth = w
        eglHeight = h
        BlurDebugState.eglOk = true
        renderer.onGlReady(w, h)
        rendererReady = true
        return true
    }

    private fun setDefaultBufferSize(window: Any, w: Int, h: Int) {
        val method = setBufferSize ?: run {
            val m = try {
                window.javaClass.getMethod("setDefaultBufferSize", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
            } catch (t: Throwable) {
                null
            }
            setBufferSize = m
            m
        } ?: return
        try {
            method.invoke(window, w, h)
        } catch (_: Throwable) {
            // some SurfaceTexture impls size the buffer from the EGL window surface
        }
    }

    private fun teardownWindowSurface() {
        val display = eglDisplay ?: return
        val surface = eglSurface ?: return
        try {
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            EGL14.eglDestroySurface(display, surface)
        } catch (t: Throwable) {
            android.util.Log.w("KawaseBlur", "surface teardown failed", t)
        }
        if (currentSurface === eglSurface) currentSurface = null
        eglSurface = null
        attachedWindow = null
        eglWidth = 0
        eglHeight = 0
        BlurDebugState.eglOk = false
    }

    private fun teardownAll(resetOnly: Boolean) {
        if (!resetOnly) renderer.onGlDestroyed()
        rendererReady = false
        teardownWindowSurface()
        currentSurface = null
        val display = eglDisplay ?: run {
            eglContext = null
            eglConfig = null
            eglPbuffer = null
            pbufferReady = false
            return
        }
        val pbuffer = eglPbuffer
        if (pbuffer != null && pbuffer != EGL14.EGL_NO_SURFACE) {
            try {
                EGL14.eglDestroySurface(display, pbuffer)
            } catch (t: Throwable) {
                android.util.Log.w("KawaseBlur", "pbuffer teardown failed", t)
            }
        }
        val context = eglContext
        if (context != null && context != EGL14.EGL_NO_CONTEXT) {
            try {
                EGL14.eglDestroyContext(display, context)
            } catch (t: Throwable) {
                android.util.Log.w("KawaseBlur", "context teardown failed", t)
            }
        }
        try {
            EGL14.eglTerminate(display)
        } catch (t: Throwable) {
            android.util.Log.w("KawaseBlur", "display teardown failed", t)
        }
        eglDisplay = null
        eglContext = null
        eglConfig = null
        eglPbuffer = null
        pbufferReady = false
        BlurDebugState.eglOk = false
    }

    private fun logFail(op: String): Boolean {
        android.util.Log.w("KawaseBlur", "$op failed: ${EGL14.eglGetError()}")
        teardownAll(resetOnly = false)
        return false
    }

    private inner class GlThread : HandlerThread("KawaseBlurEGL") {
        val ready = CountDownLatch(1)
        lateinit var handler: Handler
            private set

        override fun onLooperPrepared() {
            super.onLooperPrepared()
            handler = object : Handler(looper) {
                override fun handleMessage(msg: Message) {
                    when (msg.what) {
                        MSG_DRAW -> draw()
                        MSG_DESTROY -> teardownAll(resetOnly = false)
                        else -> (msg.obj as Runnable).run()
                    }
                }
            }
            ready.countDown()
        }
    }

    private companion object {
        const val MSG_DRAW = 1
        const val MSG_DESTROY = 2
        const val EGL_CONTEXT_LOST = 0x300E
        const val EGL_BAD_SURFACE = 0x3005
        val CONTEXT_ATTRS = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
        val WINDOW_ATTRS = intArrayOf(EGL14.EGL_NONE)
    }
}
