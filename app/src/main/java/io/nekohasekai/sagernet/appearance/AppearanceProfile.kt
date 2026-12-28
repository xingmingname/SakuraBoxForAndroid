package io.nekohasekai.sagernet.appearance

import java.io.File

internal const val LIGHT_THEME = "light"
internal const val DARK_THEME = "dark"
internal const val NEKO_THEME = "neko"

internal fun isBuiltInTheme(id: String) = id == LIGHT_THEME || id == DARK_THEME || id == NEKO_THEME

internal data class AppearanceProfile(
    val id: String,
    val name: String,
    val dark: Boolean,
    val background: File? = null,
    val shade: Int = 68,
    val blur: Int = 0,
    val opacity: Int = 92,
    val accent: Int? = null,
) {
    val builtIn get() = isBuiltInTheme(id)
}

internal data class AppearanceSelection(
    val followSystem: Boolean = true,
    val manual: String = LIGHT_THEME,
    val day: String = LIGHT_THEME,
    val night: String = DARK_THEME,
) {
    fun activeId(systemNight: Boolean) = when {
        !followSystem -> manual
        systemNight -> night
        else -> day
    }

    // Normalize for display only. A temporarily unavailable profile may recover.
    fun withAvailableThemes(profiles: List<AppearanceProfile>): AppearanceSelection {
        val ids = profiles.mapTo(mutableSetOf()) { it.id }
        return copy(
            manual = manual.takeIf { it in ids } ?: LIGHT_THEME,
            day = day.takeIf { it in ids } ?: LIGHT_THEME,
            night = night.takeIf { it in ids } ?: DARK_THEME,
        )
    }

    fun without(id: String) = copy(
        manual = if (manual == id) LIGHT_THEME else manual,
        day = if (day == id) LIGHT_THEME else day,
        night = if (night == id) DARK_THEME else night,
    )
}
