package io.nekohasekai.sagernet.appearance

import android.content.Context
import android.content.res.Configuration
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.branding.BrandTheme
import io.nekohasekai.sagernet.branding.BrandThemeManager
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.utils.Theme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext

internal object AppearanceThemeManager {
    private val changes = MutableStateFlow(0)
    val revisions = changes.asStateFlow()

    // Only installations without a gallery selection need the old standalone choice.
    private fun savedSelection(context: Context): AppearanceSelection? =
        AppearanceStore.selection(context) ?: if (BrandThemeManager.current(context) == BrandTheme.NEKO) {
            AppearanceSelection(followSystem = false, manual = NEKO_THEME)
        } else null

    fun selection(context: Context): AppearanceSelection =
        savedSelection(context) ?: AppearanceSelection(
            followSystem = DataStore.nightTheme == 0,
            manual = if (Theme.usingNightMode()) DARK_THEME else LIGHT_THEME,
        )

    // Both brand screens use the gallery selection. Preserve the user's day/night
    // bindings and leave non-classic themes alone when only the artwork changes.
    suspend fun applyBrand(brand: BrandTheme): Boolean {
        val synced: Boolean
        try {
            withContext(Dispatchers.IO) {
                val app = SagerNet.application
                val saved = selection(app)
                val night = systemNight()
                val active = saved.activeId(night)
                if (brand == BrandTheme.NEKO) {
                    if (active != NEKO_THEME) {
                        AppearanceStore.writeSelection(app, saved.copy(followSystem = false, manual = NEKO_THEME))
                    }
                } else {
                    if (active == NEKO_THEME) {
                        val fallback = if (night) DARK_THEME else LIGHT_THEME
                        AppearanceStore.writeSelection(app, saved.copy(followSystem = false, manual = fallback))
                    }
                    BrandThemeManager.setCustomArtworkEnabled(app, brand == BrandTheme.CUSTOM)
                }
            }
        } finally {
            // The commit can complete during an Activity recreation.
            synced = refresh()
        }
        return synced
    }

    // Activity.attach hasn't finished yet. Never obtain theme colors or localized
    // gallery items from the incoming Activity context here.
    fun current(): ActivityAppearance {
        val app = SagerNet.application
        val saved = savedSelection(app)
        val preset = DataStore.appTheme
        // No appearance choice yet: leave the legacy AppCompat night mode intact.
        if (saved == null) return ActivityAppearance(null, preset)
        val night = systemNight()
        val id = saved.activeId(night)
        if (isBuiltInTheme(id)) return ActivityAppearance(id, preset)

        val custom = AppearanceStore.readCustomProfile(app, id)
        val fallback = if (saved.followSystem && night) DARK_THEME else LIGHT_THEME
        return ActivityAppearance(custom?.id ?: fallback, preset, custom)
    }

    fun syncVisuals(): Boolean {
        val context = SagerNet.application
        val id = savedSelection(context)?.activeId(systemNight())
        val classic = brandFor(id) == BrandTheme.NEKO
        val synced = AppearanceLauncher.sync(context, AppearanceStore.launcherOverride(context) ?: classic)
        BrandThemeManager.setClassicAppearance(context, classic)
        return synced
    }

    fun systemNight() =
        SagerNet.application.resources.configuration.uiMode and
            Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES

    fun notifyAppearanceChanged() {
        changes.update { it + 1 }
    }

    fun refresh(): Boolean {
        val synced = syncVisuals()
        notifyAppearanceChanged()
        return synced
    }
}

private fun brandFor(id: String?) = if (id == NEKO_THEME) BrandTheme.NEKO else BrandTheme.SAKURA

internal data class ActivityAppearance(
    val id: String?,
    val preset: Int,
    val custom: AppearanceProfile? = null,
) {
    val brand get() = brandFor(id)
    val dark: Boolean? get() = when (id) {
        null -> null
        DARK_THEME -> true
        else -> custom?.dark ?: false
    }
}
