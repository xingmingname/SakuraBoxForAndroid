package io.nekohasekai.sagernet.appearance.ui

import android.content.ActivityNotFoundException
import android.net.Uri
import android.os.Bundle
import android.text.InputFilter
import android.text.InputType
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.addCallback
import androidx.activity.viewModels
import androidx.annotation.StringRes
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.ViewModel
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewModelScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.slider.Slider
import com.google.android.material.snackbar.Snackbar
import com.google.android.material.switchmaterial.SwitchMaterial
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.appearance.AccentColor
import io.nekohasekai.sagernet.appearance.AppearancePreviewView
import io.nekohasekai.sagernet.appearance.AppearanceProfile
import io.nekohasekai.sagernet.appearance.AppearanceStore
import io.nekohasekai.sagernet.appearance.AppearanceThemeManager
import io.nekohasekai.sagernet.appearance.isBuiltInTheme
import io.nekohasekai.sagernet.databinding.LayoutAppearanceBinding
import io.nekohasekai.sagernet.ui.ThemedActivity
import io.nekohasekai.sagernet.ui.configureBrandToolbar
import io.nekohasekai.sagernet.utils.Theme
import java.io.File
import java.util.UUID
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class AppearanceEditorDraft : ViewModel() {
    val profile = MutableStateFlow<AppearanceProfile?>(null)
    val busy = MutableStateFlow(false)
    val saved = MutableStateFlow(false)
    val errors = Channel<Int>(Channel.BUFFERED)
    var colorInput: String? = null
    private var staged: File? = null
    private var cleared = false

    fun withIo(@StringRes error: Int, task: () -> AppearanceProfile, complete: Boolean = false) {
        if (busy.value) return
        busy.value = true
        viewModelScope.launch {
            try {
                profile.value = withContext(Dispatchers.IO) { task() }
                if (complete) saved.value = true
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: Exception) {
                errors.send(error)
            } finally {
                busy.value = false
            }
        }
    }

    @Synchronized
    fun setStaged(file: File?) {
        if (cleared) {
            if (file != null) deleteStaged(file)
            return
        }
        val old = staged
        staged = file
        if (old != null && old != file) deleteStaged(old)
    }

    @Synchronized
    override fun onCleared() {
        setStaged(null)
        cleared = true
        super.onCleared()
    }

    private fun deleteStaged(file: File) {
        Dispatchers.IO.dispatch(EmptyCoroutineContext, Runnable { file.delete() })
    }
}

class AppearanceEditorActivity : ThemedActivity() {
    private val draft by viewModels<AppearanceEditorDraft>()
    private lateinit var binding: LayoutAppearanceBinding

