package com.example.drivesyncfix

import android.util.Log
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.example.drivesyncfix.databinding.ItemSourceFolderBinding

class SourceFolderAdapter(
    folders: List<SourceFolder>,
    statuses: Map<String, String>,
    private val onRemove: (SourceFolder) -> Unit
) : RecyclerView.Adapter<SourceFolderAdapter.ViewHolder>() {
    private val folders = folders.toMutableList()
    private var statuses: Map<String, String> = statuses

    class ViewHolder(val binding: ItemSourceFolderBinding) : RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder =
        ViewHolder(ItemSourceFolderBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun getItemCount(): Int = folders.size

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val folder = folders[position]
        holder.binding.tvSourceFolderName.text = folder.name
        holder.binding.tvSourceFolderStatus.text =
            statuses[folder.id] ?: "Access: Checking\n${folder.displayPath()}"
        holder.binding.btnRemoveSourceFolder.setOnClickListener { onRemove(folder) }
    }

    fun update(folders: List<SourceFolder>, statuses: Map<String, String>) {
        this.folders.clear()
        this.folders.addAll(folders)
        this.statuses = statuses
        Log.d("SourceFolderAdapter", "Adapter updated itemCount=$itemCount")
        notifyDataSetChanged()
    }
}
