package io.nekohasekai.sagernet.appearance

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.ColorFilter
import android.graphics.drawable.Drawable
import android.util.LruCache
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal object AppearanceWallpapers {
    private data class Image(val path: String, val edge: Int, val blur: Int)

    private val decoder = Mutex()
    private val images = object : LruCache<Image, Bitmap>(16 * 1024 * 1024) {
        override fun sizeOf(key: Image, value: Bitmap) = value.allocationByteCount
    }

    suspend fun load(file: File, preview: Boolean, blur: Int): Bitmap? = withContext(Dispatchers.IO) {
        val strength = blur.coerceIn(0, 100)
        val edge = when {
            preview -> 384
            strength > 0 -> 896
            else -> 1536
        }
        val key = Image(file.path, edge, strength)
        // Saved and staged assets use unique immutable names, including replacements.
        decoder.withLock {
            images.get(key) ?: run {
                val original = key.copy(blur = 0)
                val bitmap = images.get(original) ?: decode(file, edge)?.also { images.put(original, it) }
                    ?: return@withLock null
                if (strength == 0) bitmap
                else blur(bitmap, (edge * strength / 4800).coerceAtLeast(1)).also { images.put(key, it) }
            }
        }
    }

    private fun decode(file: File, edge: Int): Bitmap? {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, options)
        if (options.outWidth !in 1..2048 || options.outHeight !in 1..2048) return null
        val longest = maxOf(options.outWidth, options.outHeight)
        var sample = 1
        while ((longest + sample - 1) / sample > edge) sample *= 2
        options.inJustDecodeBounds = false
        options.inSampleSize = sample
        options.inPreferredConfig = Bitmap.Config.ARGB_8888
        return BitmapFactory.decodeFile(file.path, options)
    }

    private fun blur(bitmap: Bitmap, radius: Int): Bitmap {
        val width = bitmap.width
        val height = bitmap.height
        val pixels = IntArray(width * height)
        val temporary = IntArray(pixels.size)
        bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
        repeat(2) {
            for (y in 0 until height) blurLine(pixels, temporary, y * width, 1, width, radius)
            for (x in 0 until width) blurLine(temporary, pixels, x, width, height, radius)
        }
        return Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
    }

    private fun blurLine(input: IntArray, output: IntArray, start: Int, step: Int, length: Int, radius: Int) {
        var alpha = 0
        var red = 0
        var green = 0
        var blue = 0
        for (i in -radius..radius) {
            val pixel = input[start + i.coerceIn(0, length - 1) * step]
            alpha += pixel ushr 24
            red += pixel ushr 16 and 255
            green += pixel ushr 8 and 255
            blue += pixel and 255
        }
        val count = 2 * radius + 1
        for (i in 0 until length) {
            output[start + i * step] = (alpha / count shl 24) or (red / count shl 16) or
                (green / count shl 8) or (blue / count)
            val remove = input[start + (i - radius).coerceIn(0, length - 1) * step]
            val add = input[start + (i + radius + 1).coerceIn(0, length - 1) * step]
            alpha += (add ushr 24) - (remove ushr 24)
            red += (add ushr 16 and 255) - (remove ushr 16 and 255)
            green += (add ushr 8 and 255) - (remove ushr 8 and 255)
            blue += (add and 255) - (remove and 255)
        }
    }
}

internal class AppearanceBackdrop : Drawable() {
    var profile: AppearanceProfile? = null
        set(value) { field = value; invalidateSelf() }
    var bitmap: Bitmap? = null
        set(value) { field = value; invalidateSelf() }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val area = RectF()

    override fun draw(canvas: Canvas) {
        val profile = profile ?: return
        val base = AppearanceColors.surface(profile.dark)
        paint.color = base
        canvas.drawRect(bounds, paint)
        val image = bitmap ?: return
        if (bounds.isEmpty) return
        val scale = maxOf(bounds.width().toFloat() / image.width, bounds.height().toFloat() / image.height)
        val width = image.width * scale
        val height = image.height * scale
        val x = bounds.exactCenterX()
        val y = bounds.exactCenterY()
        area.set(x - width / 2, y - height / 2, x + width / 2, y + height / 2)
        paint.alpha = 255 - AppearanceColors.overlayAlpha(profile.shade)
        val checkpoint = canvas.save()
        canvas.clipRect(bounds)
        canvas.drawBitmap(image, null, area, paint)
        canvas.restoreToCount(checkpoint)
    }

    override fun setAlpha(alpha: Int) = Unit
    override fun setColorFilter(colorFilter: ColorFilter?) = Unit
    @Deprecated("Drawable opacity is no longer used by the rendering pipeline")
    override fun getOpacity() = PixelFormat.OPAQUE
}
