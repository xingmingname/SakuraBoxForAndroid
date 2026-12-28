package io.nekohasekai.sagernet.appearance

import android.content.Context
import android.net.Uri
import androidx.core.content.res.ResourcesCompat
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.branding.CustomBrand
import io.nekohasekai.sagernet.branding.writeBrandFile
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.utils.Theme
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.Locale
import java.util.UUID

internal object AppearanceStore {
    private const val PREFS = "appearance-selection"
    private const val FOLLOW_SYSTEM = "follow-system"
    private const val SEEDED = "library-initialized"
    private const val NEKO_LAUNCHER = "neko-launcher"
    private const val MANUAL = "manual"
    private const val DAY = "day"
    private const val NIGHT = "night"
    private const val METADATA = "theme.json"
    private const val STAGE_DIR = "appearance-staging"
    private val themeId = Regex("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}")
    private val assetName = Regex("background-[a-f0-9-]{36}\\.webp")
    private val stagedName = Regex("stage-[0-9-]+\\.webp")

    // No override until the user explicitly confirms an icon.
    fun launcherOverride(context: Context): Boolean? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).all[NEKO_LAUNCHER] as? Boolean

    fun saveLauncherOverride(context: Context, neko: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(NEKO_LAUNCHER, neko).apply()
    }

    fun selection(context: Context): AppearanceSelection? {
        // Resolve each slot independently. An invalid binding must not discard the other choices.
        val values = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).all
        if (FOLLOW_SYSTEM !in values) return null
        return AppearanceSelection(
            followSystem = values[FOLLOW_SYSTEM] as? Boolean ?: true,
            manual = selectionId(values[MANUAL] as? String, LIGHT_THEME),
            day = selectionId(values[DAY] as? String, LIGHT_THEME),
            night = selectionId(values[NIGHT] as? String, DARK_THEME),
        )
    }

    @Synchronized
    fun writeSelection(context: Context, selection: AppearanceSelection) {
        val saved = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(FOLLOW_SYSTEM, selection.followSystem)
            .putString(MANUAL, selectionId(selection.manual, LIGHT_THEME))
            .putString(DAY, selectionId(selection.day, LIGHT_THEME))
            .putString(NIGHT, selectionId(selection.night, DARK_THEME))
            .commit()
        if (!saved) throw IOException("Could not save appearance selection")
    }

    // One-time import from the short-lived HEX editor. Never replace an explicit
    // appTheme choice. Only the original picker owns the live color after migration.
    fun migrateLegacyAccent(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val legacyKey = "neko-accent"
        if (!prefs.contains(legacyKey)) return
        val hex = prefs.all[legacyKey] as? String
        val color = hex?.let(AccentColor::parse)
        val cleanup = prefs.edit().remove(legacyKey)
        if (color != null) {
            val palette = context.resources.getIntArray(R.array.material_colors)
            if (palette.size != Theme.BLACK) return
            val selected = DataStore.appTheme
            val preset = if (selected in Theme.RED..Theme.BLACK) selected else {
                val nearest = AppearanceColors.nearestPreset(color) { palette[it - 1] }
                try {
                    DataStore.appTheme = nearest
                } catch (error: android.database.sqlite.SQLiteException) {
                    Logs.w(error)
                    return // Leave the original HEX for the next launch.
                }
                nearest
            }
            if (palette[preset - 1] != color) {
                // Recovery only. No code reads this backup to select a theme.
                cleanup.putString("archived-neko-hex", hex)
            }
        }
        cleanup.apply()
    }

    private fun profile(context: Context, id: String): AppearanceProfile? = when (id) {
        LIGHT_THEME -> AppearanceProfile(id, context.getString(R.string.appearance_light), false)
        DARK_THEME -> AppearanceProfile(id, context.getString(R.string.appearance_dark), true)
        NEKO_THEME -> AppearanceProfile(
            id, context.getString(R.string.appearance_neko), dark = false,
            accent = AppearanceColors.primary(context, AppearanceColors.classicPreset(DataStore.appTheme)),
        )
        else -> readCustomProfile(context, id)
    }

    @Synchronized
    fun profiles(context: Context): List<AppearanceProfile> {
        val directory = storeDirectory(context)
        ensureDirectory(directory)
        seedEmptyLibrary(context, directory)
        val builtIns = listOf(DARK_THEME, LIGHT_THEME, NEKO_THEME).mapNotNull { profile(context, it) }
        val customs = directory.list().orEmpty().filter(themeId::matches)
            .mapNotNull { readCustomProfile(context, it) }
            .sortedWith(compareBy({ it.name.lowercase(Locale.ROOT) }, { it.id }))
        return builtIns + customs
    }

    // Stable IDs let an interrupted first run resume without replacing a saved profile.
    // Once initialized, even an empty library is the user's choice.
    private fun seedEmptyLibrary(context: Context, directory: File) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.all[SEEDED] == true) return
        val existing = directory.list()?.filter(themeId::matches) ?: throw IOException("Cannot list appearance themes")
        val starters = listOf(
            "cd45bfbd-4798-42d2-94db-f12be791cb19" to R.color.material_teal_500,
            "28594a51-f825-4ac2-8e17-d9ec00ccabec" to R.color.material_deep_purple_500,
        )
        if (existing.all { id -> starters.any { it.first == id } }) {
            starters.forEachIndexed { index, (id, color) ->
                if (!File(profileDirectory(context, id), METADATA).exists()) {
                    val name = context.getString(R.string.appearance_starter, index + 1)
                    val accent = ResourcesCompat.getColor(context.resources, color, null)
                    save(context, AppearanceProfile(id, name, dark = index == 1, accent = accent))
                }
            }
        }
        if (!prefs.edit().putBoolean(SEEDED, true).commit()) throw IOException("Cannot mark theme library initialized")
    }

    @Synchronized
    fun save(context: Context, profile: AppearanceProfile): AppearanceProfile {
        require(themeId.matches(profile.id))
        val name = CustomBrand.cleanName(profile.name)
        require(name.isNotEmpty())
        require(profile.shade in 0..100 && profile.blur in 0..100 && profile.opacity in 0..100)
        val directory = profileDirectory(context, profile.id)
        ensureDirectory(directory)
        val previous = readCustomProfile(context, profile.id)
        val source = profile.background?.canonicalFile
        val keep = source != null && source == previous?.background?.canonicalFile
        var newAsset: File? = null
        var staged = false

        val saved = try {
            if (source != null && !keep) {
                staged = source.parentFile == File(context.cacheDir, STAGE_DIR).canonicalFile && stagedName.matches(source.name)
                val profiles = storeDirectory(context).canonicalFile
                val original = source.parentFile?.takeIf { it.parentFile == profiles }
                    ?.let { readCustomProfile(context, it.name)?.background?.canonicalFile }
                if ((!staged && source != original) || !source.isFile || !AppearancePackage.validAsset(source)) {
                    throw IOException("Theme background is unavailable")
                }
                newAsset = File(directory, "background-${UUID.randomUUID()}.webp")
                FileOutputStream(newAsset).use { output ->
                    source.inputStream().use { it.copyTo(output) }
                    output.fd.sync()
                }
            }
            val current = profile.copy(name = name, background = if (keep) previous?.background else newAsset)
            writeBrandFile(File(directory, METADATA), AppearancePackage.metadata(current, current.background?.name))
            current
        } catch (error: Exception) {
            newAsset?.delete()
            throw error
        }
        discardOtherAssets(directory, saved.background)
        if (staged) source?.delete()
        return saved
    }

    @Synchronized
    fun delete(context: Context, id: String) {
        require(themeId.matches(id))
        val directory = profileDirectory(context, id)
        val metadata = File(directory, METADATA)
        selection(context)?.let {
            val revised = it.without(id)
            if (revised != it) writeSelection(context, revised)
        }
        if (metadata.exists() && !metadata.delete()) throw IOException("Could not delete appearance theme")
        discardOtherAssets(directory, null)
        directory.delete()
    }

    fun stageBackground(context: Context, uri: Uri): File {
        val input = context.contentResolver.openInputStream(uri) ?: throw IOException("Image unavailable")
        return input.use { AppearancePackage.stageImage(context, it, stageDirectory(context)) }
    }

    fun importTheme(context: Context, uri: Uri): AppearanceProfile {
        val input = context.contentResolver.openInputStream(uri) ?: throw IOException("Theme unavailable")
        val draft = input.use { AppearancePackage.readArchive(context, it, stageDirectory(context)) }
        return try {
            save(context, draft.copy(id = UUID.randomUUID().toString()))
        } finally {
            draft.background?.delete()
        }
    }

    fun exportTheme(context: Context, profile: AppearanceProfile, uri: Uri) {
        val archive = File.createTempFile("appearance-export-", ".zip", context.cacheDir)
        try {
            synchronized(this) {
                val saved = this.profile(context, profile.id) ?: throw IOException("Theme unavailable")
                archive.outputStream().use { AppearancePackage.writeArchive(saved, it) }
            }
            val output = context.contentResolver.openOutputStream(uri, "wt") ?: throw IOException("Theme destination unavailable")
            output.use { archive.inputStream().use { input -> input.copyTo(it) } }
        } finally {
            archive.delete()
        }
    }

    fun readCustomProfile(context: Context, id: String): AppearanceProfile? {
        if (!themeId.matches(id)) return null
        val directory = profileDirectory(context, id)
        val file = File(directory, METADATA)
        if (!file.isFile || file.length() !in 1L..AppearancePackage.MAX_METADATA_BYTES.toLong()) return null
        return try {
            val document = AppearancePackage.readMetadata(file.readBytes())
            val background = document.backgroundName?.takeIf(assetName::matches)?.let { name ->
                File(directory, name).takeIf { it.isFile && AppearancePackage.validAsset(it) }
            }
            document.profile.copy(id = id, background = background)
        } catch (_: Exception) {
            null
        }
    }

    private fun discardOtherAssets(directory: File, retained: File?) {
        directory.listFiles()?.forEach { file ->
            if (file != retained && assetName.matches(file.name)) file.delete()
        }
    }

    private fun storeDirectory(context: Context) = File(context.filesDir, "appearance-themes")
    private fun profileDirectory(context: Context, id: String) = File(storeDirectory(context), id)

    @Synchronized
    private fun stageDirectory(context: Context): File {
        val directory = File(context.cacheDir, STAGE_DIR)
        ensureDirectory(directory)
        val expired = System.currentTimeMillis() - 24L * 60 * 60 * 1000
        directory.listFiles()?.forEach {
            if (stagedName.matches(it.name) && it.lastModified() in 1L until expired) it.delete()
        }
        return directory
    }

    private fun ensureDirectory(directory: File) {
        if (!directory.isDirectory && !directory.mkdirs() && !directory.isDirectory) {
            throw IOException("Could not create appearance storage")
        }
    }

    private fun selectionId(id: String?, fallback: String): String =
        id?.takeIf { isBuiltInTheme(it) || themeId.matches(it) } ?: fallback
}
