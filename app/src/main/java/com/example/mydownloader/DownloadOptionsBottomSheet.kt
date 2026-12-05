package com.example.mydownloader

import android.content.Intent
import android.graphics.BitmapFactory
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.example.mydownloader.databinding.BottomSheetDownloadOptionsBinding
import com.example.mydownloader.databinding.ItemDownloadOptionGridBinding
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.gson.Gson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.util.Locale

class DownloadOptionsBottomSheet : BottomSheetDialogFragment() {

    interface HostListener {
        fun onDownloadQueued(item: DownloadItem)
    }

    private var _binding: BottomSheetDownloadOptionsBinding? = null
    private val binding get() = _binding!!

    private lateinit var fileInfo: FileInfo
    private var userAgent: String = FormatUtils.MOBILE_USER_AGENT
    private var selectedCandidate: DownloadCandidate? = null
    private var lastAutoSetFileName: String? = null

    private lateinit var musicAdapter: GridOptionAdapter
    private lateinit var videoAdapter: GridOptionAdapter
    private lateinit var fileAdapter: GridOptionAdapter

    companion object {
        private const val ARG_FILE_INFO_JSON = "arg_file_info_json"
        private const val ARG_USER_AGENT = "arg_user_agent"

        fun newInstance(
            fileInfo: FileInfo,
            userAgent: String = FormatUtils.MOBILE_USER_AGENT
        ): DownloadOptionsBottomSheet {
            return DownloadOptionsBottomSheet().apply {
                arguments = Bundle().apply {
                    putString(ARG_FILE_INFO_JSON, Gson().toJson(fileInfo))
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
        _binding = BottomSheetDownloadOptionsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        val baseBottomPadding = binding.stickyFooterContainer.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(binding.stickyFooterContainer) { footer, insets ->
            val bottomInset = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime()
            ).bottom
            footer.setPadding(
                footer.paddingLeft,
                footer.paddingTop,
                footer.paddingRight,
                baseBottomPadding + bottomInset
            )
            insets
        }

        val json = arguments?.getString(ARG_FILE_INFO_JSON).orEmpty()
        val parsed = runCatching { Gson().fromJson(json, FileInfo::class.java) }.getOrNull()
        userAgent = arguments?.getString(ARG_USER_AGENT) ?: FormatUtils.MOBILE_USER_AGENT

        if (parsed == null || parsed.candidates.isEmpty()) {
            dismiss()
            return
        }
        fileInfo = parsed

        binding.tvMediaTitle.text = fileInfo.title.ifBlank { fileInfo.fileName }
        val host = runCatching { android.net.Uri.parse(fileInfo.sourceUrl).host.orEmpty() }.getOrDefault("")
        val durationStr = FormatUtils.formatDuration(fileInfo.durationSeconds)
        val optionCount = fileInfo.candidates.size
        binding.tvMediaSubtitle.text = buildString {
            if (host.isNotBlank()) append(host)
            if (durationStr.isNotBlank()) {
                if (isNotEmpty()) append(" • ")
                append(durationStr)
            }
            if (isNotEmpty()) append(" • ")
            append(if (optionCount == 1) "1 option found" else "$optionCount real options found")
        }

        loadThumbnailIfAvailable(
            fileInfo.thumbnailUrl
                ?: fileInfo.candidates.firstOrNull { it.mimeType.startsWith("image/", ignoreCase = true) }?.url
        )

        binding.tvOptionSaveLocation.text = StorageHelper.getSaveLocationLabel(requireContext())
        val freeBytes = StorageHelper.getAvailableSpaceBytes(requireContext())
        binding.tvOptionFreeSpace.text = "Free space: ${FormatUtils.formatBytes(freeBytes)}"

        setupDualSectionPickers()

        binding.btnDownloadSelected.setOnClickListener {
            val chosen = selectedCandidate ?: fileInfo.candidates.first()
            val rawName = binding.etOptionFileName.text?.toString()?.trim().orEmpty()
            val finalName = FormatUtils.sanitizeFileName(rawName.ifBlank { chosen.fileName })

            val queued = DownloadRepository.enqueue(
                url = chosen.url,
                fileName = finalName,
                mimeType = chosen.mimeType,
                totalBytes = chosen.sizeBytes,
                referer = chosen.referer ?: fileInfo.sourceUrl,
                userAgent = chosen.userAgent ?: userAgent,
                cookie = chosen.cookie,
                isHls = chosen.isHls,
                pairedAudioUrl = chosen.pairedAudioUrl,
                extractAudioFromVideo = chosen.extractAudioFromVideo,
                convertToMp3 = chosen.convertToMp3,
                mp3Bitrate = chosen.mp3Bitrate
            )

            val serviceIntent = Intent(requireContext(), DownloadService::class.java).apply {
                action = DownloadService.ACTION_START
                putExtra(DownloadService.EXTRA_ITEM_ID, queued.id)
            }
            ContextCompat.startForegroundService(requireContext(), serviceIntent)

            (parentFragment as? HostListener ?: activity as? HostListener)?.onDownloadQueued(queued)
            dismiss()
        }
    }

    override fun onStart() {
        super.onStart()
        val sheetDialog = dialog as? BottomSheetDialog ?: return
        val bottomSheet = sheetDialog.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
            ?: return

        val screenWidth = resources.displayMetrics.widthPixels
        val maxSheetHeight = (resources.displayMetrics.heightPixels * 0.88).toInt()

        val behavior = BottomSheetBehavior.from(bottomSheet)
        behavior.state = BottomSheetBehavior.STATE_EXPANDED
        behavior.skipCollapsed = true
        behavior.maxHeight = maxSheetHeight

        // Measure natural height of Header + ScrollContent + StickyFooter so short lists wrap snugly
        // and long lists cap at 88% height while keeping the middle NestedScrollView scrollable.
        binding.bottomSheetRoot.post {
            if (_binding == null) return@post
            val horizontalPad = binding.bottomSheetRoot.paddingLeft + binding.bottomSheetRoot.paddingRight
            val innerWidthSpec = View.MeasureSpec.makeMeasureSpec(
                (screenWidth - horizontalPad).coerceAtLeast(1),
                View.MeasureSpec.EXACTLY
            )
            val unspecifiedSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)

            binding.headerContainer.measure(innerWidthSpec, unspecifiedSpec)
            binding.optionsContentContainer.measure(innerWidthSpec, unspecifiedSpec)
            binding.stickyFooterContainer.measure(innerWidthSpec, unspecifiedSpec)

            val naturalHeight = binding.bottomSheetRoot.paddingTop +
                binding.bottomSheetRoot.paddingBottom +
                binding.headerContainer.measuredHeight +
                binding.optionsContentContainer.measuredHeight +
                binding.stickyFooterContainer.measuredHeight

            val targetHeight = naturalHeight.coerceAtMost(maxSheetHeight)
            binding.bottomSheetRoot.layoutParams = binding.bottomSheetRoot.layoutParams.apply {
                height = targetHeight
            }
            bottomSheet.layoutParams = bottomSheet.layoutParams.apply {
                height = targetHeight
            }
            behavior.state = BottomSheetBehavior.STATE_EXPANDED
        }
    }

    private fun setupDualSectionPickers() {
        val musicList = fileInfo.musicOptions
        val videoList = fileInfo.videoOptions
        val fileList = fileInfo.fileOptions

        musicAdapter = GridOptionAdapter { selectCandidate(it) }
        videoAdapter = GridOptionAdapter { selectCandidate(it) }
        fileAdapter = GridOptionAdapter { selectCandidate(it) }

        if (musicList.isNotEmpty()) {
            binding.tvSectionMusic.visibility = View.VISIBLE
            binding.rvMusicOptions.visibility = View.VISIBLE
            binding.rvMusicOptions.layoutManager = GridLayoutManager(requireContext(), 2)
            binding.rvMusicOptions.adapter = musicAdapter
        }

        if (videoList.isNotEmpty()) {
            binding.tvSectionVideo.visibility = View.VISIBLE
            binding.rvVideoOptions.visibility = View.VISIBLE
            binding.rvVideoOptions.layoutManager = GridLayoutManager(requireContext(), 2)
            binding.rvVideoOptions.adapter = videoAdapter
        }

        if (fileList.isNotEmpty()) {
            binding.tvSectionFile.visibility = View.VISIBLE
            binding.rvFileOptions.visibility = View.VISIBLE
            binding.rvFileOptions.layoutManager = GridLayoutManager(requireContext(), if (fileList.size > 1) 2 else 1)
            binding.rvFileOptions.adapter = fileAdapter
        }

        val defaultSelection = videoList.firstOrNull()
            ?: musicList.firstOrNull()
            ?: fileList.firstOrNull()
            ?: fileInfo.candidates.first()

        musicAdapter.submit(musicList, defaultSelection)
        videoAdapter.submit(videoList, defaultSelection)
        fileAdapter.submit(fileList, defaultSelection)
        selectCandidate(defaultSelection)
    }

    private fun selectCandidate(candidate: DownloadCandidate) {
        selectedCandidate = candidate
        val currentText = binding.etOptionFileName.text?.toString()?.trim().orEmpty()
        val chosenExt = candidate.fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)

        val updatedFileName = if (currentText.isBlank() || currentText == lastAutoSetFileName) {
            candidate.fileName
        } else if (chosenExt.isNotBlank()) {
            LinkAnalyzer.replaceExtensionWith(currentText, chosenExt)
        } else {
            currentText
        }

        lastAutoSetFileName = updatedFileName
        binding.etOptionFileName.setText(updatedFileName)

        musicAdapter.setSelectedCandidate(candidate)
        videoAdapter.setSelectedCandidate(candidate)
        fileAdapter.setSelectedCandidate(candidate)
    }

