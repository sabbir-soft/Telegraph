package com.telegraphvault.app

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.telegraphvault.app.databinding.ItemHistoryRowBinding
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class HistoryAdapter(
    private val onReloadClick: (AlbumHistoryRecord) -> Unit
) : RecyclerView.Adapter<HistoryAdapter.HistoryViewHolder>() {

    private val records = mutableListOf<AlbumHistoryRecord>()
    private val dateFmt = SimpleDateFormat("dd MMM, hh:mm a", Locale.US)

    fun submitList(newRecords: List<AlbumHistoryRecord>) {
        records.clear()
        records.addAll(newRecords)
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): HistoryViewHolder {
        val binding = ItemHistoryRowBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return HistoryViewHolder(binding)
    }

    override fun onBindViewHolder(holder: HistoryViewHolder, position: Int) {
        val rec = records[position]
        holder.binding.tvHistoryTitle.text = rec.folderName
        holder.binding.tvHistoryMeta.text =
            "${rec.savedCount}/${rec.totalItems} ফাইল • DCIM/Telegraph/${rec.folderName} • ${dateFmt.format(Date(rec.timestampMs))}"
        holder.binding.btnReloadAlbum.setOnClickListener {
            onReloadClick(rec)
        }
    }

    override fun getItemCount(): Int = records.size

    class HistoryViewHolder(val binding: ItemHistoryRowBinding) :
        RecyclerView.ViewHolder(binding.root)
}
