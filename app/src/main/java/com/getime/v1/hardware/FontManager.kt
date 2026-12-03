package com.getime.v1.hardware

import android.content.res.AssetManager
import android.graphics.Typeface
import android.graphics.fonts.Font
import android.graphics.fonts.FontFamily
import android.util.LruCache
import com.getime.v1.model.FontChoice
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap

/**
 * Lock-free-fast-path variable-font Typeface cache shared between the dedicated 120Hz SurfaceView
 * render thread and the UI thread.
 * Fixes HW-20..22:
 * - Preloads TTF assets into direct ByteBuffers (zero repeated APK ZIP I/O on weight slider drags)
 * - Primitive Int cache keys (zero String allocations per lookup)
 * - Never caches transient fallback Typefaces; uses SANS_SERIF fallback for Inter and MONOSPACE for JetBrains Mono
 * - Pins fixed UI typefaces in a separate map so slider drags cannot evict UI fonts
 */
class FontManager(private val assets: AssetManager) {

    private val rawFontBuffers = ConcurrentHashMap<FontChoice, ByteBuffer>()
    private val pinnedUiCache = ConcurrentHashMap<Int, Typeface>()
    private val dynamicCache = LruCache<Int, Typeface>(64)
    private val cacheLock = Any()

    fun getTypeface(choice: FontChoice, weight: Int, opticalSize: Int = 32): Typeface {
        val qWeight = ((weight.coerceIn(100, 900) + 2) / 5) * 5
        val clampedWeight = if (choice == FontChoice.JETBRAINS_MONO_VARIABLE) {
            qWeight.coerceIn(100, 800)
        } else {
            qWeight.coerceIn(100, 900)
        }
        val qOpsz = if (choice.hasOpsz) opticalSize.coerceIn(14, 32) else 0
        val key = packKey(choice.ordinal, clampedWeight, qOpsz)

        pinnedUiCache[key]?.let { return it }
        synchronized(cacheLock) {
            dynamicCache.get(key)?.let { return it }
        }

        val built = buildVariableTypeface(choice, clampedWeight, qOpsz)
        if (built != null) {
            synchronized(cacheLock) {
                dynamicCache.put(key, built)
            }
            return built
        }
        // HW-20: Never cache fallback Typeface; return appropriate family fallback
        return fallbackFor(choice)
    }

    fun uiRegular(weight: Int = 450): Typeface {
        return getPinnedTypeface(FontChoice.INTER_VARIABLE, weight, 16)
    }

    fun mono(weight: Int = 450): Typeface {
        return getPinnedTypeface(FontChoice.JETBRAINS_MONO_VARIABLE, weight, 16)
    }

    private fun getPinnedTypeface(choice: FontChoice, weight: Int, opticalSize: Int): Typeface {
        val qWeight = ((weight.coerceIn(100, 900) + 2) / 5) * 5
        val clampedWeight = if (choice == FontChoice.JETBRAINS_MONO_VARIABLE) {
            qWeight.coerceIn(100, 800)
        } else {
            qWeight.coerceIn(100, 900)
        }
        val qOpsz = if (choice.hasOpsz) opticalSize.coerceIn(14, 32) else 0
        val key = packKey(choice.ordinal, clampedWeight, qOpsz)
        pinnedUiCache[key]?.let { return it }

        val built = buildVariableTypeface(choice, clampedWeight, qOpsz)
        if (built != null) {
            pinnedUiCache[key] = built
            return built
        }
        return fallbackFor(choice)
    }

    private fun loadFontBuffer(choice: FontChoice): ByteBuffer? {
        rawFontBuffers[choice]?.let { return it }
        return try {
            val bytes = assets.open(choice.assetPath).use { it.readBytes() }
            val buf = ByteBuffer.allocateDirect(bytes.size)
            buf.put(bytes)
            buf.flip()
            rawFontBuffers.putIfAbsent(choice, buf) ?: buf
        } catch (_: Exception) {
            null
        }
    }

    private fun buildVariableTypeface(choice: FontChoice, clampedWeight: Int, qOpsz: Int): Typeface? {
        val variation = if (choice.hasOpsz) {
            "'wght' $clampedWeight, 'opsz' $qOpsz"
        } else {
            "'wght' $clampedWeight"
        }
        val buf = loadFontBuffer(choice)
        if (buf != null) {
            try {
                val font = Font.Builder(buf.asReadOnlyBuffer())
                    .setWeight(clampedWeight)
                    .setFontVariationSettings(variation)
                    .build()
                val family = FontFamily.Builder(font).build()
                val fallbackFamily = if (choice == FontChoice.JETBRAINS_MONO_VARIABLE) "monospace" else "sans-serif"
                return Typeface.CustomFallbackBuilder(family)
                    .setSystemFallback(fallbackFamily)
                    .build()
            } catch (_: Exception) {
            }
        }
        return try {
            Typeface.Builder(assets, choice.assetPath)
                .setFontVariationSettings(variation)
                .build()
        } catch (_: Exception) {
            null
        }
    }

    private fun fallbackFor(choice: FontChoice): Typeface =
        if (choice == FontChoice.JETBRAINS_MONO_VARIABLE) Typeface.MONOSPACE else Typeface.SANS_SERIF

    private fun packKey(ordinal: Int, weight: Int, opsz: Int): Int =
        (ordinal shl 16) or (weight shl 6) or (opsz and 0x3F)
}
