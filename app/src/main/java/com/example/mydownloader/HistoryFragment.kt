package com.example.mydownloader

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.example.mydownloader.databinding.FragmentHistoryBinding
import com.example.mydownloader.databinding.ItemHistoryDownloadBinding
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class HistoryFragment : Fragment() {

    private var _binding: FragmentHistoryBinding? = null
    private val binding get() = _binding!!

    private lateinit var adapter: HistoryAdapter
    private var currentFilter: FileCategory? = null
    private var latestItems: List<DownloadItem> = emptyList()

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentHistoryBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        adapter = HistoryAdapter(
            onOpen = { item -> openOrInstallItem(item) },
            onShare = { item -> shareItem(item) },
            onDelete = { item -> confirmDelete(item) }
        )

        binding.recyclerViewHistory.layoutManager = LinearLayoutManager(requireContext())
        binding.recyclerViewHistory.adapter = adapter

        binding.chipGroupFilter.setOnCheckedStateChangeListener { _, checkedIds ->
            currentFilter = when (checkedIds.firstOrNull()) {
                R.id.chipVideo -> FileCategory.VIDEO
                R.id.chipAudio -> FileCategory.AUDIO
                R.id.chipDocs -> FileCategory.DOCS
                R.id.chipApk -> FileCategory.APK
                else -> null
            }
            applyFilter()
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                DownloadRepository.historyFlow.collect { items ->
                    latestItems = items
                    applyFilter()
                }
            }
        }
    }

    private fun applyFilter() {
        val filtered = if (currentFilter == null) {
            latestItems
        } else {
            latestItems.filter { it.category == currentFilter }
        }
        adapter.submitList(filtered)
        val isEmpty = filtered.isEmpty()
        binding.emptyStateHistory.visibility = if (isEmpty) View.VISIBLE else View.GONE
        binding.recyclerViewHistory.visibility = if (isEmpty) View.GONE else View.VISIBLE
    }

    private fun openOrInstallItem(item: DownloadItem) {
        val uriString = item.savedUriString
        if (uriString.isNullOrBlank() || !StorageHelper.fileExists(requireContext(), uriString)) {
            Toast.makeText(requireContext(), "File no longer exists on storage", Toast.LENGTH_SHORT).show()
            return
        }
        val uri = Uri.parse(uriString)
        val mime = FormatUtils.guessMimeType(item.fileName, item.mimeType)

        if (item.category == FileCategory.APK && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            if (!requireContext().packageManager.canRequestPackageInstalls()) {
                AlertDialog.Builder(requireContext())
                    .setTitle("Allow App Installs")
                    .setMessage("To install APK files, please allow \"My Downloader\" to install unknown apps.")
                    .setPositiveButton("Settings") { _, _ ->
                        val permIntent = Intent(
                            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            Uri.parse("package:${requireContext().packageName}")
                        )
                        startActivity(permIntent)
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
                return
            }
        }

        val viewIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching {
            startActivity(Intent.createChooser(viewIntent, "Open ${item.fileName}"))
        }.onFailure {
            Toast.makeText(requireContext(), "No app found to open this file", Toast.LENGTH_SHORT).show()
        }
    }

    private fun shareItem(item: DownloadItem) {
        val uriString = item.savedUriString
        if (uriString.isNullOrBlank() || !StorageHelper.fileExists(requireContext(), uriString)) {
            Toast.makeText(requireContext(), "File no longer exists on storage", Toast.LENGTH_SHORT).show()
            return
        }
        val uri = Uri.parse(uriString)
        val mime = FormatUtils.guessMimeType(item.fileName, item.mimeType)
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = mime
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, item.fileName)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching {
            startActivity(Intent.createChooser(shareIntent, "Share ${item.fileName}"))
        }.onFailure {
            Toast.makeText(requireContext(), "Unable to share file", Toast.LENGTH_SHORT).show()
        }
    }

    private fun confirmDelete(item: DownloadItem) {
        AlertDialog.Builder(requireContext())
            .setTitle("Delete Download")
            .setMessage("Remove \"${item.fileName}\" from history and delete the downloaded file?")
            .setPositiveButton("Delete") { _, _ ->
                DownloadRepository.removeFromHistory(item.id, deleteUnderlyingFile = true)
            }
            .setNegativeButton("History Only") { _, _ ->
                DownloadRepository.removeFromHistory(item.id, deleteUnderlyingFile = false)
            }
            .setNeutralButton("Cancel", null)
            .show()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    private class HistoryAdapter(
        private val onOpen: (DownloadItem) -> Unit,
        private val onShare: (DownloadItem) -> Unit,
        private val onDelete: (DownloadItem) -> Unit
    ) : ListAdapter<DownloadItem, HistoryAdapter.ViewHolder>(DiffCallback) {

        private val dateFormat = SimpleDateFormat("MMM dd, yyyy • HH:mm", Locale.getDefault())

        object DiffCallback : DiffUtil.ItemCallback<DownloadItem>() {
            override fun areItemsTheSame(oldItem: DownloadItem, newItem: DownloadItem): Boolean =
                oldItem.id == newItem.id

            override fun areContentsTheSame(oldItem: DownloadItem, newItem: DownloadItem): Boolean =
                oldItem == newItem
        }

        inner class ViewHolder(val b: ItemHistoryDownloadBinding) : RecyclerView.ViewHolder(b.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
            val binding = ItemHistoryDownloadBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            return ViewHolder(binding)
        }

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            val item = getItem(position)
            val b = holder.b
            b.tvHistoryBadge.text = FormatUtils.badgeLabel(item.category, item.fileName)
            b.tvHistoryFileName.text = item.fileName
            val sizeStr = FormatUtils.formatBytes(item.totalBytes)
            val dateStr = dateFormat.format(Date(item.completedAt.takeIf { it > 0 } ?: item.createdAt))
            b.tvHistoryMeta.text = "$sizeStr • $dateStr"

            b.btnOpenFile.text = if (item.category == FileCategory.APK) "Install" else "Open"
            b.btnOpenFile.setOnClickListener { onOpen(item) }
            b.btnShareFile.setOnClickListener { onShare(item) }
            b.btnDeleteHistory.setOnClickListener { onDelete(item) }
        }
    }
}
