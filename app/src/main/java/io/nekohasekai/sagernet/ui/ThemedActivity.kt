package io.nekohasekai.sagernet.ui

import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.widget.TextView
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.app.ActivityCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.appbar.AppBarLayout
import com.google.android.material.snackbar.Snackbar
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.appearance.ActivityAppearance
import io.nekohasekai.sagernet.appearance.AppearanceColors
import io.nekohasekai.sagernet.appearance.AppearanceThemeManager
import io.nekohasekai.sagernet.appearance.AppearanceWindow
import io.nekohasekai.sagernet.utils.Theme
import kotlinx.coroutines.launch

abstract class ThemedActivity : AppCompatActivity {
    constructor() : super()
    constructor(contentLayoutId: Int) : super(contentLayoutId)

    var themeResId = 0
    private var uiMode = 0
    open val isDialog = false
    private lateinit var appearance: ActivityAppearance
    @get:StringRes
    protected val appearanceTitle get() = appearance.brand.label
    private var appearanceWindow: AppearanceWindow? = null
    private var applyingAppearance = false

    override fun attachBaseContext(newBase: Context) {
        appearance = AppearanceThemeManager.current()
        appearance.dark?.let { dark ->
            delegate.localNightMode = if (dark) AppCompatDelegate.MODE_NIGHT_YES else AppCompatDelegate.MODE_NIGHT_NO
        }
        // Keep runtime resource color overlays scoped to this Activity and its dialog contexts.
        val base = if (appearance.custom?.accent != null && Build.VERSION.SDK_INT >= 31) {
            newBase.createConfigurationContext(Configuration().apply { fontScale = 0f })
        } else newBase
        super.attachBaseContext(base)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        val preset = AppearanceColors.preset(this, appearance)
        setTheme(if (isDialog) Theme.getDialogTheme(preset) else Theme.getTheme(preset))
        AppearanceColors.applyTonalColors(this, appearance.custom?.accent)
        super.onCreate(savedInstanceState)
        uiMode = resources.configuration.uiMode
        appearance.custom?.let {
            appearanceWindow = AppearanceWindow(this, it, isDialog).also { window -> window.attach() }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                AppearanceThemeManager.revisions.collect { refreshAppearance() }
            }
        }

        if (Build.VERSION.SDK_INT >= 35) {
            ViewCompat.setOnApplyWindowInsetsListener(findViewById(android.R.id.content)) { _, insets ->
                val top = insets.getInsets(WindowInsetsCompat.Type.systemBars()).top
                findViewById<AppBarLayout>(R.id.appbar)?.updatePadding(top = top)
                insets
            }
        }
    }

    override fun setTheme(resId: Int) {
        super.setTheme(resId)
        themeResId = resId
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (appearance.id != null) {
            refreshAppearance()
        } else if (newConfig.uiMode != uiMode) {
            uiMode = newConfig.uiMode
            ActivityCompat.recreate(this)
        }
    }

    private fun refreshAppearance() {
        if (!applyingAppearance && !isFinishing && !isDestroyed &&
            appearance != AppearanceThemeManager.current()
        ) {
            applyingAppearance = true
            ActivityCompat.recreate(this)
        }
    }

    override fun onDestroy() {
        appearanceWindow?.detach()
        super.onDestroy()
    }

    fun snackbar(@StringRes resId: Int): Snackbar = snackbar("").setText(resId)
    fun snackbar(text: CharSequence): Snackbar = snackbarInternal(text).apply {
        view.findViewById<TextView>(com.google.android.material.R.id.snackbar_text).apply {
            maxLines = 10
        }
    }

    internal open fun snackbarInternal(text: CharSequence): Snackbar = throw NotImplementedError()
}
