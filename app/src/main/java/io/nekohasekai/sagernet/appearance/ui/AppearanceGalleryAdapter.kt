package io.nekohasekai.sagernet.appearance.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.R as MaterialR
import com.google.android.material.color.MaterialColors
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.appearance.AppearanceProfile
import io.nekohasekai.sagernet.databinding.LayoutAppearanceTileBinding

internal data class ThemeTile(
    val profile: AppearanceProfile?,
    val active: Boolean = false,
    val day: Boolean = false,
    val night: Boolean = false,
)

internal class AppearanceGalleryAdapter(
    private val choose: (AppearanceProfile?) -> Unit,
    private val actions: (View, AppearanceProfile) -> Unit,
) : ListAdapter<ThemeTile, AppearanceGalleryAdapter.Holder>(TileDiff) {
    init {
        stateRestorationPolicy = StateRestorationPolicy.PREVENT_WHEN_EMPTY
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
        Holder(LayoutAppearanceTileBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: Holder, position: Int) = holder.bind(getItem(position))

    inner class Holder(private val views: LayoutAppearanceTileBinding) : RecyclerView.ViewHolder(views.root) {
        private val accent = MaterialColors.getColor(itemView, MaterialR.attr.colorPrimary)
        private val outline = MaterialColors.layer(itemView, MaterialR.attr.colorSurface, MaterialR.attr.colorOnSurface, 0.24f)

        fun bind(tile: ThemeTile) = with(views) {
            val context = root.context
            val profile = tile.profile
            val marked = tile.active || tile.day || tile.night
            root.strokeColor = if (marked) accent else outline
            root.strokeWidth = when {
                profile == null -> 0
                marked -> context.appearanceDp(2)
                else -> context.appearanceDp(1)
            }
            tileContent.setBackgroundResource(if (profile == null) R.drawable.appearance_dashed else 0)
            tilePreview.isVisible = profile != null
            tileAdd.isVisible = profile == null
            tilePreview.bind(profile)
            val name = profile?.name ?: context.getString(R.string.appearance_create)
            tileTitle.text = name
            tileActive.isVisible = tile.active
            tileDay.isVisible = tile.day
            tileNight.isVisible = tile.night
            root.contentDescription = buildList {
                add(name)
                if (tile.active) add(context.getString(R.string.appearance_current_theme))
                if (tile.day) add(context.getString(R.string.appearance_day_theme))
                if (tile.night) add(context.getString(R.string.appearance_night_theme))
            }.joinToString(" · ")
            root.setOnClickListener { choose(profile) }
            root.setOnLongClickListener(if (profile == null) null else View.OnLongClickListener {
                actions(it, profile)
                true
            })
            root.isLongClickable = profile != null
            if (profile == null) {
                ViewCompat.removeAccessibilityAction(root, AccessibilityActionCompat.ACTION_LONG_CLICK.id)
            } else {
                ViewCompat.replaceAccessibilityAction(
                    root, AccessibilityActionCompat.ACTION_LONG_CLICK, context.getString(R.string.appearance_actions, name),
                ) { view, _ -> view.performLongClick() }
            }
        }
    }

    private object TileDiff : DiffUtil.ItemCallback<ThemeTile>() {
        override fun areItemsTheSame(old: ThemeTile, new: ThemeTile) = old.profile?.id == new.profile?.id
        override fun areContentsTheSame(old: ThemeTile, new: ThemeTile) = old == new
    }
}
