package com.example.mydownloader

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.Toast
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.example.mydownloader.databinding.FragmentHomeBinding
import kotlinx.coroutines.launch

class HomeFragment : Fragment() {

    private var _binding: FragmentHomeBinding? = null
    private val binding get() = _binding!!

    private var dismissedClipboardUrl: String? = null
    private var pendingSharedUrl: String? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentHomeBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        binding.etUrl.doAfterTextChanged { editable ->
            val hasText = !editable.isNullOrEmpty()
            binding.btnClearUrl.visibility = if (hasText) View.VISIBLE else View.GONE
            val endPadDp = if (hasText) 84 else 46
            val endPadPx = (endPadDp * resources.displayMetrics.density).toInt()
            binding.etUrl.setPaddingRelative(
                binding.etUrl.paddingStart,
                binding.etUrl.paddingTop,
                endPadPx,
                binding.etUrl.paddingBottom
            )
            if (hasText && binding.tilUrl.error != null) {
                binding.tilUrl.error = null
            }
        }

        binding.btnClearUrl.setOnClickListener {
            binding.etUrl.text?.clear()
            binding.tilUrl.error = null
            binding.etUrl.requestFocus()
        }

        binding.btnPasteUrl.setOnClickListener {
            val clipboard = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clipText = clipboard.primaryClip?.getItemAt(0)?.text?.toString()?.trim().orEmpty()
            if (clipText.isNotBlank()) {
                val unwrapped = LinkAnalyzer.unwrapUrl(clipText)
                binding.etUrl.setText(unwrapped)
                binding.etUrl.setSelection(unwrapped.length)
                binding.tilUrl.error = null
                binding.clipboardBanner.visibility = View.GONE
            } else {
                (activity as? MainActivity)?.showSnackbar("Clipboard is empty")
                    ?: Toast.makeText(requireContext(), "Clipboard is empty", Toast.LENGTH_SHORT).show()
            }
        }

        binding.etUrl.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_DONE) {
                triggerAnalyzeFromInput()
                true
            } else {
                false
            }
        }

        binding.btnAnalyze.setOnClickListener {
            triggerAnalyzeFromInput()
        }

        binding.btnCloseBanner.setOnClickListener {
            dismissedClipboardUrl = binding.tvClipboardUrl.text?.toString()
            binding.clipboardBanner.visibility = View.GONE
        }

        binding.btnUseLink.setOnClickListener {
            val url = binding.tvClipboardUrl.text?.toString()?.trim().orEmpty()
            if (url.isNotBlank()) {
                val unwrapped = LinkAnalyzer.unwrapUrl(url)
                binding.etUrl.setText(unwrapped)
                binding.etUrl.setSelection(unwrapped.length)
                binding.tilUrl.error = null
                binding.clipboardBanner.visibility = View.GONE
                analyzeLink(unwrapped)
            }
        }

        binding.btnOpenBrowserQuick.setOnClickListener {
            startActivity(Intent(requireContext(), BrowserActivity::class.java))
        }

        pendingSharedUrl?.let { url ->
            pendingSharedUrl = null
            setUrlAndAnalyze(url)
        }
    }

    override fun onResume() {
        super.onResume()
        checkClipboard()
    }

    fun onHostWindowFocusChanged() {
        if (_binding != null && isResumed) {
            checkClipboard()
        }
    }

    fun setUrlAndAnalyze(url: String) {
        val unwrapped = LinkAnalyzer.unwrapUrl(url)
        if (_binding == null) {
            pendingSharedUrl = unwrapped
            return
        }
        binding.etUrl.setText(unwrapped)
        binding.etUrl.setSelection(unwrapped.length)
        binding.clipboardBanner.visibility = View.GONE
        analyzeLink(unwrapped)
    }

    private fun triggerAnalyzeFromInput() {
        val raw = binding.etUrl.text?.toString()?.trim().orEmpty()
        if (raw.isBlank()) {
            binding.tilUrl.error = "Please enter a media or file URL"
            return
        }
        binding.tilUrl.error = null
        val normalized = LinkAnalyzer.unwrapUrl(raw)
        binding.etUrl.setText(normalized)
        binding.etUrl.setSelection(normalized.length)
        analyzeLink(normalized)
    }

    private fun checkClipboard() {
        if (_binding == null) return
        val clipboard = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        if (!clipboard.hasPrimaryClip()) return
        val rawText = clipboard.primaryClip?.getItemAt(0)?.text?.toString()?.trim() ?: return
        val detectedUrl = LinkAnalyzer.sanitizeRawUrl(rawText)
        if (!detectedUrl.startsWith("http://", ignoreCase = true) &&
            !detectedUrl.startsWith("https://", ignoreCase = true)
        ) return
        val cleanUrl = LinkAnalyzer.unwrapUrl(detectedUrl)

        val currentInput = binding.etUrl.text?.toString()?.trim().orEmpty()
        if (cleanUrl != currentInput && cleanUrl != dismissedClipboardUrl && detectedUrl != dismissedClipboardUrl) {
            binding.tvClipboardUrl.text = cleanUrl
            binding.clipboardBanner.visibility = View.VISIBLE
        }
    }

    private fun analyzeLink(url: String) {
        setAnalyzingState(loading = true, label = "Analyzing link...")
        val analyzer = LinkAnalyzer(requireContext())

        viewLifecycleOwner.lifecycleScope.launch {
            val result = analyzer.analyze(url) { stageLabel ->
                if (_binding != null) {
                    binding.btnAnalyze.text = stageLabel
                }
            }
            if (_binding == null) return@launch
            setAnalyzingState(loading = false, label = "Analyze")

            result.onSuccess { info ->
                if (info.candidates.isNotEmpty()) {
                    DownloadOptionsBottomSheet.newInstance(
                        fileInfo = info,
                        userAgent = FormatUtils.MOBILE_USER_AGENT
                    ).show(childFragmentManager, "download_options")
                } else {
                    (activity as? MainActivity)?.showSnackbar("No downloadable options found")
                        ?: Toast.makeText(requireContext(), "No downloadable options found", Toast.LENGTH_SHORT).show()
                }
            }.onFailure { err ->
                val msg = err.message ?: "Could not analyze link"
                (activity as? MainActivity)?.showSnackbar(msg, com.google.android.material.snackbar.Snackbar.LENGTH_LONG)
                    ?: Toast.makeText(requireContext(), msg, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun setAnalyzingState(loading: Boolean, label: String) {
        binding.btnAnalyze.isEnabled = !loading
        binding.btnAnalyze.text = label
        binding.progressAnalyze.visibility = if (loading) View.VISIBLE else View.GONE
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
