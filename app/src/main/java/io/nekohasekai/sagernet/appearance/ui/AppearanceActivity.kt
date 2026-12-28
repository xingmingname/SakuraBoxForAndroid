package io.nekohasekai.sagernet.appearance.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.InputFilter
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import androidx.annotation.StringRes
import androidx.appcompat.widget.PopupMenu
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.ConcatAdapter
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.R as MaterialR
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import com.google.android.material.switchmaterial.SwitchMaterial
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.appearance.AppearanceProfile
import io.nekohasekai.sagernet.appearance.AppearanceSelection
import io.nekohasekai.sagernet.appearance.AppearanceStore
import io.nekohasekai.sagernet.appearance.AppearanceThemeManager
import io.nekohasekai.sagernet.databinding.LayoutAppearanceGalleryBinding
import io.nekohasekai.sagernet.ui.BrandThemeActivity
import io.nekohasekai.sagernet.ui.ThemedActivity
import io.nekohasekai.sagernet.ui.configureBrandToolbar
import java.util.UUID
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class AppearanceActivity : ThemedActivity() {
    private lateinit var binding: LayoutAppearanceGalleryBinding
    private lateinit var automatic: SwitchMaterial
    private lateinit var dayTheme: MaterialButton
    private lateinit var nightTheme: MaterialButton
    private val cards = AppearanceGalleryAdapter(
        choose = { profile ->
            if (!busy) {
                if (profile == null) edit(null) else apply(profile.id)
            }
        },
        actions = { view, profile -> if (!busy) showActions(view, profile) },
    )
    private var profiles = emptyList<AppearanceProfile>()
    private var selection = AppearanceSelection()
    private val displayedSelection get() = selection.withAvailableThemes(profiles)
    private var exportId: String? = null
    private var loadJob: Job? = null
    private var busy = false

    private val importTheme = registerForActivityResult(LocalAppearanceDocument()) { uri ->
        if (uri != null) change(R.string.appearance_import_failed) {
            AppearanceStore.importTheme(applicationContext, uri)
        }
    }

    private val exportTheme = registerForActivityResult(LocalAppearanceExport()) { uri ->
        val id = exportId
        exportId = null
        if (id != null && uri != null) change(R.string.appearance_export_failed, refresh = false) {
            val profile = AppearanceStore.profiles(applicationContext).first { it.id == id }
            AppearanceStore.exportTheme(applicationContext, profile, uri)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        exportId = savedInstanceState?.getString(EXPORT_ID)
        binding = LayoutAppearanceGalleryBinding.inflate(layoutInflater)
        setContentView(binding.root)
        configureBrandToolbar(binding.appearanceAppbar, binding.root, R.string.appearance_title)
        setUpGallery()
    }

    override fun onResume() {
        super.onResume()
        reload()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString(EXPORT_ID, exportId)
        super.onSaveInstanceState(outState)
    }

    private fun reload() {
        loadJob?.cancel()
        loadJob = lifecycleScope.launch {
            try {
                val (items, saved) = withContext(Dispatchers.IO) {
                    AppearanceStore.profiles(applicationContext) to AppearanceThemeManager.selection(applicationContext)
                }
                profiles = items
                selection = saved
                updateGallery()
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: Exception) {
                showError(R.string.appearance_load_failed)
            }
        }
    }

    private fun setUpGallery() {
        val footer = gallerySection()
        automatic = SwitchMaterial(this).apply {
            setText(R.string.appearance_follow_system)
            minHeight = appearanceDp(48)
            isEnabled = false
            isSaveEnabled = false
            setOnCheckedChangeListener { _, checked ->
                if (!busy && selection.followSystem != checked) updateSelection(selection.copy(followSystem = checked))
            }
        }
        footer.addView(automatic)
        dayTheme = footer.action(R.string.appearance_day_theme) {
            showAssignment(R.string.appearance_day_theme, displayedSelection.day) {
                updateSelection(selection.copy(day = it))
            }
        }
        nightTheme = footer.action(R.string.appearance_night_theme) {
            showAssignment(R.string.appearance_night_theme, displayedSelection.night) {
                updateSelection(selection.copy(night = it))
            }
        }
        dayTheme.isEnabled = false
        nightTheme.isEnabled = false

        footer.action(R.string.appearance_import) {
            pickDocument { importTheme.launch(arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream")) }
        }
        footer.action(R.string.appearance_launcher_icon) {
            startActivity(Intent(this, BrandThemeActivity::class.java))
        }

        val sections = ConcatAdapter(cards, StaticSection(footer))
        val grid = GridLayoutManager(this, COLUMN_COUNT)
        grid.spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
            override fun getSpanSize(position: Int) =
                if (position == sections.itemCount - 1) COLUMN_COUNT else 1
        }
        binding.appearanceGallery.layoutManager = grid
        binding.appearanceGallery.adapter = sections
        binding.appearanceGallery.itemAnimator = null
    }

    private fun gallerySection() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPaddingRelative(appearanceDp(6), 0, appearanceDp(6), 0)
        layoutParams = RecyclerView.LayoutParams(MATCH, WRAP)
    }

    private fun updateGallery() {
        val displayed = displayedSelection
        val activeId = displayed.activeId(AppearanceThemeManager.systemNight())
        automatic.isChecked = selection.followSystem
        automatic.isEnabled = !busy
        dayTheme.text = assignmentLabel(R.string.appearance_day_theme, displayed.day)
        dayTheme.isEnabled = true
        nightTheme.text = assignmentLabel(R.string.appearance_night_theme, displayed.night)
        nightTheme.isEnabled = true

        cards.submitList(profiles.map {
            ThemeTile(it, active = it.id == activeId, day = it.id == displayed.day, night = it.id == displayed.night)
        } + ThemeTile(null))
    }

    private fun assignmentLabel(@StringRes title: Int, selected: String): String {
        val name = profiles.firstOrNull { it.id == selected }?.name
        return getString(R.string.appearance_assignment, getString(title), name.orEmpty())
    }

    private fun showAssignment(@StringRes title: Int, selected: String, choose: (String) -> Unit) {
        val items = profiles
        val selectedIndex = items.indexOfFirst { it.id == selected }
        MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setSingleChoiceItems(items.map { it.name }.toTypedArray(), selectedIndex) { dialog, index ->
                dialog.dismiss()
                items.getOrNull(index)?.let { choose(it.id) }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private class StaticSection(private val view: View) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = object : RecyclerView.ViewHolder(view) {}
        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) = Unit
        override fun getItemCount() = 1
    }

    private fun showActions(anchor: View, profile: AppearanceProfile) {
        val menu = PopupMenu(this, anchor)
        fun item(@StringRes title: Int, action: () -> Unit) {
            menu.menu.add(title).setOnMenuItemClickListener {
                if (!busy) action()
                true
            }
        }
        item(R.string.appearance_apply) { apply(profile.id) }
        if (!profile.builtIn) item(R.string.appearance_edit) { edit(profile.id) }
        item(R.string.appearance_copy) {
            requestName(R.string.appearance_copy, getString(R.string.appearance_copy_name, profile.name)) { name ->
                change { AppearanceStore.save(applicationContext, profile.copy(id = UUID.randomUUID().toString(), name = name)) }
            }
        }
        if (!profile.builtIn) {
            item(R.string.appearance_rename) {
                requestName(R.string.appearance_rename, profile.name) { name ->
                    change { AppearanceStore.save(applicationContext, profile.copy(name = name)) }
                }
            }
            item(R.string.appearance_delete) {
                MaterialAlertDialogBuilder(this)
                    .setTitle(R.string.appearance_delete)
                    .setMessage(getString(R.string.appearance_delete_confirm, profile.name))
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(R.string.appearance_delete) { _, _ ->
                        change { AppearanceStore.delete(applicationContext, profile.id) }
                    }.show()
            }
        }
        item(R.string.appearance_export) {
            exportId = profile.id
            pickDocument { exportTheme.launch("SakuraBox-theme.zip") }
        }
        menu.show()
    }

    private fun edit(id: String?) = startActivity(Intent(this, AppearanceEditorActivity::class.java).apply {
        putExtra(AppearanceEditorActivity.PROFILE_ID, id)
    })

    private fun apply(id: String) = updateSelection(selection.copy(followSystem = false, manual = id))

    private fun updateSelection(value: AppearanceSelection) {
        if (value == selection) {
            if (!AppearanceThemeManager.syncVisuals()) showError(R.string.appearance_launcher_pending)
            return
        }
        change { AppearanceStore.writeSelection(applicationContext, value) }
    }

    private fun change(
        @StringRes error: Int = R.string.appearance_save_failed,
        refresh: Boolean = true,
        block: () -> Unit,
    ) {
        if (busy) return
        if (refresh) loadJob?.cancel()
        busy = true
        automatic.isEnabled = false
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) { block() }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: Exception) {
                showError(error)
            } finally {
                // A synchronous disk write can commit even if rotation cancels
                // the continuation. Reconcile application state on the main thread.
                val synced = !refresh || AppearanceThemeManager.refresh()
                if (!isFinishing && !isDestroyed) {
                    busy = false
                    automatic.isEnabled = true
                    if (!synced) showError(R.string.appearance_launcher_pending)
                    if (refresh) reload()
                }
            }
        }
    }

    private fun requestName(@StringRes title: Int, initial: String, accept: (String) -> Unit) {
        val input = EditText(this).apply {
            setSingleLine()
            filters = arrayOf(InputFilter.LengthFilter(64))
            setText(initial.take(64))
            selectAll()
        }
        val container = LinearLayout(this).apply {
            setPaddingRelative(appearanceDp(24), 0, appearanceDp(24), 0)
            addView(input, LinearLayout.LayoutParams(MATCH, WRAP))
        }
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setView(container)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(android.R.string.ok, null)
            .show()
        dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val name = input.text.toString().trim()
            if (name.isEmpty()) {
                input.error = getString(R.string.appearance_name_required)
            } else {
                dialog.dismiss()
                accept(name)
            }
        }
    }

    private fun pickDocument(open: () -> Unit) {
        try {
            open()
        } catch (_: android.content.ActivityNotFoundException) {
            exportId = null
            showError(R.string.appearance_document_unavailable)
        }
    }

    private fun LinearLayout.action(@StringRes title: Int, listener: () -> Unit) =
        MaterialButton(context, null, MaterialR.attr.borderlessButtonStyle).apply {
            setText(title)
            isAllCaps = false
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            minHeight = appearanceDp(48)
            setOnClickListener { if (!busy) listener() }
            this@action.addView(this, LinearLayout.LayoutParams(MATCH, WRAP))
        }

    private fun showError(@StringRes error: Int) = Snackbar.make(binding.root, error, Snackbar.LENGTH_LONG).show()

    private companion object {
        const val EXPORT_ID = "appearanceExportId"
        const val COLUMN_COUNT = 3
        const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
    }
}

internal fun Context.appearanceDp(value: Int): Int =
    (value * resources.displayMetrics.density).roundToInt()
