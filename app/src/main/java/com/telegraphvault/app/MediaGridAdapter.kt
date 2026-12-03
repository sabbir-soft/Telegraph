package com.telegraphvault.app

import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import coil.load
import com.telegraphvault.app.databinding.ItemMediaTileBinding

class MediaGridAdapter(
    private val onSelectionChanged: (selectedCount: Int, totalCount: Int, unsavedCount: Int) -> Unit
) : RecyclerView.Adapter<MediaGridAdapter.TileViewHolder>() {

    private val items = mutableListOf<MediaItem>()
    private val selectedUrls = LinkedHashSet<String>()

    init {
        setHasStableIds(true)
    }

    override fun getItemId(position: Int): Long {
        return items[position].url.hashCode().toLong()
    }

    fun submitItems(newItems: List<MediaItem>) {
        items.clear()
        items.addAll(newItems)
        selectedUrls.clear()
        for (item in newItems) {
            selectedUrls.add(item.url)
        }
        notifyDataSetChanged()
        dispatchCounts()
    }

    fun refreshSavedFlags(checker: (String) -> Boolean) {
        var changed = false
        for (i in items.indices) {
            val cur = items[i]
            val nowSaved = checker(cur.url)
            if (cur.isAlreadySaved != nowSaved) {
                items[i] = cur.copy(isAlreadySaved = nowSaved)
                notifyItemChanged(i)
                changed = true
            }
        }
        if (changed) {
            dispatchCounts()
        }
    }

    fun selectAll() {
        selectedUrls.clear()
        for (item in items) selectedUrls.add(item.url)
        notifyDataSetChanged()
        dispatchCounts()
    }

    fun selectUnsavedOnly() {
        selectedUrls.clear()
        for (item in items) {
            if (!item.isAlreadySaved) selectedUrls.add(item.url)
        }
        notifyDataSetChanged()
        dispatchCounts()
    }

    fun clearSelection() {
        selectedUrls.clear()
        notifyDataSetChanged()
        dispatchCounts()
    }

    fun isAllSelected(): Boolean = items.isNotEmpty() && selectedUrls.size == items.size

    fun getSelectedItems(): List<MediaItem> = items.filter { selectedUrls.contains(it.url) }

    private fun dispatchCounts() {
        val unsaved = items.count { !it.isAlreadySaved }
        onSelectionChanged(selectedUrls.size, items.size, unsaved)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): TileViewHolder {
        val binding = ItemMediaTileBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return TileViewHolder(binding)
    }

    override fun onBindViewHolder(holder: TileViewHolder, position: Int) {
        val item = items[position]
        val isSelected = selectedUrls.contains(item.url)

        holder.binding.tvIndexBadge.text = "#${position + 1}"
        holder.binding.tvVideoBadge.visibility =
            if (item.type == MediaType.VIDEO) View.VISIBLE else View.GONE
        holder.binding.tvSavedBadge.visibility =
            if (item.isAlreadySaved) View.VISIBLE else View.GONE

        holder.binding.ivThumb.load(item.url) {
            crossfade(true)
            size(360)
        }

        holder.binding.ivThumb.alpha = if (isSelected) 1.0f else 0.38f
        holder.binding.viewSelectedStroke.visibility = if (isSelected) View.VISIBLE else View.GONE
        holder.binding.ivCheckMark.visibility = if (isSelected) View.VISIBLE else View.GONE

        holder.binding.root.setOnClickListener { view ->
            view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            if (selectedUrls.contains(item.url)) {
                selectedUrls.remove(item.url)
            } else {
                selectedUrls.add(item.url)
            }
            notifyItemChanged(position)
            dispatchCounts()
        }
    }

    override fun getItemCount(): Int = items.size

    class TileViewHolder(val binding: ItemMediaTileBinding) :
        RecyclerView.ViewHolder(binding.root)
}
