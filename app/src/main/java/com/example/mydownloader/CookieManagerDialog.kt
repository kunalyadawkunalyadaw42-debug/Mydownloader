package com.example.mydownloader

import android.content.Intent
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.widget.Toast
import com.example.mydownloader.databinding.DialogCookieManagerBinding
import com.google.android.material.bottomsheet.BottomSheetDialogFragment

class CookieManagerDialog : BottomSheetDialogFragment() {

    private var _binding: DialogCookieManagerBinding? = null
    private val binding get() = _binding!!

    companion object {
        private const val ARG_INITIAL_URL = "arg_initial_url"

        fun newInstance(initialUrl: String? = null): CookieManagerDialog {
            return CookieManagerDialog().apply {
                arguments = Bundle().apply {
                    putString(ARG_INITIAL_URL, initialUrl)
                }
            }
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = DialogCookieManagerBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        val initialUrl = arguments?.getString(ARG_INITIAL_URL)
        if (!initialUrl.isNullOrBlank()) {
            binding.etLoginUrl.setText(initialUrl)
            binding.etCookieDomain.setText(initialUrl)
            refreshExistingCookiesPreview(initialUrl)
        }

        binding.etCookieDomain.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                refreshExistingCookiesPreview(s?.toString().orEmpty())
            }
        })

        binding.btnOpenWebLogin.setOnClickListener {
            val rawUrl = binding.etLoginUrl.text?.toString()?.trim().orEmpty()
            if (rawUrl.isBlank()) {
                Toast.makeText(requireContext(), "Enter a login URL first", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val intent = Intent(requireContext(), CookieLoginActivity::class.java).apply {
                putExtra(CookieLoginActivity.EXTRA_URL, rawUrl)
            }
            startActivity(intent)
        }

        binding.btnSaveCookie.setOnClickListener {
            val domainInput = binding.etCookieDomain.text?.toString()?.trim().orEmpty()
            val valueInput = binding.etCookieValue.text?.toString()?.trim().orEmpty()
            if (domainInput.isBlank() || valueInput.isBlank()) {
                Toast.makeText(requireContext(), "Enter both domain and cookie", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }

            val targetUrl = if (domainInput.startsWith("http://") || domainInput.startsWith("https://")) {
                domainInput
            } else {
                "https://${domainInput.trimStart('.')}"
            }

            val cookieManager = CookieManager.getInstance()
            cookieManager.setAcceptCookie(true)
            // Support multiple semicolon-separated cookies pasted at once
            valueInput.split(";").map { it.trim() }.filter { it.contains("=") }.forEach { pair ->
                cookieManager.setCookie(targetUrl, pair)
            }
            cookieManager.flush()
            Toast.makeText(requireContext(), "Cookies saved for $targetUrl", Toast.LENGTH_SHORT).show()
            dismiss()
        }

        binding.btnClearCookies.setOnClickListener {
            val cookieManager = CookieManager.getInstance()
            cookieManager.removeAllCookies {
                cookieManager.flush()
                if (isAdded) {
                    binding.tvExistingCookies.visibility = View.GONE
                    Toast.makeText(requireContext(), "All cookies cleared", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        val domain = binding.etCookieDomain.text?.toString().orEmpty()
        if (domain.isNotBlank()) {
            refreshExistingCookiesPreview(domain)
        }
    }

    private fun refreshExistingCookiesPreview(domainInput: String) {
        val trimmed = domainInput.trim()
        if (trimmed.isBlank()) {
            binding.tvExistingCookies.visibility = View.GONE
            return
        }
        val targetUrl = if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
            trimmed
        } else {
            "https://${trimmed.trimStart('.')}"
        }
        val existing = runCatching { CookieManager.getInstance().getCookie(targetUrl) }.getOrNull()
        if (!existing.isNullOrBlank()) {
            binding.tvExistingCookies.text = "Stored cookies: $existing"
            binding.tvExistingCookies.visibility = View.VISIBLE
        } else {
            binding.tvExistingCookies.visibility = View.GONE
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