    private fun loadThumbnailIfAvailable(thumbUrl: String?) {
        if (thumbUrl.isNullOrBlank()) return
        viewLifecycleOwner.lifecycleScope.launch {
            val bitmap = withContext(Dispatchers.IO) {
                runCatching {
                    val req = Request.Builder()
                        .url(thumbUrl)
                        .header("User-Agent", FormatUtils.MOBILE_USER_AGENT)
                        .build()
                    LinkAnalyzer.defaultClient().newCall(req).execute().use { res ->
                        if (!res.isSuccessful) return@use null
                        res.body?.byteStream()?.use { BitmapFactory.decodeStream(it) }
                    }
                }.getOrNull()
            }
            if (_binding != null && bitmap != null) {
                binding.ivPreviewThumb.setPadding(0, 0, 0, 0)
                binding.ivPreviewThumb.imageTintList = null
                binding.ivPreviewThumb.scaleType = ImageView.ScaleType.CENTER_CROP
                binding.ivPreviewThumb.setImageBitmap(bitmap)
            }
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    private class GridOptionAdapter(
        private val onSelect: (DownloadCandidate) -> Unit
    ) : RecyclerView.Adapter<GridOptionAdapter.ViewHolder>() {

        private var items: List<DownloadCandidate> = emptyList()
        private var selectedCandidate: DownloadCandidate? = null

        fun submit(newItems: List<DownloadCandidate>, selected: DownloadCandidate?) {
            items = newItems
            this.selectedCandidate = selected
            notifyDataSetChanged()
        }

        fun setSelectedCandidate(candidate: DownloadCandidate) {
            selectedCandidate = candidate
            notifyDataSetChanged()
        }

        inner class ViewHolder(val b: ItemDownloadOptionGridBinding) : RecyclerView.ViewHolder(b.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
            val binding = ItemDownloadOptionGridBinding.inflate(
                LayoutInflater.from(parent.context),
                parent,
                false
            )
            return ViewHolder(binding)
        }

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            val item = items[position]
            val b = holder.b
            val ctx = holder.itemView.context

            val sel = selectedCandidate
            val isSelected = sel != null &&
                item.url == sel.url &&
                item.extractAudioFromVideo == sel.extractAudioFromVideo &&
                item.convertToMp3 == sel.convertToMp3 &&
                item.mp3Bitrate == sel.mp3Bitrate &&
                item.qualityLabel == sel.qualityLabel

            val ext = item.fileName.substringAfterLast('.', "").uppercase(Locale.ROOT)
            val baseQuality = item.qualityLabel?.takeIf { it.isNotBlank() }
                ?: FormatUtils.badgeLabel(FormatUtils.inferCategory(item.fileName, item.mimeType), item.fileName)

            val displayTitle = if (ext.isNotBlank() && !baseQuality.contains(ext, ignoreCase = true)) {
                "$baseQuality ($ext)"
            } else {
                baseQuality
            }
            b.tvGridQualityFormat.text = displayTitle

            b.tvGridSize.text = when {
                item.sizeBytes > 0L && item.isSizeEstimated -> "~${FormatUtils.formatBytes(item.sizeBytes)}"
                item.sizeBytes > 0L -> FormatUtils.formatBytes(item.sizeBytes)
                item.isHls -> "Stream"
                else -> "Unknown"
            }

            b.tvGridTag.text = when {
                item.convertToMp3 -> if (item.extractAudioFromVideo) "Extract + MP3" else "Audio MP3"
                item.extractAudioFromVideo -> "Extract M4A"
                !item.pairedAudioUrl.isNullOrBlank() -> "HD + Audio"
                item.isVideoOnly -> "No Audio"
                item.isHls -> "HLS"
                else -> ""
            }

            b.rbGridSelected.isChecked = isSelected
            b.cardGridOption.strokeColor = ContextCompat.getColor(
                ctx,
                if (isSelected) R.color.app_accent else R.color.app_border
            )
            val density = ctx.resources.displayMetrics.density
            b.cardGridOption.strokeWidth = ((if (isSelected) 2 else 1) * density).toInt()
            b.cardGridOption.setOnClickListener { onSelect(item) }
        }

        override fun getItemCount(): Int = items.size
    }
}
