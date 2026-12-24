package com.ftpflix.core.playback

import okhttp3.OkHttpClient
import java.io.File
import java.util.concurrent.ConcurrentHashMap

object SpoolRegistry {
    private val spools = ConcurrentHashMap<String, RangelessSpool>()

    fun key(url: String, headers: Map<String, String>): String =
        if (headers.isEmpty()) url
        else url + "|" + headers.toSortedMap().entries.joinToString(";") { "${it.key}=${it.value}" }

    fun get(client: OkHttpClient, url: String, headers: Map<String, String>, dir: File): RangelessSpool =
        spools.computeIfAbsent(key(url, headers)) { RangelessSpool(client, url, headers, dir) }

    fun release(url: String, headers: Map<String, String>) {
        spools.remove(key(url, headers))?.release()
    }

    /** Releases every spool except the one for [keepKey], so source changes stop old downloads. */
    fun releaseAllExcept(keepKey: String) {
        val iterator = spools.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.key == keepKey) continue
            iterator.remove()
            entry.value.release()
        }
    }

    fun releaseAll() {
        val iterator = spools.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            iterator.remove()
            entry.value.release()
        }
    }

    fun sweepOrphans(dir: File) {
        dir.listFiles { f -> f.name.startsWith("spool_") }?.forEach { it.delete() }
    }
}
