package io.nekohasekai.sagernet.appearance

import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.Toolbar
import androidx.cardview.widget.CardView
import androidx.core.view.WindowCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.appbar.AppBarLayout
import com.google.android.material.color.MaterialColors
import com.google.android.material.navigation.NavigationView
import io.nekohasekai.sagernet.R
import kotlinx.coroutines.launch

internal class AppearanceWindow(
    private val activity: AppCompatActivity,
    private val profile: AppearanceProfile,
    private val floating: Boolean,
) : ViewTreeObserver.OnGlobalLayoutListener {
    private val decor = activity.window.decorView
    private val toolbarColor = AppearanceColors.toolbar(
        profile.accent ?: MaterialColors.getColor(activity, androidx.appcompat.R.attr.colorPrimary, Color.DKGRAY),
    )
    private val opacity = profile.opacity.coerceIn(0, 100) * 255 / 100
    private var statusIsLight: Boolean? = null

    fun attach() {
        if (!floating) {
            profile.background?.let { file ->
                val drawable = AppearanceBackdrop().apply { this.profile = this@AppearanceWindow.profile }
                activity.window.setBackgroundDrawable(drawable)
                activity.lifecycleScope.launch {
                    drawable.bitmap = AppearanceWallpapers.load(file, preview = false, profile.blur)
                }
            }
        }
        decor.viewTreeObserver.addOnGlobalLayoutListener(this)
        onGlobalLayout()
    }

    override fun onGlobalLayout() {
        style(decor)
        if (floating) return
        val appBar = activity.findViewById<View>(R.id.appbar)
        val lightStatus = Build.VERSION.SDK_INT >= 35 && appBar?.isShown != true && !profile.dark
        if (statusIsLight != lightStatus) {
            statusIsLight = lightStatus
            updateBars(lightStatus)
        }
    }

    private fun style(view: View) {
        if (view is NavigationView) return
        if ((view is AppBarLayout || view is Toolbar) &&
            (view.background as? ColorDrawable)?.color != toolbarColor
        ) {
            view.setBackgroundColor(toolbarColor)
            if (view is Toolbar) {
                view.setTitleTextColor(Color.WHITE)
                view.setSubtitleTextColor(Color.WHITE)
            }
        }
        if (view is CardView && opacity < 255 && Color.alpha(view.cardBackgroundColor.defaultColor) > opacity) {
            view.setCardBackgroundColor(view.cardBackgroundColor.withAlpha(opacity))
        }
        if (view is ViewGroup) for (index in 0 until view.childCount) style(view.getChildAt(index))
    }

    @Suppress("DEPRECATION")
    private fun updateBars(lightStatus: Boolean) {
        val window = activity.window
        val controller = WindowCompat.getInsetsController(window, decor)
        if (Build.VERSION.SDK_INT < 35) {
            window.statusBarColor = toolbarColor
            window.navigationBarColor = toolbarColor
        }
        controller.isAppearanceLightStatusBars = lightStatus
        controller.isAppearanceLightNavigationBars = Build.VERSION.SDK_INT >= 35 && !profile.dark
    }

    fun detach() {
        if (decor.viewTreeObserver.isAlive) decor.viewTreeObserver.removeOnGlobalLayoutListener(this)
    }
}
