package io.nekohasekai.sagernet.ui

import moe.matsuri.nb4a.utils.ImportLimits

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Parcel
import android.os.Parcelable
import android.provider.OpenableColumns
import android.view.View
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.content.FileProvider
import androidx.core.view.isVisible
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.nekohasekai.sagernet.BuildConfig
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.database.*
import io.nekohasekai.sagernet.database.preference.PublicDatabase
import io.nekohasekai.sagernet.databinding.LayoutBackupBinding
import io.nekohasekai.sagernet.databinding.LayoutImportBinding
import io.nekohasekai.sagernet.databinding.LayoutProgressBinding
import io.nekohasekai.sagernet.ktx.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.CancellationException
import moe.matsuri.nb4a.utils.Util
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class BackupFragment : NamedFragment(R.layout.layout_backup) {

    override fun name0() = app.getString(R.string.backup)

    // Only the requested sections survive the document picker, never serialized credentials.
    private var pendingExport: Bundle? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pendingExport = savedInstanceState?.getBundle("pendingExport")
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBundle("pendingExport", pendingExport)
    }

    private fun LayoutBackupBinding.selection() = Bundle().apply {
        putBoolean("profiles", backupConfigurations.isChecked)
        putBoolean("rules", backupRules.isChecked)
        putBoolean("settings", backupSettings.isChecked)
    }

    private val exportSettings =
        registerForActivityResult(ActivityResultContracts.CreateDocument()) { uri ->
            val selection = pendingExport
            pendingExport = null
            if (uri != null) {
                if (selection == null) snackbar(R.string.action_export_err).show()
                else export(selection, uri)
            }
        }

    private fun export(selection: Bundle, destination: Uri?) = runOnLifecycleDispatcher {
        try {
            val content = doBackup(selection)
            currentCoroutineContext().ensureActive()
            if (destination != null) {
                checkNotNull(app.contentResolver.openOutputStream(destination)).bufferedWriter().use {
                    it.write(content)
                }
                onMainDispatcher { snackbar(R.string.action_export_msg).show() }
            } else {
                val file = File.createTempFile("nekobox_backup_", ".json", app.cacheDir)
                file.writeText(content)
                val uri = FileProvider.getUriForFile(app, BuildConfig.APPLICATION_ID + ".cache", file)
                val share = Intent(Intent.ACTION_SEND).setType("application/json")
                    .setFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    .putExtra(Intent.EXTRA_STREAM, uri)
                onMainDispatcher {
                    startActivity(Intent.createChooser(share, getString(R.string.abc_shareactionprovider_share_with)))
                }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Logs.w("Backup export failed (${error.javaClass.simpleName})")
            onMainDispatcher { if (isAdded) snackbar(R.string.action_export_err).show() }
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        val binding = LayoutBackupBinding.bind(view)

        binding.resetSettings.setOnClickListener {
            MaterialAlertDialogBuilder(requireContext()).setTitle(R.string.confirm)
                .setMessage(R.string.reset_settings_message)
                .setNegativeButton(R.string.no, null)
                .setPositiveButton(R.string.yes) { _, _ ->
                    DataStore.configurationStore.reset()
                    triggerFullRestart(requireContext())
                }
                .show()
        }

        binding.actionExport.setOnClickListener {
            pendingExport = binding.selection()
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.ROOT).format(Date())
            startFilesForResult(exportSettings, "nekobox_backup_$stamp.json")
        }

        binding.actionShare.setOnClickListener {
            export(binding.selection(), null)
        }

        binding.actionImportFile.setOnClickListener {
            startFilesForResult(importFile, "*/*")
        }
    }

    private fun Parcelable.toBase64Str(): String {
        val parcel = Parcel.obtain()
        try {
            writeToParcel(parcel, 0)
            return Util.b64EncodeUrlSafe(parcel.marshall())
        } finally {
            parcel.recycle()
        }
    }

    private fun doBackup(selection: Bundle): String {
        val out = JSONObject().apply {
            put("version", 1)
            if (selection.getBoolean("profiles")) {
                put("profiles", JSONArray().apply {
                    SagerDatabase.proxyDao.getAll().forEach {
                        put(it.toBase64Str())
                    }
                })

                put("groups", JSONArray().apply {
                    SagerDatabase.groupDao.allGroups().forEach {
                        put(it.toBase64Str())
                    }
                })
            }
            if (selection.getBoolean("rules")) {
                put("rules", JSONArray().apply {
                    SagerDatabase.rulesDao.allRules().forEach {
                        put(it.toBase64Str())
                    }
                })
            }
            if (selection.getBoolean("settings")) {
                put("settings", JSONArray().apply {
                    PublicDatabase.kvPairDao.all().forEach {
                        put(it.toBase64Str())
                    }
                })
            }
        }
        return out.toStringPretty()
    }

    private val importFile = registerForActivityResult(ActivityResultContracts.GetContent()) { file ->
        if (file != null) {
            runOnLifecycleDispatcher {
                startImport(file)
            }
        }
    }

    private suspend fun startImport(file: Uri) {
        suspend fun invalid() = onMainDispatcher {
            if (isAdded) snackbar(R.string.invalid_backup_file).show()
        }

        val content = try {
            val fileName = app.contentResolver.query(file, null, null, null, null)?.use { cursor ->
                val column = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (column >= 0 && cursor.moveToFirst()) cursor.getString(column) else null
            }?.takeIf { it.isNotBlank() }
                ?: file.lastPathSegment.orEmpty().substringAfterLast('/').substringAfter(':')
            if (!fileName.endsWith(".json")) {
                onMainDispatcher { snackbar(getString(R.string.backup_not_file, fileName)).show() }
                return
            }
            val text = runInterruptible(Dispatchers.IO) {
                app.contentResolver.openInputStream(file)?.use {
                    ImportLimits.readUtf8(it, ImportLimits.MAX_BACKUP_BYTES).also(ImportLimits::checkJsonStructure)
                }
            } ?: return invalid()
            runInterruptible(Dispatchers.Default) { JSONObject(text) }
        } catch (error: CancellationException) {
            throw error
        } catch (error: ImportLimits.InputLimitException) {
            onMainDispatcher { snackbar(error.readableMessage).show() }
            return
        } catch (e: Exception) {
            Logs.w("Backup read failed (${e.javaClass.simpleName})")
            invalid()
            return
        }
        currentCoroutineContext().ensureActive()
        val version = content.optInt("version", 0)
        if (version != 1) {
            invalid()
            return
        }

        try {
            for (key in listOf("profiles", "groups", "rules", "settings")) {
                content.optJSONArray(key)?.let { ImportLimits.checkNodeCount(it.length().toLong()) }
            }
        } catch (error: ImportLimits.InputLimitException) {
            onMainDispatcher { snackbar(error.readableMessage).show() }
            return
        }
        onMainDispatcher {
            val import = LayoutImportBinding.inflate(layoutInflater)
            if (!content.has("profiles")) {
                import.backupConfigurations.isVisible = false
            }
            if (!content.has("rules")) {
                import.backupRules.isVisible = false
            }
            if (!content.has("settings")) {
                import.backupSettings.isVisible = false
            }
            MaterialAlertDialogBuilder(requireContext()).setTitle(R.string.backup_import)
                .setView(import.root)
                .setPositiveButton(R.string.backup_import) { _, _ ->
                    val profiles = import.backupConfigurations.isChecked
                    val rules = import.backupRules.isChecked
                    val settings = import.backupSettings.isChecked
                    val context = requireContext()
                    val binding = LayoutProgressBinding.inflate(layoutInflater)
                    binding.content.text = getString(R.string.backup_importing)
                    val dialog = AlertDialog.Builder(requireContext())
                        .setView(binding.root)
                        .setCancelable(false)
                        .show()
                    runOnDefaultDispatcher {
                        try {
                            val backup = BackupRestore.decode(content, profiles, rules, settings)
                            currentCoroutineContext().ensureActive()
                            SagerNet.stopService()
                            BackupRestore.apply(context.applicationContext, backup)
                            triggerFullRestart(context)
                        } catch (error: CancellationException) {
                            throw error
                        } catch (_: BackupRestore.InvalidBackup) {
                            invalid()
                        } catch (error: Exception) {
                            Logs.w("Backup restore failed (${error.javaClass.simpleName})")
                            onMainDispatcher { if (isAdded) alert(error.readableMessage).tryToShow() }
                        } finally {
                            withContext(NonCancellable + Dispatchers.Main) { dialog.dismiss() }
                        }
                    }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
    }

}
