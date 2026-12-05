package com.example.mydownloader

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.example.mydownloader.databinding.ActivityMainBinding
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity(), DownloadOptionsBottomSheet.HostListener, DownloadConfirmBottomSheet.HostListener {

    private lateinit var binding: ActivityMainBinding
    private var activeTabId: Int = R.id.nav_home

    companion object {
        const val EXTRA_OPEN_TAB = "extra_open_tab"
        private const val KEY_ACTIVE_TAB = "key_active_tab"
        private const val TAG_HOME = "tab_home"
        private const val TAG_QUEUE = "tab_queue"
        private const val TAG_HISTORY = "tab_history"
        private const val TAG_SETTINGS = "tab_settings"
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ -> }

    private val legacyStoragePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ -> }

    override fun onCreate(savedInstanceState: Bundle?) {
        ThemeManager.applyThemeBeforeSetContent(this)
        super.onCreate(savedInstanceState)
        NewPipeDownloaderImpl.ensureInitialized()
        enableEdgeToEdge()
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        ThemeManager.applySystemBars(this)

        ViewCompat.setOnApplyWindowInsetsListener(binding.appBarLayout) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, 0)
            insets
        }
        ViewCompat.setOnApplyWindowInsetsListener(binding.bottomNavigation) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, 0, bars.right, bars.bottom)
            insets
        }

        activeTabId = savedInstanceState?.getInt(KEY_ACTIVE_TAB) ?: R.id.nav_home
        setupFragments(savedInstanceState != null)
        setupToolbar()
        setupBottomNavigation()
        observeQueueBadge()
        requestRuntimePermissionsIfNeeded()

        if (savedInstanceState == null) {
            handleSendIntent(intent)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(KEY_ACTIVE_TAB, activeTabId)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleSendIntent(intent)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && activeTabId == R.id.nav_home) {
            (supportFragmentManager.findFragmentByTag(TAG_HOME) as? HomeFragment)?.onHostWindowFocusChanged()
        }
    }

    private fun setupToolbar() {
        binding.topAppBar.setOnMenuItemClickListener { menuItem ->
            when (menuItem.itemId) {
                R.id.action_browser -> {
                    startActivity(Intent(this, BrowserActivity::class.java))
                    true
                }
                R.id.action_cookies -> {
                    CookieManagerDialog.newInstance().show(supportFragmentManager, "cookie_manager")
                    true
                }
                else -> false
            }
        }
    }

    private fun setupFragments(isRestoring: Boolean) {
        if (!isRestoring && supportFragmentManager.fragments.isEmpty()) {
            val home = HomeFragment()
            val queue = QueueFragment()
            val history = HistoryFragment()
            val settings = SettingsFragment()
            supportFragmentManager.beginTransaction()
                .add(R.id.fragmentContainer, settings, TAG_SETTINGS).hide(settings)
                .add(R.id.fragmentContainer, history, TAG_HISTORY).hide(history)
                .add(R.id.fragmentContainer, queue, TAG_QUEUE).hide(queue)
                .add(R.id.fragmentContainer, home, TAG_HOME)
                .commitNow()
        } else {
            showTabFragment(activeTabId)
        }
    }

    private fun setupBottomNavigation() {
        binding.bottomNavigation.selectedItemId = activeTabId
        binding.bottomNavigation.setOnItemSelectedListener { item ->
            if (item.itemId != activeTabId) {
                showTabFragment(item.itemId)
            }
            true
        }
    }

    fun switchToTab(tabId: Int) {
        if (binding.bottomNavigation.selectedItemId != tabId) {
            binding.bottomNavigation.selectedItemId = tabId
        } else {
            showTabFragment(tabId)
        }
    }

    private fun showTabFragment(tabId: Int) {
        activeTabId = tabId
        val targetTag = tagForTab(tabId)
        val fm = supportFragmentManager
        val tx = fm.beginTransaction()

        val allTags = listOf(TAG_HOME, TAG_QUEUE, TAG_HISTORY, TAG_SETTINGS)
        for (tag in allTags) {
            var frag = fm.findFragmentByTag(tag)
            if (frag == null && tag == targetTag) {
                frag = createFragmentForTag(tag)
                tx.add(R.id.fragmentContainer, frag, tag)
            }
            if (frag != null) {
                if (tag == targetTag) tx.show(frag) else tx.hide(frag)
            }
        }
        tx.commitAllowingStateLoss()
    }

    private fun tagForTab(tabId: Int): String = when (tabId) {
        R.id.nav_queue -> TAG_QUEUE
        R.id.nav_history -> TAG_HISTORY
        R.id.nav_settings -> TAG_SETTINGS
        else -> TAG_HOME
    }

    private fun createFragmentForTag(tag: String): Fragment = when (tag) {
        TAG_QUEUE -> QueueFragment()
        TAG_HISTORY -> HistoryFragment()
        TAG_SETTINGS -> SettingsFragment()
        else -> HomeFragment()
    }

    private fun observeQueueBadge() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                DownloadRepository.activeCountFlow.collect { count ->
                    val badge = binding.bottomNavigation.getOrCreateBadge(R.id.nav_queue)
                    badge.backgroundColor = ContextCompat.getColor(this@MainActivity, R.color.app_badge_bg)
                    badge.badgeTextColor = ContextCompat.getColor(this@MainActivity, R.color.app_badge_text)
                    if (count > 0) {
                        badge.isVisible = true
                        badge.number = count
                    } else {
                        badge.isVisible = false
                        badge.clearNumber()
                    }
                }
            }
        }
    }

    private fun handleSendIntent(intent: Intent?) {
        val requestedTab = intent?.getIntExtra(EXTRA_OPEN_TAB, 0) ?: 0
        if (requestedTab != 0) {
            switchToTab(requestedTab)
        }
        if (intent?.action == Intent.ACTION_SEND && intent.type == "text/plain") {
            val rawText = intent.getStringExtra(Intent.EXTRA_TEXT) ?: return
            val urlRegex = Regex("""https?://[^\s]+""", RegexOption.IGNORE_CASE)
            val extractedUrl = urlRegex.find(rawText)?.value?.trim() ?: rawText.trim()
            if (extractedUrl.startsWith("http://") || extractedUrl.startsWith("https://")) {
                switchToTab(R.id.nav_home)
                binding.fragmentContainer.post {
                    (supportFragmentManager.findFragmentByTag(TAG_HOME) as? HomeFragment)
                        ?.setUrlAndAnalyze(extractedUrl)
                }
            }
        }
    }

    override fun onDownloadQueued(item: DownloadItem) {
        switchToTab(R.id.nav_queue)
        showSnackbar("Downloading ${item.fileName}")
    }

    fun showSnackbar(message: String, duration: Int = Snackbar.LENGTH_SHORT) {
        val snackbar = Snackbar.make(binding.rootCoordinator, message, duration)
            .setTextMaxLines(3)
        findBottomNavigationView(window.decorView)?.let { bottomNav ->
            snackbar.setAnchorView(bottomNav)
        }
        snackbar.show()
    }

    private fun findBottomNavigationView(view: View): BottomNavigationView? {
        if (view is BottomNavigationView) return view
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                val found = findBottomNavigationView(view.getChildAt(i))
                if (found != null) return found
            }
        }
        return null
    }

    private fun requestRuntimePermissionsIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(
                    this,
                    Manifest.permission.POST_NOTIFICATIONS
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        } else if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            if (ContextCompat.checkSelfPermission(
                    this,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                legacyStoragePermissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            }
        }
    }
}
