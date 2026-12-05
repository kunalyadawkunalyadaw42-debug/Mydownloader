package com.example.mydownloader

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.SimpleItemAnimator
import com.example.mydownloader.databinding.FragmentQueueBinding
import com.example.mydownloader.databinding.ItemQueueDownloadBinding
import kotlinx.coroutines.launch

class QueueFragment : Fragment() {

    private var _binding: FragmentQueueBinding? = null
    private val binding get() = _binding!!

    private lateinit var adapter: QueueAdapter

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentQueueBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        adapter = QueueAdapter(
            onPauseResume = { item -> handlePauseResume(item) },
            onCancel = { item -> handleCancel(item) }
        )

        binding.recyclerViewQueue.layoutManager = LinearLayoutManager(requireContext())
        binding.recyclerViewQueue.adapter = adapter
        (binding.recyclerViewQueue.itemAnimator as? SimpleItemAnimator)?.supportsChangeAnimations = false

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                DownloadRepository.queueFlow.collect { items ->
                    adapter.submitList(items)
                    val isEmpty = items.isEmpty()
                    binding.emptyStateQueue.visibility = if (isEmpty) View.VISIBLE else View.GONE
                    binding.recyclerViewQueue.visibility = if (isEmpty) View.GONE else View.VISIBLE
                }
            }
        }
    }

    private fun handlePauseResume(item: DownloadItem) {
        val action = when (item.status) {
            DownloadStatus.DOWNLOADING, DownloadStatus.QUEUED -> DownloadService.ACTION_PAUSE
            DownloadStatus.PAUSED, DownloadStatus.FAILED -> DownloadService.ACTION_RESUME
            DownloadStatus.COMPLETED -> return
        }
        val intent = Intent(requireContext(), DownloadService::class.java).apply {
            this.action = action
            putExtra(DownloadService.EXTRA_ITEM_ID, item.id)
        }
        if (action == DownloadService.ACTION_RESUME) {
            ContextCompat.startForegroundService(requireContext(), intent)
        } else {
            requireContext().startService(intent)
        }
    }

    private fun handleCancel(item: DownloadItem) {
        if (item.status == DownloadStatus.DOWNLOADING || item.status == DownloadStatus.QUEUED) {
            val intent = Intent(requireContext(), DownloadService::class.java).apply {
                action = DownloadService.ACTION_CANCEL
                putExtra(DownloadService.EXTRA_ITEM_ID, item.id)
            }
            requireContext().startService(intent)
        } else {
            DownloadRepository.removeFromQueue(item.id)
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    private class QueueAdapter(
        private val onPauseResume: (DownloadItem) -> Unit,
        private val onCancel: (DownloadItem) -> Unit
    ) : ListAdapter<DownloadItem, QueueAdapter.ViewHolder>(DiffCallback) {

        object DiffCallback : DiffUtil.ItemCallback<DownloadItem>() {
            override fun areItemsTheSame(oldItem: DownloadItem, newItem: DownloadItem): Boolean =
                oldItem.id == newItem.id

            override fun areContentsTheSame(oldItem: DownloadItem, newItem: DownloadItem): Boolean =
                oldItem == newItem
        }

        inner class ViewHolder(val b: ItemQueueDownloadBinding) : RecyclerView.ViewHolder(b.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
            val binding = ItemQueueDownloadBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            return ViewHolder(binding)
        }

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            val item = getItem(position)
            val b = holder.b
            val ctx = holder.itemView.context

            b.tvTypeBadge.text = FormatUtils.badgeLabel(item.category, item.fileName)
            b.tvFileName.text = item.fileName

            val hasTotal = item.totalBytes > 0L
            val percent = if (hasTotal) {
                ((item.downloadedBytes * 100L) / item.totalBytes).toInt().coerceIn(0, 100)
            } else {
                0
            }

            b.progressBar.isIndeterminate = item.status == DownloadStatus.DOWNLOADING && !hasTotal
            if (!b.progressBar.isIndeterminate) {
                b.progressBar.progress = percent
            }
            b.tvPercent.text = if (hasTotal) "$percent%" else "..."

            val downloadedStr = FormatUtils.formatBytes(item.downloadedBytes)
            val totalStr = if (hasTotal) FormatUtils.formatBytes(item.totalBytes) else "Unknown"
            b.tvSizeInfo.text = "$downloadedStr / $totalStr"

            when (item.status) {
                DownloadStatus.DOWNLOADING -> {
                    b.tvSpeedOrStatus.text = item.statusDetail?.takeIf { it.isNotBlank() }
                        ?: FormatUtils.formatSpeed(item.speedBytesPerSec)
                    b.tvSpeedOrStatus.setTextColor(ContextCompat.getColor(ctx, R.color.app_accent))
                    b.btnPauseResume.text = "Pause"
                    b.btnPauseResume.setIconResource(R.drawable.ic_pause)
                }
                DownloadStatus.QUEUED -> {
                    b.tvSpeedOrStatus.text = "Queued"
                    b.tvSpeedOrStatus.setTextColor(ContextCompat.getColor(ctx, R.color.app_text_secondary))
                    b.btnPauseResume.text = "Pause"
                    b.btnPauseResume.setIconResource(R.drawable.ic_pause)
                }
                DownloadStatus.PAUSED -> {
                    b.tvSpeedOrStatus.text = "Paused"
                    b.tvSpeedOrStatus.setTextColor(ContextCompat.getColor(ctx, R.color.app_text_secondary))
                    b.btnPauseResume.text = "Resume"
                    b.btnPauseResume.setIconResource(R.drawable.ic_play)
                }
                DownloadStatus.FAILED -> {
                    b.tvSpeedOrStatus.text = item.errorMessage ?: "Failed"
                    b.tvSpeedOrStatus.setTextColor(ContextCompat.getColor(ctx, R.color.app_danger))
                    b.btnPauseResume.text = "Retry"
                    b.btnPauseResume.setIconResource(R.drawable.ic_refresh)
                }
                DownloadStatus.COMPLETED -> {
                    b.tvSpeedOrStatus.text = "Completed"
                }
            }

            b.btnPauseResume.setOnClickListener { onPauseResume(item) }
            b.btnCancel.setOnClickListener { onCancel(item) }
        }
    }
}