    private val pickBackground = registerForActivityResult(LocalAppearanceDocument()) { uri ->
        if (uri != null) importBackground(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = LayoutAppearanceBinding.inflate(layoutInflater)
        setContentView(binding.root)
        val profileId = intent.getStringExtra(PROFILE_ID)
        // Android can restore a task opened by the former classic color editor.
        if (profileId?.let(::isBuiltInTheme) == true ||
            savedInstanceState?.getString(PROFILE_ID)?.let(::isBuiltInTheme) == true
        ) {
            finish()
            return
        }
        configureBrandToolbar(binding.appearanceAppbar, binding.root, R.string.appearance_editor)
        onBackPressedDispatcher.addCallback(this) { if (!draft.busy.value) finish() }

        restoreDraft(savedInstanceState)
        customEditor(profileId)
        lifecycleScope.launch { draft.errors.receiveAsFlow().collect { showError(it) } }
        lifecycleScope.launch {
            draft.saved.collect { saved ->
                if (saved) {
                    finish()
                    AppearanceThemeManager.refresh()
                }
            }
        }
    }

    private fun customEditor(profileId: String?) {
        if (draft.profile.value == null && !draft.busy.value) {
            val label = getString(R.string.appearance_create)
            draft.withIo(R.string.appearance_load_failed, {
                if (profileId == null) {
                    val dark = AppearanceThemeManager.current().dark ?: Theme.usingNightMode()
                    AppearanceProfile(id = UUID.randomUUID().toString(), name = label, dark = dark)
                } else {
                    AppearanceStore.profiles(applicationContext).first { it.id == profileId && !it.builtIn }
                }
            })
        }

        val form = binding.appearanceFields
        val preview = AppearancePreviewView(this)
        form.addView(preview, LinearLayout.LayoutParams(MATCH, appearanceDp(176)))
        val name = form.field(R.string.appearance_name, 64, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES)
        name.editText!!.doAfterTextChanged { changeProfile { copy(name = it.toString()) } }
        val dark = SwitchMaterial(this).apply {
            setText(R.string.appearance_dark_base)
            minHeight = appearanceDp(48)
            setOnCheckedChangeListener { _, value -> changeProfile { copy(dark = value) } }
        }
        form.addView(dark)

        val accent = form.field(R.string.appearance_accent, 7, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS)
        accent.editText!!.doAfterTextChanged {
            val input = it.toString()
            draft.colorInput = input
            if (validAccent(input)) {
                accent.error = null
                changeProfile { copy(accent = AccentColor.parse(input)) }
            }
        }
        val shade = form.slider(R.string.appearance_shade) { changeProfile { copy(shade = it) } }
        val blur = form.slider(R.string.appearance_blur) { changeProfile { copy(blur = it) } }
        val opacity = form.slider(R.string.appearance_opacity) { changeProfile { copy(opacity = it) } }
        val selectImage = form.button(R.string.appearance_pick_background) {
            if (!draft.busy.value) {
                try {
                    pickBackground.launch(arrayOf("image/*"))
                } catch (_: ActivityNotFoundException) {
                    showError(R.string.appearance_document_unavailable)
                }
            }
        }
        val removeImage = form.button(R.string.appearance_remove_background) {
            changeProfile { copy(background = null) }
            draft.setStaged(null)
        }
        val save = form.button(R.string.appearance_save) {
            val current = draft.profile.value ?: return@button
            val text = name.editText!!.text.toString().trim()
            val color = accent.editText!!.text.toString().trim()
            if (text.isEmpty()) {
                name.error = getString(R.string.appearance_name_required)
                return@button
            }
            name.error = null
            if (!validAccent(color)) {
                accent.error = getString(R.string.appearance_invalid_accent)
                return@button
            }
            draft.withIo(R.string.appearance_save_failed, {
                AppearanceStore.save(applicationContext, current.copy(name = text, accent = AccentColor.parse(color)))
            }, complete = true)
        }

        val reset = form.button(R.string.appearance_reset) {
            val current = draft.profile.value ?: return@button
            draft.setStaged(null)
            draft.colorInput = ""
            accent.editText!!.replaceTextIfDifferent("")
            accent.error = null
            draft.profile.value = AppearanceProfile(current.id, current.name, dark = false)
        }
        val cancel = form.button(android.R.string.cancel) { finish() }
        val controls = listOf(name, dark, accent, shade, blur, opacity, selectImage, removeImage, save, reset, cancel)
        lifecycleScope.launch {
            draft.profile.collect { profile ->
                if (profile == null) return@collect
                preview.bind(profile)
                name.editText!!.replaceTextIfDifferent(profile.name)
                accent.editText!!.replaceTextIfDifferent(draft.colorInput ?: accentText(profile.accent))
                if (dark.isChecked != profile.dark) dark.isChecked = profile.dark
                shade.value = profile.shade.coerceIn(0, 100).toFloat()
                blur.value = profile.blur.coerceIn(0, 100).toFloat()
                opacity.value = profile.opacity.coerceIn(0, 100).toFloat()
                removeImage.isEnabled = profile.background != null && !draft.busy.value
            }
        }
        lifecycleScope.launch {
            draft.busy.collect { busy ->
                val enabled = !busy && draft.profile.value != null
                controls.forEach { it.isEnabled = enabled }
                removeImage.isEnabled = enabled && draft.profile.value?.background != null
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        draft.profile.value?.let {
            outState.putString(PROFILE_ID, it.id)
            outState.putString(DRAFT_NAME, it.name)
            outState.putBoolean(DRAFT_DARK, it.dark)
            outState.putString(DRAFT_BACKGROUND, it.background?.absolutePath)
            outState.putInt(DRAFT_SHADE, it.shade)
            outState.putInt(DRAFT_BLUR, it.blur)
            outState.putInt(DRAFT_OPACITY, it.opacity)
            outState.putString(DRAFT_ACCENT, draft.colorInput ?: accentText(it.accent))
            it.accent?.let { color -> outState.putInt(DRAFT_ACCENT_COLOR, color) }
        }
        super.onSaveInstanceState(outState)
    }

    private fun restoreDraft(state: Bundle?) {
        if (draft.profile.value != null || draft.busy.value || state == null) return
        val id = state.getString(PROFILE_ID) ?: return
        val file = state.getString(DRAFT_BACKGROUND)?.let(::File)?.takeIf(File::isFile)
        val staging = File(cacheDir, "appearance-staging")
        if (file != null && STAGED_NAME.matches(file.name) &&
            runCatching { file.canonicalFile.parentFile == staging.canonicalFile }.getOrDefault(false)
        ) {
            draft.setStaged(file)
        }
        val color = state.getString(DRAFT_ACCENT).orEmpty()
        draft.colorInput = color
        draft.profile.value = AppearanceProfile(
            id, state.getString(DRAFT_NAME).orEmpty(), state.getBoolean(DRAFT_DARK), file,
            state.getInt(DRAFT_SHADE, 68), state.getInt(DRAFT_BLUR, 0),
            state.getInt(DRAFT_OPACITY, 92),
            if (state.containsKey(DRAFT_ACCENT_COLOR)) state.getInt(DRAFT_ACCENT_COLOR) else null,
        )
    }

    private fun importBackground(uri: Uri) {
        val profile = draft.profile.value ?: return
        draft.withIo(R.string.appearance_image_failed, {
            val staged = AppearanceStore.stageBackground(applicationContext, uri)
            draft.setStaged(staged)
            profile.copy(background = staged)
        })
    }

    private fun changeProfile(change: AppearanceProfile.() -> AppearanceProfile) {
        val current = draft.profile.value ?: return
        if (!draft.busy.value) draft.profile.value = current.change()
    }

    private fun LinearLayout.field(@StringRes hint: Int, length: Int, kind: Int): TextInputLayout {
        val field = TextInputLayout(context).apply { this.hint = getString(hint) }
        field.addView(TextInputEditText(field.context).apply {
            setSingleLine()
            inputType = kind
            filters = arrayOf(InputFilter.LengthFilter(length))
        }, LinearLayout.LayoutParams(MATCH, WRAP))
        addView(field, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = appearanceDp(12) })
        return field
    }

    private fun LinearLayout.slider(@StringRes label: Int, onChange: (Int) -> Unit): Slider {
        val slider = Slider(context).apply {
            id = View.generateViewId()
            valueFrom = 0f
            valueTo = 100f
            stepSize = 1f
            contentDescription = getString(label)
            addOnChangeListener { _, value, fromUser -> if (fromUser) onChange(value.toInt()) }
        }
        addView(TextView(context).apply {
            setText(label)
            setPadding(0, appearanceDp(12), 0, 0)
            labelFor = slider.id
        }, LinearLayout.LayoutParams(MATCH, WRAP))
        addView(slider, LinearLayout.LayoutParams(MATCH, WRAP))
        return slider
    }

    private fun LinearLayout.button(@StringRes label: Int, action: () -> Unit): MaterialButton {
        return MaterialButton(context).apply {
            setText(label)
            isAllCaps = false
            setOnClickListener { if (!draft.busy.value) action() }
            this@button.addView(this, LinearLayout.LayoutParams(MATCH, WRAP))
        }
    }

    private fun EditText.replaceTextIfDifferent(value: String) {
        if (text.toString() != value) {
            setText(value)
            setSelection(text?.length ?: 0)
        }
    }

    private fun showError(@StringRes error: Int) = Snackbar.make(binding.root, error, Snackbar.LENGTH_LONG).show()

    private fun validAccent(text: String) = text.isBlank() || AccentColor.parse(text) != null

    private fun accentText(color: Int?) = color?.let(AccentColor::format).orEmpty()

    companion object {
        internal const val PROFILE_ID = "appearanceProfileId"
        private const val DRAFT_NAME = "appearanceName"
        private const val DRAFT_DARK = "appearanceDark"
        private const val DRAFT_BACKGROUND = "appearanceBackground"
        private const val DRAFT_SHADE = "appearanceShade"
        private const val DRAFT_BLUR = "appearanceBlur"
        private const val DRAFT_OPACITY = "appearanceOpacity"
        private const val DRAFT_ACCENT = "appearanceAccent"
        private const val DRAFT_ACCENT_COLOR = "appearanceAccentColor"
        private const val MATCH = LinearLayout.LayoutParams.MATCH_PARENT
        private const val WRAP = LinearLayout.LayoutParams.WRAP_CONTENT
        private val STAGED_NAME = Regex("stage-[0-9]+\\.webp")
    }
}
