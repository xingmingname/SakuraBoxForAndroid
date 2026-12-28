package io.nekohasekai.sagernet.ui.profile

import android.os.Bundle
import androidx.preference.EditTextPreference
import androidx.preference.ListPreference
import androidx.preference.PreferenceFragmentCompat
import io.nekohasekai.sagernet.Key
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.preference.EditTextPreferenceModifiers
import io.nekohasekai.sagernet.fmt.snell.SnellBean
import io.nekohasekai.sagernet.fmt.snell.SnellOptions
import io.nekohasekai.sagernet.ktx.applyDefaultValues
import io.nekohasekai.sagernet.ktx.boolean
import io.nekohasekai.sagernet.ktx.string
import io.nekohasekai.sagernet.ktx.stringToIntIfExists
import io.nekohasekai.sagernet.ktx.unwrapIPV6Host

class SnellSettingsActivity : ProfileSettingsActivity<SnellBean>() {
    override fun createEntity() = SnellBean().applyDefaultValues()

    private val cache = DataStore.profileCacheStore
    private var cachedPort by cache.stringToIntIfExists(Key.SERVER_PORT)
    private var cachedVersion by cache.stringToIntIfExists("snell.version")
    private var cachedPsk by cache.string("snell.psk")
    private var cachedUserKey by cache.string("snell.userkey")
    private var cachedReuse by cache.boolean("snell.reuse")
    private var cachedObfs by cache.string("snell.obfsMode")
    private var cachedHost by cache.string("snell.obfsHost")
    private var cachedMode by cache.string("snell.mode")

    override fun SnellBean.init() {
        DataStore.profileName = name
        DataStore.serverAddress = serverAddress
        cachedPort = serverPort
        cachedVersion = version
        cachedPsk = psk
        cachedUserKey = userkey
        cachedReuse = reuse
        DataStore.serverNetwork = network
        cachedObfs = obfsMode.lowercase().ifEmpty { "none" }
        cachedHost = obfsHost
        cachedMode = mode.ifEmpty { "default" }
    }

    override fun SnellBean.serialize() {
        name = DataStore.profileName
        serverAddress = DataStore.serverAddress.trim().unwrapIPV6Host()
        serverPort = cachedPort
        version = cachedVersion
        psk = cachedPsk
        userkey = cachedUserKey
        reuse = cachedReuse
        network = DataStore.serverNetwork
        // Keep omitted defaults and inactive fields for edits. Only the active version is emitted.
        if (cachedObfs != obfsMode.lowercase().ifEmpty { "none" }) obfsMode = cachedObfs
        obfsHost = cachedHost
        if (cachedMode != mode.ifEmpty { "default" }) mode = cachedMode
    }

    override fun validationError(bean: SnellBean): String? {
        fun invalid(label: Int) = getString(R.string.protocol_option_invalid, getString(label))
        return when (SnellOptions.validationError(bean)) {
            SnellOptions.Error.SERVER -> getString(R.string.invalid_server)
            SnellOptions.Error.PORT -> getString(R.string.snell_port_invalid)
            SnellOptions.Error.VERSION -> getString(R.string.snell_version_required)
            SnellOptions.Error.PSK -> getString(R.string.snell_psk_required)
            SnellOptions.Error.USERKEY -> getString(R.string.snell_userkey_too_long)
            SnellOptions.Error.NETWORK -> invalid(R.string.network)
            SnellOptions.Error.OBFS -> invalid(R.string.snell_obfs_mode)
            SnellOptions.Error.MODE -> invalid(R.string.snell_mode)
            null -> null
        }
    }

    override fun PreferenceFragmentCompat.createPreferences(savedInstanceState: Bundle?, rootKey: String?) {
        addPreferencesFromResource(R.xml.snell_preferences)
        findPreference<EditTextPreference>(Key.SERVER_PORT)!!.setOnBindEditTextListener(EditTextPreferenceModifiers.Port)
        val psk = findPreference<EditTextPreference>("snell.psk")!!
        psk.summaryProvider = PasswordSummaryProvider
        findPreference<EditTextPreference>("snell.userkey")!!.summaryProvider = PasswordSummaryProvider

        val version = findPreference<ListPreference>("snell.version")!!
        val obfs = findPreference<ListPreference>("snell.obfsMode")!!
        val host = findPreference<EditTextPreference>("snell.obfsHost")!!
        val mode = findPreference<ListPreference>("snell.mode")!!
        fun updateFields(selectedVersion: String?, selectedObfs: String?) {
            obfs.isVisible = selectedVersion == SnellOptions.V4.toString()
            host.isVisible = obfs.isVisible && (selectedObfs == "http" || selectedObfs == "tls")
            mode.isVisible = selectedVersion == SnellOptions.V6.toString()
            psk.dialogMessage = if (mode.isVisible) getString(R.string.snell_psk_v6_hint) else null
        }
        updateFields(version.value, obfs.value)
        version.setOnPreferenceChangeListener { _, value ->
            updateFields(value as String, obfs.value)
            true
        }
        obfs.setOnPreferenceChangeListener { _, value ->
            updateFields(version.value, value as String)
            true
        }
    }
}
