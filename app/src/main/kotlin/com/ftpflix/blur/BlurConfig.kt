package com.ftpflix.blur

import android.app.ActivityManager
import android.content.Context
import kotlin.math.ceil

enum class Quality { AUTO, LOW, MEDIUM, HIGH }

data class ResolvedQuality(val maxLevels: Int, val maxEdge: Int) {
    companion object {
        val LOW = ResolvedQuality(3, 320)
        val MEDIUM = ResolvedQuality(4, 432)
        val HIGH = ResolvedQuality(6, 480)

        fun resolve(context: Context, quality: Quality): ResolvedQuality = when (quality) {
            Quality.LOW -> LOW
            Quality.MEDIUM -> MEDIUM
            Quality.HIGH -> HIGH
            Quality.AUTO -> {
                val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
                if (manager.isLowRamDevice) LOW else HIGH
            }
        }
    }
}

class BlurEngineConfig(
    var strength: Float = 0.7f,
    var quality: Quality = Quality.AUTO,
    var tintColor: Int = 0x00000000,
    var saturation: Float = 1.2f,
    var brightness: Float = 1.0f,
    var noise: Float = 1.5f / 255f,
) {
    val tintR: Float get() = ((tintColor ushr 16) and 0xFF) / 255f
    val tintG: Float get() = ((tintColor ushr 8) and 0xFF) / 255f
    val tintB: Float get() = (tintColor and 0xFF) / 255f
    val tintA: Float get() = ((tintColor ushr 24) and 0xFF) / 255f
}

/** Maps 0..1 strength to (levels, offset); offset ramps 1.0..2.25 inside a level. */
fun mapStrength(strength: Float): Pair<Int, Float> {
    val t = strength.coerceIn(0f, 1f) * 6f
    val levels = ceil(t).toInt().coerceIn(1, 6)
    val frac = t - (levels - 1)
    return levels to (1.0f + frac * 1.25f)
}
