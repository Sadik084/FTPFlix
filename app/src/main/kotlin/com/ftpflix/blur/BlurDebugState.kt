package com.ftpflix.blur

/** Live engine state surfaced on screen in debug builds. */
internal object BlurDebugState {
    @Volatile var levels = 0
    @Volatile var workW = 0
    @Volatile var workH = 0
    @Volatile var srcW = 0
    @Volatile var srcH = 0
    @Volatile var eglOk = false
    @Volatile var swaps = 0
    @Volatile var fps = 0
    @Volatile var testSolid = true
}
