package io.nekohasekai.sagernet.appearance

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
import android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED
import android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_ENABLED
import android.content.pm.PackageManager.DONT_KILL_APP
import android.os.Build
import io.nekohasekai.sagernet.ktx.Logs

// The package varies by build variant, the fully qualified alias names do not.
internal object AppearanceLauncher {
    private const val SAKURA = "io.nekohasekai.sagernet.appearance.SakuraLauncher"
    private const val NEKO = "io.nekohasekai.sagernet.appearance.NekoLauncher"

    private fun PackageManager.enabled(component: ComponentName): Boolean =
        when (getComponentEnabledSetting(component)) {
            COMPONENT_ENABLED_STATE_DEFAULT -> component.className == SAKURA
            COMPONENT_ENABLED_STATE_ENABLED -> true
            else -> false
        }

    fun isClassic(context: Context): Boolean = try {
        context.packageManager.enabled(ComponentName(context, NEKO))
    } catch (error: RuntimeException) {
        Logs.w(error)
        false
    }

    // Confirming the current icon also pins it across future day/night changes.
    fun confirm(context: Context, neko: Boolean): Boolean {
        if (!sync(context, neko)) return false
        AppearanceStore.saveLauncherOverride(context, neko)
        return true
    }

    // Only the UI process changes aliases. Reconcile both entries after an interrupted
    // legacy switch, and never disable the previous entry if enabling the target failed.
    @Synchronized
    fun sync(context: Context, classic: Boolean): Boolean {
        val pm = context.packageManager
        val target = ComponentName(context, if (classic) NEKO else SAKURA)
        val previous = ComponentName(context, if (classic) SAKURA else NEKO)
        return try {
            val enable = !pm.enabled(target)
            val disable = pm.enabled(previous)
            if (!enable && !disable) return true
            if (Build.VERSION.SDK_INT >= 33) {
                pm.setComponentEnabledSettings(listOf(
                    PackageManager.ComponentEnabledSetting(target, COMPONENT_ENABLED_STATE_ENABLED, DONT_KILL_APP),
                    PackageManager.ComponentEnabledSetting(previous, COMPONENT_ENABLED_STATE_DISABLED, DONT_KILL_APP),
                ))
            } else {
                if (enable) pm.setComponentEnabledSetting(target, COMPONENT_ENABLED_STATE_ENABLED, DONT_KILL_APP)
                check(pm.enabled(target)) { "Launcher entry unavailable" }
                if (disable) {
                    try {
                        pm.setComponentEnabledSetting(previous, COMPONENT_ENABLED_STATE_DISABLED, DONT_KILL_APP)
                        check(!pm.enabled(previous)) { "Previous launcher entry still enabled" }
                    } catch (error: RuntimeException) {
                        // A failed Binder reply does not imply a failed change. Never
                        // roll back the target unless the old entry is still usable.
                        if (pm.enabled(previous) && pm.enabled(target)) {
                            pm.setComponentEnabledSetting(target, COMPONENT_ENABLED_STATE_DISABLED, DONT_KILL_APP)
                            throw error
                        }
                        Logs.w(error)
                    }
                }
            }
            pm.enabled(target) && !pm.enabled(previous)
        } catch (error: RuntimeException) {
            Logs.w(error)
            false
        }
    }
}
