package io.nekohasekai.sagernet.appearance.ui

import android.content.Context
import android.content.Intent
import androidx.activity.result.contract.ActivityResultContracts

internal class LocalAppearanceDocument : ActivityResultContracts.OpenDocument() {
    override fun createIntent(context: Context, input: Array<String>): Intent =
        super.createIntent(context, input).putExtra(Intent.EXTRA_LOCAL_ONLY, true)
}

internal class LocalAppearanceExport : ActivityResultContracts.CreateDocument("application/zip") {
    override fun createIntent(context: Context, input: String): Intent =
        super.createIntent(context, input).putExtra(Intent.EXTRA_LOCAL_ONLY, true)
}
