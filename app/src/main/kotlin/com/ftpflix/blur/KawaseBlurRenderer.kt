package com.ftpflix.blur

import android.content.Context
import android.graphics.Bitmap
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.SystemClock
import com.ftpflix.BuildConfig
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

class KawaseBlurRenderer(
    private val context: Context,
) {
    private var glThread: GlThread? = null
    private var source: BlurSource? = null
    private var strength = 0.7f
    private var offset = 1f
    private var quality = Quality.AUTO
    private var resolved = ResolvedQuality.LOW
    private var config = BlurEngineConfig()
    private var glReady = false

    private var programDown: Program? = null
    private var programDownOes: Program? = null
    private var programUp: Program? = null
    private var programComposite: Program? = null
    private var vbo = 0
    private var quad: FloatBuffer? = null

    private var surfaceW = 0
    private var surfaceH = 0
    private var workW = 0
    private var workH = 0
    private var levels = 0
    private var fbos = IntArray(0)
    private var texs = IntArray(0)
    private var levelW = IntArray(0)
    private var levelH = IntArray(0)
    private var compositeFbo = 0
    private var compositeTex = 0

    // Reused snapshot buffers: three output bitmaps form a ring so Compose can keep
    // drawing the previous frame while the GL thread fills the next one.
    private val outputBitmaps = arrayOfNulls<Bitmap>(3)
    private var outputW = 0
    private var outputH = 0
    private var outputCursor = 0
    private var readBuffer: ByteBuffer? = null
    private var readBufferBytes = 0
    private var fpsFrames = 0
    private var fpsWindowStart = 0L
    private var frameMsSum = 0f

    private val identity = floatArrayOf(
        1f, 0f, 0f, 0f,
        0f, 1f, 0f, 0f,
        0f, 0f, 1f, 0f,
        0f, 0f, 0f, 1f,
    )
    // bitmaps upload top-down; GL samples bottom-up, so flip V only in pass 0
    private val flipY = floatArrayOf(
        1f, 0f, 0f, 0f,
        0f, -1f, 0f, 0f,
        0f, 0f, 1f, 0f,
        0f, 1f, 0f, 1f,
    )

    fun attachGlThread(glThread: GlThread) {
        this.glThread = glThread
    }

    fun onGlReady(width: Int, height: Int) {
        if (!glReady) {
            resolved = ResolvedQuality.resolve(context, quality)
            programDown = Program.create(BLUR_VERTEX_SHADER, DOWN_FRAGMENT_SHADER)
            programDownOes = Program.create(BLUR_VERTEX_SHADER, DOWN_FRAGMENT_SHADER_OES)
            programUp = Program.create(BLUR_VERTEX_SHADER, UP_FRAGMENT_SHADER)
            programComposite = Program.create(BLUR_VERTEX_SHADER, COMPOSITE_FRAGMENT_SHADER)
            vbo = createVbo()
            source?.prepare(glThread ?: return)
            glReady = true
        }
        surfaceW = width
        surfaceH = height
        workW = 0
        workH = 0
        ensureChain()
        checkGlError("onGlReady")
    }

    fun drawFrame() {
        if (!glReady) return
        source?.update()
        BlurDebugState.levels = levels
        BlurDebugState.workW = workW
        BlurDebugState.workH = workH
        BlurDebugState.srcW = source?.width ?: 0
        BlurDebugState.srcH = source?.height ?: 0
        if (levels == 0 || workW == 0) return
        drawChain()
        checkGlError("drawFrame")
    }

    fun onGlLost() {
        glReady = false
        programDown = null
        programDownOes = null
        programUp = null
        programComposite = null
        vbo = 0
        quad = null
        resetChain()
    }

    fun onGlDestroyed() {
        if (!glReady) return
        deleteGlIds()
        resetChain()
        glReady = false
    }

    private fun drawChain() {
        runBlurPasses()
        drawComposite(texs[0], 0, surfaceW, surfaceH)
    }

    private fun runBlurPasses() {
        val src = source ?: return
        GLES20.glDisable(GLES20.GL_BLEND)
        GLES20.glDisable(GLES20.GL_DEPTH_TEST)

        val down = if (src.isExternalOes) programDownOes else programDown
        drawPass(
            program = down,
            dstFbo = fbos[0],
            tex = src.textureId,
            texMatrix = src.texMatrix ?: flipY,
            sampleW = src.width,
            sampleH = src.height,
            dstW = levelW[0],
            dstH = levelH[0],
            oes = src.isExternalOes,
        )

        var i = 1
        while (i < levels) {
            drawPass(
                program = programDown,
                dstFbo = fbos[i],
                tex = texs[i - 1],
                texMatrix = identity,
                sampleW = levelW[i - 1],
                sampleH = levelH[i - 1],
                dstW = levelW[i],
                dstH = levelH[i],
            )
            i++
        }

        i = levels - 1
        while (i >= 1) {
            drawPass(
                program = programUp,
                dstFbo = fbos[i - 1],
                tex = texs[i],
                texMatrix = identity,
                sampleW = levelW[i],
                sampleH = levelH[i],
                dstW = levelW[i - 1],
                dstH = levelH[i - 1],
            )
            i--
        }
    }

    /** Blurs the current source offscreen and returns a CPU bitmap of level 0. */
    fun captureFrame(): Bitmap? {
        val startNs = System.nanoTime()
        val src = source ?: return null
        src.update()
        if (src.width <= 0 || src.height <= 0) return null
        val maxEdge = resolved.maxEdge
        val scale = min(1f, maxEdge.toFloat() / max(src.width, src.height))
        val w = max(2, (src.width * scale).toInt() and -2)
        val h = max(2, (src.height * scale).toInt() and -2)
        val requested = min(kernelLevels(strength), resolved.maxLevels)
        if (workW != w || workH != h || levels != requested) buildChain(w, h, requested)
        if (levels == 0) return null

        BlurDebugState.levels = levels
        BlurDebugState.workW = workW
        BlurDebugState.workH = workH
        BlurDebugState.srcW = src.width
        BlurDebugState.srcH = src.height
        runBlurPasses()

        // flipY here: glReadPixels returns rows bottom-up, so flip during composite
        // to keep the captured bitmap upright.
        drawComposite(texs[0], compositeFbo, w, h, flipY)

        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, compositeFbo)
        val needed = w * h * 4
        var buf = readBuffer
        if (buf == null || readBufferBytes != needed) {
            buf = ByteBuffer.allocateDirect(needed).order(ByteOrder.nativeOrder())
            readBuffer = buf
            readBufferBytes = needed
        }
        buf.clear()
        GLES20.glReadPixels(0, 0, w, h, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        checkGlError("captureFrame")

        val bmp = nextOutputBitmap(w, h)
        buf.rewind()
        bmp.copyPixelsFromBuffer(buf)
        recordFps(w, h, (System.nanoTime() - startNs) / 1_000_000f)
        return bmp
    }

    private fun nextOutputBitmap(w: Int, h: Int): Bitmap {
        if (outputW != w || outputH != h) {
            outputBitmaps.fill(null)
            outputW = w
            outputH = h
            outputCursor = 0
        }
        val slot = outputCursor % outputBitmaps.size
        outputCursor++
        val existing = outputBitmaps[slot]
        if (existing != null && !existing.isRecycled) return existing
        val created = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        outputBitmaps[slot] = created
        return created
    }

    private fun recordFps(w: Int, h: Int, frameMs: Float) {
        fpsFrames++
        frameMsSum += frameMs
        val now = SystemClock.elapsedRealtime()
        if (fpsWindowStart == 0L) {
            fpsWindowStart = now
            return
        }
        val elapsed = now - fpsWindowStart
        if (elapsed >= 1000) {
            val fps = (fpsFrames * 1000 / elapsed).toInt()
            BlurDebugState.fps = fps
            if (BuildConfig.DEBUG) {
                android.util.Log.d(
                    "KawaseBlur",
                    "snapshot fps=$fps work=${w}x${h} avg=${frameMsSum / fpsFrames}ms",
                )
            }
            fpsFrames = 0
            frameMsSum = 0f
            fpsWindowStart = now
        }
    }

    private fun drawPass(
        program: Program?,
        dstFbo: Int,
        tex: Int,
        texMatrix: FloatArray,
        sampleW: Int,
        sampleH: Int,
        dstW: Int,
        dstH: Int,
        oes: Boolean = false,
    ) {
        val prog = program ?: return
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, dstFbo)
        GLES20.glViewport(0, 0, dstW, dstH)
        GLES20.glUseProgram(prog.id)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(if (oes) GLES11Ext.GL_TEXTURE_EXTERNAL_OES else GLES20.GL_TEXTURE_2D, tex)
        GLES20.glUniform1i(prog.uTex, 0)
        GLES20.glUniform2f(prog.uHalfPixel, 0.5f / sampleW, 0.5f / sampleH)
        GLES20.glUniform1f(prog.uOffset, offset)
        GLES20.glUniformMatrix4fv(prog.uTexMatrix, 1, false, texMatrix, 0)
        bindVbo(prog)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    private fun drawComposite(
        tex: Int,
        targetFbo: Int,
        viewportW: Int,
        viewportH: Int,
        texMatrix: FloatArray = identity,
    ) {
        val prog = programComposite ?: return
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, targetFbo)
        GLES20.glViewport(0, 0, viewportW, viewportH)
        GLES20.glUseProgram(prog.id)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex)
        GLES20.glUniform1i(prog.uTex, 0)
        GLES20.glUniformMatrix4fv(prog.uTexMatrix, 1, false, texMatrix, 0)
        GLES20.glUniform4f(prog.uTint, config.tintR, config.tintG, config.tintB, config.tintA)
        GLES20.glUniform1f(prog.uSaturation, config.saturation)
        GLES20.glUniform1f(prog.uBrightness, config.brightness)
        GLES20.glUniform1f(prog.uNoiseAmount, config.noise)
        GLES20.glUniform1f(prog.uSeed, 0f)
        bindVbo(prog)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    private fun ensureChain() {
        val src = source ?: return
        val requested = min(kernelLevels(strength), resolved.maxLevels)
        val (w, h) = workingSize(src)
        if (w <= 0 || h <= 0) return
        if (workW == w && workH == h && levels == requested) return
        buildChain(w, h, requested)
    }

    private fun buildChain(w: Int, h: Int, requested: Int) {
        destroyChain()
        workW = w
        workH = h
        levels = requested
        texs = IntArray(levels)
        fbos = IntArray(levels)
        levelW = IntArray(levels)
        levelH = IntArray(levels)
        GLES20.glGenTextures(levels, texs, 0)
        GLES20.glGenFramebuffers(levels, fbos, 0)

        val compIds = IntArray(1)
        GLES20.glGenTextures(1, compIds, 0)
        compositeTex = compIds[0]
        setupTexture(compositeTex, w, h)
        GLES20.glGenFramebuffers(1, compIds, 0)
        compositeFbo = compIds[0]
        setupFramebuffer(compositeFbo, compositeTex)

        var tw = w
        var th = h
        var built = 0
        while (built < levels) {
            levelW[built] = tw
            levelH[built] = th
            if (!setupTexture(texs[built], tw, th)) break
            if (!setupFramebuffer(fbos[built], texs[built])) break
            built++
            tw = max(tw / 2, 1)
            th = max(th / 2, 1)
        }
        if (built < levels) {
            // drop levels that failed FBO completeness instead of rendering garbage
            levels = built
            if (levels == 0) resetChain()
        }
        checkGlError("buildChain")
    }

    private fun setupTexture(id: Int, w: Int, h: Int): Boolean {
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, id)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA,
            w, h, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null,
        )
        return true
    }

    private fun setupFramebuffer(fbo: Int, texture: Int): Boolean {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo)
        GLES20.glFramebufferTexture2D(
            GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
            GLES20.GL_TEXTURE_2D, texture, 0,
        )
        val status = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER)
        if (status != GLES20.GL_FRAMEBUFFER_COMPLETE) {
            android.util.Log.w("KawaseBlur", "FBO incomplete: $status")
            return false
        }
        return true
    }

    private fun workingSize(src: BlurSource): Pair<Int, Int> {
        var w = src.width
        var h = src.height
        if (w <= 0 || h <= 0) {
            w = surfaceW
            h = surfaceH
        }
        if (w <= 0 || h <= 0) return 0 to 0
        val scale = min(1f, resolved.maxEdge.toFloat() / max(w, h))
        return max(2, (w * scale).toInt() and -2) to max(2, (h * scale).toInt() and -2)
    }

    private fun kernelLevels(s: Float): Int = ceil(s.coerceIn(0f, 1f) * 6f).toInt().coerceIn(1, 6)

    private fun createVbo(): Int {
        val vertices = floatArrayOf(
            -1f, -1f, 0f, 0f,
            1f, -1f, 1f, 0f,
            -1f, 1f, 0f, 1f,
            1f, 1f, 1f, 1f,
        )
        val buffer = ByteBuffer.allocateDirect(vertices.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
        buffer.put(vertices).flip()
        quad = buffer
        val ids = IntArray(1)
        GLES20.glGenBuffers(1, ids, 0)
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, ids[0])
        GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER, vertices.size * 4, buffer, GLES20.GL_STATIC_DRAW)
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0)
        return ids[0]
    }

    private fun bindVbo(prog: Program) {
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, vbo)
        GLES20.glEnableVertexAttribArray(prog.aPosition)
        GLES20.glVertexAttribPointer(prog.aPosition, 2, GLES20.GL_FLOAT, false, 16, 0)
        GLES20.glEnableVertexAttribArray(prog.aTexCoord)
        GLES20.glVertexAttribPointer(prog.aTexCoord, 2, GLES20.GL_FLOAT, false, 16, 8)
    }

    fun setSource(newSource: BlurSource?) {
        source?.release()
        source = newSource
        if (glReady) {
            newSource?.prepare(glThread ?: return)
            workW = 0
            workH = 0
            ensureChain()
        }
    }

    /** Swaps the frame bitmap while keeping the GL texture, avoiding per-frame texture churn. */
    fun setBitmapSource(bitmap: Bitmap) {
        val existing = source as? BitmapSource
        if (existing != null) {
            existing.setBitmap(bitmap)
        } else {
            source?.release()
            val created = BitmapSource(bitmap)
            source = created
            if (glReady) {
                created.prepare(glThread ?: return)
                workW = 0
                workH = 0
            }
        }
    }

    fun setStrength(value: Float) {
        strength = value
        val t = value.coerceIn(0f, 1f) * 6f
        val requested = ceil(t).toInt().coerceIn(1, 6)
        val frac = t - (requested - 1)
        offset = 1.0f + frac * 1.25f
        if (glReady) ensureChain()
    }

    fun applyConfig(newConfig: BlurEngineConfig) {
        val qualityChanged = newConfig.quality != quality
        config = newConfig
        strength = newConfig.strength
        if (qualityChanged) {
            quality = newConfig.quality
            resolved = ResolvedQuality.resolve(context, quality)
            // A new max edge invalidates the current working size even if levels match.
            workW = 0
            workH = 0
        }
        setStrength(newConfig.strength)
    }

    fun release() {
        source?.release()
        source = null
        deleteGlIds()
        resetChain()
        glReady = false
    }

    private fun destroyChain() {
        if (texs.isNotEmpty() && texs[0] != 0) {
            GLES20.glDeleteTextures(levels, texs, 0)
        }
        if (fbos.isNotEmpty() && fbos[0] != 0) {
            GLES20.glDeleteFramebuffers(levels, fbos, 0)
        }
        if (compositeTex != 0) {
            GLES20.glDeleteTextures(1, intArrayOf(compositeTex), 0)
        }
        if (compositeFbo != 0) {
            GLES20.glDeleteFramebuffers(1, intArrayOf(compositeFbo), 0)
        }
        resetChain()
    }

    private fun resetChain() {
        texs = IntArray(0)
        fbos = IntArray(0)
        levelW = IntArray(0)
        levelH = IntArray(0)
        compositeTex = 0
        compositeFbo = 0
        levels = 0
        workW = 0
        workH = 0
    }

    private fun deleteGlIds() {
        programDown?.let { GLES20.glDeleteProgram(it.id) }
        programDownOes?.let { GLES20.glDeleteProgram(it.id) }
        programUp?.let { GLES20.glDeleteProgram(it.id) }
        programComposite?.let { GLES20.glDeleteProgram(it.id) }
        programDown = null
        programDownOes = null
        programUp = null
        programComposite = null
        if (vbo != 0) GLES20.glDeleteBuffers(1, intArrayOf(vbo), 0)
        vbo = 0
        quad = null
        destroyChain()
    }
}
