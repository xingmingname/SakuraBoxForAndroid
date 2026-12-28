package io.nekohasekai.sagernet.appearance

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.database.DataStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal class AppearancePreviewView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {
    private val backdrop = AppearanceBackdrop()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val presetAccent by lazy {
        AppearanceColors.primary(context, DataStore.appTheme)
    }
    private val classicIcon by lazy { ContextCompat.getDrawable(context, R.mipmap.ic_launcher_neko) }
    private var profile: AppearanceProfile? = null
    private var request: Job? = null

    fun bind(profile: AppearanceProfile?) {
        val old = this.profile
        val imageChanged = old?.background != profile?.background
        this.profile = profile
        backdrop.profile = profile
        if (imageChanged) backdrop.bitmap = null
        if (imageChanged || old?.blur != profile?.blur) load()
        invalidate()
    }

    private fun load() {
        request?.cancel()
        val profile = profile ?: return
        val file = profile.background ?: return
        if (!isAttachedToWindow) return
        request = CoroutineScope(Dispatchers.Main.immediate).launch {
            delay(60)
            backdrop.bitmap = AppearanceWallpapers.load(file, preview = true, profile.blur)
            invalidate()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        load()
    }

    override fun onDetachedFromWindow() {
        request?.cancel()
        request = null
        backdrop.bitmap = null
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        val profile = profile ?: return
        backdrop.setBounds(0, 0, width, height)
        backdrop.draw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        val margin = w * 0.09f
        val round = margin * 0.26f
        val accent = profile.accent ?: presetAccent
        paint.color = if (profile.builtIn) accent else AppearanceColors.toolbar(accent)
        canvas.drawRect(0f, 0f, w, h * 0.23f, paint)
        paint.color = Color.WHITE
        paint.textSize = minOf(h * 0.15f, w * 0.2f)
        canvas.drawText("Aa", margin, h * 0.115f - (paint.ascent() + paint.descent()) / 2, paint)
        if (profile.id == NEKO_THEME) {
            val edge = (h * 0.18f).toInt()
            val right = (w - margin).toInt()
            val top = (h * 0.025f).toInt()
            classicIcon?.let {
                it.setBounds(right - edge, top, right, top + edge)
                it.draw(canvas)
            }
        }
        val surface = if (profile.dark) 0xff282828.toInt() else Color.WHITE
        repeat(2) { row ->
            val top = h * (0.35f + row * 0.25f)
            paint.color = ColorUtils.setAlphaComponent(surface, profile.opacity.coerceIn(0, 100) * 255 / 100)
            canvas.drawRoundRect(margin, top, w - margin, top + h * 0.19f, round, round, paint)
            paint.color = if (profile.dark) 0xffe5e5e5.toInt() else 0xff333333.toInt()
            paint.textSize = minOf(h * 0.11f, w * 0.16f)
            canvas.drawText(if (row == 0) "Aa" else "123", margin * 1.65f, top + h * 0.095f - (paint.ascent() + paint.descent()) / 2, paint)
            paint.color = accent
            canvas.drawCircle(w - margin * 1.75f, top + h * 0.095f, h * 0.028f, paint)
        }
    }
}
