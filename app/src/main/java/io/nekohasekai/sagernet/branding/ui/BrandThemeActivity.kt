package io.nekohasekai.sagernet.ui

import android.os.Build
import android.os.Bundle
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import androidx.annotation.StringRes
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePadding
import com.google.android.material.color.MaterialColors
import com.google.android.material.snackbar.Snackbar
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.appearance.AppearanceLauncher
import io.nekohasekai.sagernet.branding.BrandTheme
import io.nekohasekai.sagernet.databinding.LayoutAppbarBinding
import io.nekohasekai.sagernet.databinding.LayoutBrandThemeBinding
import io.nekohasekai.sagernet.databinding.LayoutBrandThemeCardBinding

class BrandThemeActivity : ThemedActivity() {
    private lateinit var binding: LayoutBrandThemeBinding
    private var nekoSelected = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = LayoutBrandThemeBinding.inflate(layoutInflater)
        setContentView(binding.root)
        configureBrandToolbar(binding.brandAppbar, binding.root, R.string.appearance_launcher_icon)

        bindCard(binding.brandSakura, BrandTheme.SAKURA)
        bindCard(binding.brandNeko, BrandTheme.NEKO)
        select(savedInstanceState?.getBoolean(PENDING_NEKO) ?: AppearanceLauncher.isClassic(this))
        binding.confirmIcon.setOnClickListener {
            if (AppearanceLauncher.confirm(this, nekoSelected)) {
                finish()
            } else {
                Snackbar.make(binding.root, R.string.launcher_icon_failure, Snackbar.LENGTH_LONG).show()
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean(PENDING_NEKO, nekoSelected)
        super.onSaveInstanceState(outState)
    }

    private fun bindCard(card: LayoutBrandThemeCardBinding, brand: BrandTheme) {
        card.brandIcon.setImageResource(brand.previewIcon)
        card.brandName.setText(brand.label)
        card.root.contentDescription = getString(brand.label)
        card.root.setOnClickListener { select(brand == BrandTheme.NEKO) }
    }

    private fun select(neko: Boolean) {
        nekoSelected = neko
        val accent = MaterialColors.getColor(binding.root, com.google.android.material.R.attr.colorPrimary)
        val outline = MaterialColors.layer(
            binding.root,
            com.google.android.material.R.attr.colorSurface,
            com.google.android.material.R.attr.colorOnSurface,
            0.24f,
        )
        val stroke = resources.getDimensionPixelSize(R.dimen.brand_theme_card_stroke)
        fun mark(card: LayoutBrandThemeCardBinding, checked: Boolean) {
            card.root.isChecked = checked
            card.root.strokeColor = if (checked) accent else outline
            card.root.strokeWidth = if (checked) stroke * 2 else stroke
            card.brandCheck.visibility = if (checked) View.VISIBLE else View.INVISIBLE
        }
        mark(binding.brandSakura, !neko)
        mark(binding.brandNeko, neko)
    }

    private companion object {
        const val PENDING_NEKO = "pending-neko-icon"
    }
}

internal fun ThemedActivity.configureBrandToolbar(appbar: LayoutAppbarBinding, content: View, @StringRes title: Int) {
    val toolbar = appbar.toolbar
    val barSize = TypedValue()
    if (toolbar.context.theme.resolveAttribute(androidx.appcompat.R.attr.actionBarSize, barSize, true)) {
        toolbar.updateLayoutParams<ViewGroup.LayoutParams> {
            height = TypedValue.complexToDimensionPixelSize(barSize.data, resources.displayMetrics)
        }
    }
    toolbar.setTitle(title)
    toolbar.setNavigationIcon(R.drawable.baseline_arrow_back_24)
    toolbar.setNavigationContentDescription(androidx.appcompat.R.string.abc_action_bar_up_description)
    toolbar.setNavigationOnClickListener { onBackPressedDispatcher.onBackPressed() }

    // The app bar wraps its toolbar and the status-bar inset, even on edge-to-edge windows.
    ViewCompat.setOnApplyWindowInsetsListener(content) { view, insets ->
        val safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
        val keyboard = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
        view.updatePadding(left = safe.left, right = safe.right, bottom = maxOf(safe.bottom, keyboard))
        if (Build.VERSION.SDK_INT >= 35) appbar.root.updatePadding(top = safe.top)
        insets
    }
}
