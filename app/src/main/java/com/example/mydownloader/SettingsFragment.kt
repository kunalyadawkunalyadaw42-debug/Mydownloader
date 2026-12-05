package com.example.mydownloader

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.Fragment
import com.example.mydownloader.databinding.FragmentSettingsBinding

class SettingsFragment : Fragment() {

    private var _binding: FragmentSettingsBinding? = null
    private val binding get() = _binding!!

    private val openFolderLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            runCatching {
                requireContext().contentResolver.takePersistableUriPermission(uri, flags)
            }
            AppPreferences.setSafTreeUri(requireContext(), uri)
            AppPreferences.setStorageMode(requireContext(), AppPreferences.STORAGE_SAF)
            refreshStorageUi()
            Toast.makeText(requireContext(), "Custom save folder selected", Toast.LENGTH_SHORT).show()
        } else {
            refreshStorageUi()
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentSettingsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        setupThemeSelector()
        setupStorageSelector()
        setupConcurrencySelector()
        setupBrowserSettings()
        setupBrowserHistoryEntry()
        setupCookieControls()
    }

    override fun onResume() {
        super.onResume()
        refreshBrowserHistorySubtitle()
    }

    private fun setupThemeSelector() {
        val isDark = ThemeManager.isDarkTheme(requireContext())
        binding.toggleTheme.check(if (isDark) R.id.btnThemeDark else R.id.btnThemeLight)

        binding.toggleTheme.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val targetMode = if (checkedId == R.id.btnThemeDark) {
                ThemeManager.THEME_DARK
            } else {
                ThemeManager.THEME_LIGHT
            }
            if (targetMode != ThemeManager.getThemeMode(requireContext())) {
                ThemeManager.setThemeMode(requireContext(), targetMode)
                requireActivity().recreate()
            }
        }
    }

    private fun setupStorageSelector() {
        refreshStorageUi()

        binding.rbStorageInternal.setOnClickListener {
            AppPreferences.setStorageMode(requireContext(), AppPreferences.STORAGE_INTERNAL)
            refreshStorageUi()
        }

        binding.rbStorageSaf.setOnClickListener {
            val existingUri = AppPreferences.getSafTreeUri(requireContext())
            if (existingUri != null && StorageHelper.hasValidSafFolder(requireContext())) {
                AppPreferences.setStorageMode(requireContext(), AppPreferences.STORAGE_SAF)
                refreshStorageUi()
            } else {
                AppPreferences.setStorageMode(requireContext(), AppPreferences.STORAGE_SAF)
                openFolderLauncher.launch(existingUri)
            }
        }

        binding.btnChooseSafFolder.setOnClickListener {
            openFolderLauncher.launch(AppPreferences.getSafTreeUri(requireContext()))
        }
    }

    private fun refreshStorageUi() {
        if (_binding == null) return
        val isSafValid = StorageHelper.hasValidSafFolder(requireContext())
        if (isSafValid) {
            binding.rbStorageSaf.isChecked = true
        } else {
            if (AppPreferences.getStorageMode(requireContext()) == AppPreferences.STORAGE_SAF) {
                AppPreferences.setStorageMode(requireContext(), AppPreferences.STORAGE_INTERNAL)
            }
            binding.rbStorageInternal.isChecked = true
        }
        val label = StorageHelper.getSaveLocationLabel(requireContext())
        val freeSpace = FormatUtils.formatBytes(StorageHelper.getAvailableSpaceBytes(requireContext()))
        binding.tvCurrentSaveLocation.text = "$label • Free: $freeSpace"
    }

    private fun setupConcurrencySelector() {
        val current = AppPreferences.getMaxConcurrentDownloads(requireContext())
        val checkedId = when (current) {
            1 -> R.id.btnConc1
            2 -> R.id.btnConc2
            4 -> R.id.btnConc4
            else -> R.id.btnConc3
        }
        binding.toggleConcurrency.check(checkedId)

        binding.toggleConcurrency.addOnButtonCheckedListener { _, id, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val value = when (id) {
                R.id.btnConc1 -> 1
                R.id.btnConc2 -> 2
                R.id.btnConc4 -> 4
                else -> 3
            }
            AppPreferences.setMaxConcurrentDownloads(requireContext(), value)
            if (DownloadRepository.activeCountFlow.value > 0) {
                val syncIntent = Intent(requireContext(), DownloadService::class.java).apply {
                    action = DownloadService.ACTION_SYNC
                }
                requireContext().startService(syncIntent)
            }
        }
    }

    private fun setupBrowserSettings() {
        refreshSearchEngineCard()
        refreshSafeSearchToggle()

        binding.cardSettingsSearchEngine.setOnClickListener {
            val picker = SearchEnginePickerDialog.newInstance()
            picker.listener = object : SearchEnginePickerDialog.Listener {
                override fun onSearchEngineSelected(engine: SearchEngine, safeSearch: UniversalSafeSearch) {
                    if (_binding != null) {
                        refreshSearchEngineCard()
                        refreshSafeSearchToggle()
                    }
                }

                override fun onUniversalSafeSearchChanged(safeSearch: UniversalSafeSearch) {
                    if (_binding != null) {
                        refreshSafeSearchToggle()
                    }
                }
            }
            picker.show(parentFragmentManager, "settings_search_engine_picker")
        }

        binding.toggleSettingsSafeSearch.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val selected = when (checkedId) {
                R.id.btnSettingsSafeOff -> UniversalSafeSearch.OFF
                R.id.btnSettingsSafeStrict -> UniversalSafeSearch.STRICT
                else -> UniversalSafeSearch.MODERATE
            }
            SearchEngineManager.setUniversalSafeSearch(requireContext(), selected, applyCookies = true)
        }

        binding.switchAdBlocker.isChecked = AppPreferences.isAdBlockerEnabled(requireContext())
        binding.switchAdBlocker.setOnCheckedChangeListener { _, isChecked ->
            AppPreferences.setAdBlockerEnabled(requireContext(), isChecked)
        }
    }

    private fun refreshSearchEngineCard() {
        val engine = SearchEngineManager.getSelectedEngine(requireContext())
        binding.ivSettingsEngineIcon.setImageResource(engine.iconRes)
        binding.tvSettingsEngineName.text = engine.displayName
    }

    private fun refreshSafeSearchToggle() {
        val safe = SearchEngineManager.getUniversalSafeSearch(requireContext())
        binding.toggleSettingsSafeSearch.check(
            when (safe) {
                UniversalSafeSearch.OFF -> R.id.btnSettingsSafeOff
                UniversalSafeSearch.MODERATE -> R.id.btnSettingsSafeModerate
                UniversalSafeSearch.STRICT -> R.id.btnSettingsSafeStrict
            }
        )
    }

    private fun setupBrowserHistoryEntry() {
        refreshBrowserHistorySubtitle()
        binding.cardBrowserHistory.setOnClickListener {
            startActivity(Intent(requireContext(), BrowserHistoryActivity::class.java))
        }
    }

    private fun refreshBrowserHistorySubtitle() {
        if (_binding == null) return
        val count = BrowserHistoryManager.getCount(requireContext())
        val countLabel = if (count == 1) "1 visited link" else "$count visited links"
        binding.tvBrowserHistorySubtitle.text = "View and manage visited browser links ($countLabel)"
    }

    private fun setupCookieControls() {
        binding.btnOpenCookies.setOnClickListener {
            CookieManagerDialog.newInstance().show(parentFragmentManager, "cookie_manager")
        }

        binding.btnClearSavedCookies.setOnClickListener {
            AlertDialog.Builder(requireContext())
                .setTitle("Clear Saved Cookies")
                .setMessage("Remove all saved login and site cookies?")
                .setPositiveButton("Clear") { _, _ ->
                    val cm = CookieManager.getInstance()
                    cm.removeAllCookies {
                        cm.flush()
                        if (isAdded) {
                            Toast.makeText(requireContext(), "All cookies cleared", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
