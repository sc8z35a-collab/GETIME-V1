package com.getime.v1.hardware

import android.content.res.AssetManager
import android.graphics.Typeface
import android.util.LruCache
import com.getime.v1.model.FontChoice

/**
 * Thread-safe variable-font Typeface cache shared between the dedicated 120Hz SurfaceView
 * render thread and the UI thread (BUG-27 fix).
 */
class FontManager(private val assets: AssetManager) {

    private val cache = LruCache<String, Typeface>(64)

    @Synchronized
    fun getTypeface(choice: FontChoice, weight: Int, opticalSize: Int = 32): Typeface {
        val qWeight = ((weight.coerceIn(100, 900) + 2) / 5) * 5
        val clampedWeight = if (choice == FontChoice.JETBRAINS_MONO_VARIABLE) {
            qWeight.coerceIn(100, 800)
        } else {
            qWeight.coerceIn(100, 900)
        }
        val qOpsz = opticalSize.coerceIn(14, 32)
        val key = "${choice.name}_${clampedWeight}_${if (choice.hasOpsz) qOpsz else 0}"

        cache.get(key)?.let { return it }

        val variation = if (choice.hasOpsz) {
            "'wght' $clampedWeight, 'opsz' $qOpsz"
        } else {
            "'wght' $clampedWeight"
        }

        val tf = try {
            Typeface.Builder(assets, choice.assetPath)
                .setFontVariationSettings(variation)
                .build() ?: Typeface.MONOSPACE
        } catch (_: Throwable) {
            Typeface.MONOSPACE
        }

        cache.put(key, tf)
        return tf
    }

    fun uiRegular(weight: Int = 450): Typeface = getTypeface(FontChoice.INTER_VARIABLE, weight, 16)
    fun mono(weight: Int = 450): Typeface = getTypeface(FontChoice.JETBRAINS_MONO_VARIABLE, weight, 16)
}
