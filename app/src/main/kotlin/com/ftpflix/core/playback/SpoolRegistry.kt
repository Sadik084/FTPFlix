package com.ftpflix.core.playback

import okhttp3.OkHttpClient
import java.io.File
import java.util.concurrent.ConcurrentHashMap

object SpoolRegistry {
    private val spools = ConcurrentHashMap<String, RangelessSpool>()

    fun get(client: OkHttpClient, url: String, headers: Map<String, String>, dir: File): RangelessSpool =
        spools.computeIfAbsent(url) { RangelessSpool(client, it, headers, dir) }

    fun releaseAll() {
        spools.values.forEach { it.release() }
        spools.clear()
    }

    fun sweepOrphans(dir: File) {
        dir.listFiles { f -> f.name.startsWith("spool_") }?.forEach { it.delete() }
    }
}
