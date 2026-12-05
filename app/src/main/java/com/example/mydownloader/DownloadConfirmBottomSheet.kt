package com.example.mydownloader

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.example.mydownloader.databinding.DialogDownloadConfirmBinding
import com.example.mydownloader.databinding.ItemDownloadCandidateBinding
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken

class DownloadConfirmBottomSheet : BottomSheetDialogFragment() {

    interface HostListener {
        fun onDownloadQueued(item: DownloadItem)
    }

    private var _binding: DialogDownloadConfirmBinding? = null
    private val binding get() = _binding!!

    private var candidates: List<DownloadCandidate> = emptyList()
    private var selectedIndex: Int = 0
    private var userAgent: String = FormatUtils.MOBILE_USER_AGENT

    companion object {
        private const val ARG_CANDIDATES_JSON = "arg_candidates_json"
        private const val ARG_TITLE = "arg_title"
        private const val ARG_USER_AGENT = "arg_user_agent"

        fun newInstance(
            candidates: List<DownloadCandidate>,
            title: String = "Ready to Download",
            userAgent: String = FormatUtils.MOBILE_USER_AGENT
        ): DownloadConfirmBottomSheet {
            return DownloadConfirmBottomSheet().apply {
                arguments = Bundle().apply {
                    putString(ARG_CANDIDATES_JSON, Gson().toJson(candidates))
                    putString(ARG_TITLE, title)
                    putString(ARG_USER_AGENT, userAgent)
                }
            }
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = DialogDownloadConfirmBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        val json = arguments?.getString(ARG_CANDIDATES_JSON).orEmpty()
        val type = object : TypeToken<List<DownloadCandidate>>() {}.type
        candidates = runCatching { Gson().fromJson<List<DownloadCandidate>>(json, type) }.getOrNull().orEmpty()
        userAgent = arguments?.getString(ARG_USER_AGENT) ?: FormatUtils.MOBILE_USER_AGENT

        if (candidates.isEmpty()) {
            dismiss()
            return
        }

        val title = arguments?.getString(ARG_TITLE) ?: "Ready to Download"
        binding.tvSheetTitle.text = title

        val first = candidates.first()
        binding.etFileName.setText(first.fileName)
        updateSubtitle(first)

        binding.tvSaveLocation.text = StorageHelper.getSaveLocationLabel(requireContext())
        val freeBytes = StorageHelper.getAvailableSpaceBytes(requireContext())
        binding.tvFreeSpace.text = "Free space: ${FormatUtils.formatBytes(freeBytes)}"

        if (candidates.size > 1) {
            binding.tvSelectorHeader.visibility = View.VISIBLE
            binding.tvSelectorHeader.text = "Detected Media / Files (${candidates.size})"
            binding.rvCandidates.visibility = View.VISIBLE
            binding.rvCandidates.layoutManager = LinearLayoutManager(requireContext())
            lateinit var adapter: CandidateAdapter
            adapter = CandidateAdapter(candidates) { position ->
                selectedIndex = position
                val chosen = candidates[position]
                binding.etFileName.setText(chosen.fileName)
                updateSubtitle(chosen)
                adapter.setSelected(position)
            }
            binding.rvCandidates.adapter = adapter
        }

        binding.btnDownload.setOnClickListener {
            val chosen = candidates.getOrElse(selectedIndex) { candidates.first() }
            val customName = binding.etFileName.text?.toString()?.trim().orEmpty()
            val finalName = FormatUtils.sanitizeFileName(customName.ifBlank { chosen.fileName })

            val queuedItem = DownloadRepository.enqueue(
                url = chosen.url,
                fileName = finalName,
                mimeType = chosen.mimeType,
                totalBytes = chosen.sizeBytes,
                referer = chosen.referer,
                userAgent = userAgent
            )

            val serviceIntent = Intent(requireContext(), DownloadService::class.java).apply {
                action = DownloadService.ACTION_START
                putExtra(DownloadService.EXTRA_ITEM_ID, queuedItem.id)
            }
            ContextCompat.startForegroundService(requireContext(), serviceIntent)

            (parentFragment as? HostListener ?: activity as? HostListener)?.onDownloadQueued(queuedItem)
            dismiss()
        }
    }

    private fun updateSubtitle(candidate: DownloadCandidate) {
        val category = FormatUtils.inferCategory(candidate.fileName, candidate.mimeType)
        val badge = FormatUtils.badgeLabel(category, candidate.fileName)
        val sizeText = if (candidate.sizeBytes > 0) FormatUtils.formatBytes(candidate.sizeBytes) else "Unknown size"
        binding.tvSheetSubtitle.text = "$badge • $sizeText"
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    private inner class CandidateAdapter(
        private val items: List<DownloadCandidate>,
        private val onClick: (Int) -> Unit
    ) : RecyclerView.Adapter<CandidateAdapter.ViewHolder>() {

        private var selectedPos = 0

        fun setSelected(pos: Int) {
            val prev = selectedPos
            selectedPos = pos
            notifyItemChanged(prev)
            notifyItemChanged(pos)
        }

        inner class ViewHolder(val itemBinding: ItemDownloadCandidateBinding) :
            RecyclerView.ViewHolder(itemBinding.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
            val b = ItemDownloadCandidateBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            return ViewHolder(b)
        }

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            val candidate = items[position]
            val cat = FormatUtils.inferCategory(candidate.fileName, candidate.mimeType)
            holder.itemBinding.tvCandidateBadge.text = FormatUtils.badgeLabel(cat, candidate.fileName)
            holder.itemBinding.tvCandidateName.text = candidate.fileName
            val sizeStr = if (candidate.sizeBytes > 0) FormatUtils.formatBytes(candidate.sizeBytes) else "Stream / File"
            val host = runCatching { android.net.Uri.parse(candidate.url).host.orEmpty() }.getOrDefault("")
            holder.itemBinding.tvCandidateMeta.text = if (host.isNotBlank()) "$sizeStr • $host" else sizeStr
            holder.itemBinding.rbCandidateSelected.isChecked = position == selectedPos

            val borderColor = ContextCompat.getColor(
                holder.itemView.context,
                if (position == selectedPos) R.color.app_accent else R.color.app_border
            )
            holder.itemBinding.cardCandidate.strokeColor = borderColor
            holder.itemBinding.cardCandidate.setOnClickListener { onClick(position) }
        }

        override fun getItemCount(): Int = items.size
    }
}
