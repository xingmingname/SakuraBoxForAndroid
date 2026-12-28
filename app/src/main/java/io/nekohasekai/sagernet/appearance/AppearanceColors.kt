package io.nekohasekai.sagernet.appearance

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import androidx.appcompat.view.ContextThemeWrapper
import androidx.core.graphics.ColorUtils
import com.google.android.material.color.DynamicColors
import com.google.android.material.color.DynamicColorsOptions
import com.google.android.material.color.MaterialColors
import io.nekohasekai.sagernet.utils.Theme
import kotlin.math.abs

internal object AppearanceColors {
    private val presetColors by lazy {
        // These are populated from the existing style resources, which also supply stateful tints.
        mutableMapOf<Int, Int>()
    }

    @Synchronized
    fun primary(context: Context, preset: Int): Int = presetColors.getOrPut(preset) {
        val styled = ContextThemeWrapper(context.applicationContext, Theme.getTheme(preset))
        MaterialColors.getColor(styled, androidx.appcompat.R.attr.colorPrimary, Color.MAGENTA)
    }

    // Indigo is the classic first-use default, never an override of an explicit choice.
    fun classicPreset(preset: Int): Int = if (preset in Theme.RED..Theme.BLACK) preset else Theme.INDIGO

    fun preset(context: Context, choice: ActivityAppearance): Int {
        if (choice.id == NEKO_THEME) return classicPreset(choice.preset)
        val desired = choice.custom?.accent ?: return choice.preset
        return nearestPreset(desired) { primary(context, it) }
    }

    fun nearestPreset(desired: Int, colorFor: (Int) -> Int): Int {
        val target = DoubleArray(3)
        val lab = DoubleArray(3)
        ColorUtils.colorToLAB(desired, target)
        return (Theme.RED..Theme.BLACK).minBy { preset ->
            val color = colorFor(preset)
            ColorUtils.colorToLAB(color, lab)
            abs(lab[0] - target[0]) + abs(lab[1] - target[1]) + abs(lab[2] - target[2])
        }
    }

    fun applyTonalColors(activity: Activity, accent: Int?) {
        if (accent == null || !DynamicColors.isDynamicColorAvailable()) return
        val seed = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        try {
            seed.eraseColor(accent)
            DynamicColors.applyToActivityIfAvailable(
                activity,
                DynamicColorsOptions.Builder().setContentBasedSource(seed).build(),
            )
        } finally {
            seed.recycle()
        }
    }

    fun surface(dark: Boolean): Int = if (dark) 0xff121212.toInt() else 0xfffafafa.toInt()

    // Existing toolbar overlays use white text and menu icons. Keep their contrast independent of
    // the selected seed or the photo underneath.
    fun toolbar(accent: Int): Int {
        val opaque = ColorUtils.setAlphaComponent(accent, 255)
        if (ColorUtils.calculateContrast(Color.WHITE, opaque) >= 4.5) return opaque
        return ColorUtils.blendARGB(opaque, Color.BLACK, 0.55f)
    }

    fun overlayAlpha(shade: Int): Int = 175 + (shade.coerceIn(0, 100) * 80 / 100)
}
