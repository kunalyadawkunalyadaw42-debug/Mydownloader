package com.example.mydownloader

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.util.Patterns
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.PopupMenu
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.example.mydownloader.databinding.ActivityBrowserBinding
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.schabi.newpipe.extractor.NewPipe
import java.io.File
import java.net.URI
import java.util.Collections
import java.util.Locale
import java.util.UUID
import kotlin.math.hypot

class BrowserActivity : AppCompatActivity(),
    DownloadOptionsBottomSheet.HostListener,
    TabsAndBookmarksBottomSheet.Listener,
    SearchEnginePickerDialog.Listener {

    private data class BrowserTab(
        val id: String = UUID.randomUUID().toString(),
        var webView: WebView,
        var currentUrl: String? = null,
        var title: String = "New Tab",
        var isDesktopMode: Boolean = false,
        var isNavigatingBack: Boolean = false,
        var userAllowedYouTubeUrl: String? = null,
        var lastSafeSearchRewrittenUrl: String? = null,
        var lastSafeSearchRewriteKey: String? = null,
        val sniffedCandidates: MutableMap<String, DownloadCandidate> =
            Collections.synchronizedMap(LinkedHashMap())
    )

    private inner class SafeSearchJsBridge(private val tab: BrowserTab) {
        @JavascriptInterface
        fun onModeSelected(rawMode: String?) {
            val mode = UniversalSafeSearch.fromRaw(rawMode) ?: return
            runOnUiThread {
                val curUrl = tab.webView.url ?: tab.currentUrl
                val curHost = curUrl?.let { runCatching { URI(it).host }.getOrNull() }
                if (SearchEngineManager.isGoogleDomain(curHost)) {
                    SearchEngineManager.setUniversalSafeSearch(this@BrowserActivity, mode, applyCookies = true)
                }
            }
        }
    }

    private lateinit var binding: ActivityBrowserBinding
    private lateinit var defaultUserAgent: String
    private var isFabDragging = false

    private val tabs = mutableListOf<BrowserTab>()
    private var activeTabId: String? = null

    private var pendingFilePathCallback: ValueCallback<Array<Uri>>? = null
    private var pendingCameraOutputUri: Uri? = null
    private var pendingPermissionRequest: PermissionRequest? = null

    private val probeClient = LinkAnalyzer.defaultClient()

    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val callback = pendingFilePathCallback
        pendingFilePathCallback = null
        val cameraUri = pendingCameraOutputUri
        pendingCameraOutputUri = null

        if (callback == null) return@registerForActivityResult

        val uris = mutableListOf<Uri>()
        if (result.resultCode == Activity.RESULT_OK) {
            val data = result.data
            val clipData = data?.clipData
            if (clipData != null && clipData.itemCount > 0) {
                for (i in 0 until clipData.itemCount) {
                    clipData.getItemAt(i)?.uri?.let { uris.add(it) }
                }
            } else if (data?.data != null) {
                uris.add(data.data!!)
            } else if (cameraUri != null) {
                uris.add(cameraUri)
            }
        }
        callback.onReceiveValue(if (uris.isNotEmpty()) uris.toTypedArray() else null)
    }

    private val webPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val request = pendingPermissionRequest
        pendingPermissionRequest = null
        if (request == null) return@registerForActivityResult

        val allowedResources = mutableListOf<String>()
        for (res in request.resources) {
            when (res) {
                PermissionRequest.RESOURCE_AUDIO_CAPTURE -> {
                    val granted = grants[Manifest.permission.RECORD_AUDIO] == true ||
                        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
                        PackageManager.PERMISSION_GRANTED
                    if (granted) allowedResources.add(res)
                }
                PermissionRequest.RESOURCE_VIDEO_CAPTURE -> {
                    val granted = grants[Manifest.permission.CAMERA] == true ||
                        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
                        PackageManager.PERMISSION_GRANTED
                    if (granted) allowedResources.add(res)
                }
            }
        }
        if (allowedResources.isNotEmpty()) {
            request.grant(allowedResources.toTypedArray())
        } else {
            request.deny()
        }
    }

    companion object {
        private const val PREFS_BROWSER_FAB = "my_downloader_browser_fab"
        private const val KEY_FAB_X_RATIO = "fab_x_ratio"
        private const val KEY_FAB_Y_RATIO = "fab_y_ratio"

        private val SNIFF_EXTENSIONS = listOf(
            ".mp4", ".m3u8", ".webm", ".mkv",
            ".mp3", ".m4a", ".aac", ".wav",
            ".pdf", ".apk", ".zip", ".rar", ".7z"
        )

        private val GOOGLE_SEARCH_HOST_REGEX =
            Regex("^([a-z0-9-]+\\.)*google\\.(com|co\\.[a-z]{2}|com\\.[a-z]{2}|[a-z]{2})$")

        fun isGoogleDomain(host: String?): Boolean {
            val h = host?.lowercase(Locale.ROOT)?.trim()?.trimEnd('.') ?: return false
            if (h.isBlank()) return false
            if (GOOGLE_SEARCH_HOST_REGEX.matches(h)) return true
            return h == "gstatic.com" ||
                h.endsWith(".gstatic.com") ||
                h == "googleapis.com" ||
                h.endsWith(".googleapis.com")
        }

        fun stripWebViewTokensFromUa(rawDefaultUa: String?): String {
            val raw = rawDefaultUa?.trim().orEmpty()
            if (raw.isBlank()) return FormatUtils.MOBILE_USER_AGENT
            return raw
                .replace(Regex(";\\s*wv\\b", RegexOption.IGNORE_CASE), "")
                .replace(Regex("\\(\\s*wv\\s*;\\s*", RegexOption.IGNORE_CASE), "(")
                .replace(Regex("\\bVersion/\\d+(?:\\.\\d+)*\\s*", RegexOption.IGNORE_CASE), "")
                .replace(Regex("\\s{2,}"), " ")
                .trim()
        }

        fun normalizeSafeSearchValue(raw: String?): String? {
            return AppPreferences.normalizeSafeSearchMode(raw)
        }

        fun buildUpdatedGooglePrefCookieValue(existingCookies: String?, mode: String?): String {
            val f2Flag = AppPreferences.toGooglePrefF2Flag(mode) ?: "f2=4000000"
            val existingPref = existingCookies
                ?.split(';')
                ?.map { it.trim() }
                ?.firstOrNull { it.startsWith("PREF=", ignoreCase = true) }
                ?.substringAfter('=', "")
                .orEmpty()

            if (existingPref.isBlank()) {
                return f2Flag
            }
            val parts = existingPref
                .split('&')
                .filter { it.isNotBlank() && !it.startsWith("f2=", ignoreCase = true) }
                .toMutableList()
            parts.add(f2Flag)
            return parts.joinToString("&")
        }

        fun buildSetPrefCookieHeader(existingCookies: String?, mode: String?): String {
            val updatedPrefValue = buildUpdatedGooglePrefCookieValue(existingCookies, mode)
            return "PREF=$updatedPrefValue; path=/; Secure"
        }

        fun isGoogleSearchUrl(url: String?): Boolean {
            if (url.isNullOrBlank()) return false
            val parsed = runCatching { URI(url) }.getOrNull() ?: return false
            if (!isGoogleDomain(parsed.host)) return false
            val path = parsed.path?.lowercase(Locale.ROOT).orEmpty()
            return path == "/search" || path == "/search/"
        }

        fun isGoogleSafeSearchSettingsUrl(url: String?): Boolean {
            if (url.isNullOrBlank()) return false
            val parsed = runCatching { URI(url) }.getOrNull() ?: return false
            if (!isGoogleDomain(parsed.host)) return false
            val path = parsed.path?.lowercase(Locale.ROOT).orEmpty()
            return path.startsWith("/safesearch")
        }

        fun detectSafeSearchModeFromUrl(url: String?): String? {
            if (url.isNullOrBlank()) return null
            val parsed = runCatching { URI(url) }.getOrNull() ?: return null
            if (!isGoogleDomain(parsed.host)) return null
            val rawQuery = parsed.rawQuery ?: return null
            val path = parsed.path?.lowercase(Locale.ROOT).orEmpty()
            val isPrefsPath = path.startsWith("/safesearch") ||
                path.startsWith("/setprefs") ||
                path.startsWith("/preferences")

            var detected: String? = null
            for (pair in rawQuery.split('&')) {
                if (pair.isBlank()) continue
                val eqIdx = pair.indexOf('=')
                val key = (if (eqIdx >= 0) pair.substring(0, eqIdx) else pair)
                    .lowercase(Locale.ROOT)
                val value = if (eqIdx >= 0) pair.substring(eqIdx + 1) else ""
                if (key == "safeui") {
                    normalizeSafeSearchValue(value)?.let { return it }
                } else if (key == "safe" && isPrefsPath) {
                    detected = normalizeSafeSearchValue(value) ?: detected
                }
            }
            return detected
        }

        fun withGoogleSafeSearchParam(url: String, mode: String?): String {
            val safeParamValue = AppPreferences.toGoogleSafeQueryParam(mode) ?: return url
            if (!isGoogleSearchUrl(url)) return url

            val hashIdx = url.indexOf('#')
            val basePart = if (hashIdx >= 0) url.substring(0, hashIdx) else url
            val fragmentPart = if (hashIdx >= 0) url.substring(hashIdx) else ""
            val qIdx = basePart.indexOf('?')
            val prefix = if (qIdx >= 0) basePart.substring(0, qIdx) else basePart
            val rawQuery = if (qIdx >= 0) basePart.substring(qIdx + 1) else ""

            val params = rawQuery
                .split('&')
                .filter { it.isNotBlank() }
                .toMutableList()

            val existingSafeValues = params
                .filter { it.equals("safe", ignoreCase = true) || it.startsWith("safe=", ignoreCase = true) }
                .map { it.substringAfter('=', "") }
            if (existingSafeValues.size == 1 && existingSafeValues[0].equals(safeParamValue, ignoreCase = true)) {
                return url
            }

            params.removeAll { it.equals("safe", ignoreCase = true) || it.startsWith("safe=", ignoreCase = true) }
            params.add("safe=$safeParamValue")
            return "$prefix?${params.joinToString("&")}$fragmentPart"
        }

        private val GOOGLE_SAFESEARCH_OBSERVER_JS = """
            (function() {
                if (window.__myDownloaderSafeSearchBound) return;
                window.__myDownloaderSafeSearchBound = true;

                function classifyTextOrAttr(str) {
                    if (!str) return null;
                    var s = String(str).toLowerCase().trim();
                    if (s === 'off' || s === 'disable' || s.indexOf('off') === 0 || /\boff\b/.test(s)) return 'off';
                    if (s === 'images' || s === 'blur' || s.indexOf('blur') !== -1) return 'images';
                    if (s === 'active' || s === 'filter' || s === 'strict' || s.indexOf('filter') !== -1) return 'active';
                    return null;
                }

                function inspectCandidate(el) {
                    if (!el || !window.MyDownloaderSafeSearch) return null;
                    var attrs = [
                        el.getAttribute && el.getAttribute('data-value'),
                        el.getAttribute && el.getAttribute('data-safeui'),
                        el.value,
                        el.getAttribute && el.getAttribute('aria-label')
                    ];
                    for (var i = 0; i < attrs.length; i++) {
                        var direct = classifyTextOrAttr(attrs[i]);
                        if (direct) return direct;
                    }
                    var label = (el.innerText || el.textContent || '').trim();
                    if (label.length > 0 && label.length <= 60) {
                        return classifyTextOrAttr(label);
                    }
                    var head = el.querySelector && el.querySelector('span, div, label, b, strong');
                    if (head) {
                        var hTxt = (head.innerText || head.textContent || '').trim();
                        if (hTxt.length > 0 && hTxt.length <= 40) {
                            return classifyTextOrAttr(hTxt);
                        }
                    }
                    return null;
                }

                function checkSelectedRadio() {
                    try {
                        var checked = document.querySelectorAll('input[type="radio"]:checked, [role="radio"][aria-checked="true"]');
                        for (var i = 0; i < checked.length; i++) {
                            var mode = inspectCandidate(checked[i]);
                            if (mode && window.MyDownloaderSafeSearch) {
                                window.MyDownloaderSafeSearch.onModeSelected(mode);
                                return true;
                            }
                        }
                    } catch (e) {}
                    return false;
                }

                function handleInteraction(e) {
                    var target = e && e.target;
                    var optionEl = target && target.closest ? target.closest('[role="radio"], label, [data-value], [data-safeui]') : target;
                    setTimeout(function() {
                        if (!checkSelectedRadio() && optionEl) {
                            var mode = inspectCandidate(optionEl);
                            if (mode && window.MyDownloaderSafeSearch) {
                                window.MyDownloaderSafeSearch.onModeSelected(mode);
                            }
                        }
                    }, 150);
                    setTimeout(checkSelectedRadio, 500);
                }

                document.addEventListener('click', handleInteraction, true);
                document.addEventListener('change', handleInteraction, true);
            })();
        """.trimIndent()

        private val CHROME_NAVIGATOR_SHIM_JS = """
            (function() {
                try {
                    Object.defineProperty(navigator, 'vendor', {
                        get: function() { return 'Google Inc.'; },
                        configurable: true
                    });
                } catch (e) {}
                try {
                    Object.defineProperty(navigator, 'webdriver', {
                        get: function() { return false; },
                        configurable: true
                    });
                } catch (e) {}

                function isAdHref(href) {
                    if (!href) return false;
                    var lower = String(href).toLowerCase();
                    var tokens = [
                        'doubleclick.net', 'googlesyndication', 'googleadservices',
                        'adsterra', 'popads', 'popcash', 'propellerads',
                        'exoclick', 'monetag', 'highperformanceformat',
                        'onclickalgo', 'shorte.st', 'ouo.io', 'adf.ly',
                        'bonuscaf.com', 'bonuscasf.com', '1xbet',
                        'pushame.com', 'realsrv.com', 'clickadu', 'hilltopads'
                    ];
                    for (var i = 0; i < tokens.length; i++) {
                        if (lower.indexOf(tokens[i]) !== -1) return true;
                    }
                    return false;
                }

                function isYouTubeUrlStr(href) {
                    if (!href) return false;
                    var lower = String(href).toLowerCase();
                    return lower.indexOf('youtube.com') !== -1 ||
                        lower.indexOf('youtu.be') !== -1 ||
                        lower.indexOf('youtube-nocookie.com') !== -1 ||
                        lower.indexOf('vnd.youtube:') !== -1;
                }

                if (!window.__myDownloaderNavHooked) {
                    window.__myDownloaderNavHooked = true;
                    var origOpen = window.open;
                    try {
                        window.open = function(url) {
                            var hasUserActivation =
                                navigator.userActivation && navigator.userActivation.isActive;
                            if (!hasUserActivation) {
                                return null;
                            }
                            var curHost = (window.location.hostname || '').toLowerCase();
                            var onYouTube = curHost.indexOf('youtube.com') !== -1 || curHost.indexOf('youtu.be') !== -1;
                            if (typeof url === 'string') {
                                var trimmed = url.trim();
                                var lowerUrl = trimmed.toLowerCase();
                                if (lowerUrl.indexOf('intent:') === 0 || isAdHref(trimmed)) {
                                    return null;
                                }
                                if (!onYouTube && isYouTubeUrlStr(trimmed)) {
                                    return null;
                                }
                            }
                            return origOpen ? origOpen.apply(window, arguments) : null;
                        };
                    } catch (e) {}
                }
            })();
        """.trimIndent()

        private val AD_COSMETIC_JS = """
            (function() {
                var host = (window.location.hostname || '').toLowerCase();
                if (
                    host.indexOf('google.') === 0 ||
                    host.indexOf('.google.') !== -1 ||
                    host === 'gstatic.com' || host.slice(-12) === '.gstatic.com' ||
                    host === 'googleapis.com' || host.slice(-15) === '.googleapis.com' ||
                    host === 'youtube.com' || host.slice(-12) === '.youtube.com' ||
                    host === 'youtu.be' || host.slice(-9) === '.youtu.be' ||
                    host === 'github.com' || host.slice(-11) === '.github.com' ||
                    host === 'archive.org' || host.slice(-12) === '.archive.org'
                ) {
                    return;
                }

                var promoRegex = /(1x\s*bet|bonuscaf|bonuscasf|promo\s*code|welcome\s*bonus|claim\s*bonus|place\s*bet|sports\s*bet|pushame|inpage[\-_ ]?push)/i;
                var selectors = [
                    'ins.adsbygoogle',
                    'iframe[src*="doubleclick"]',
                    'iframe[src*="googlesyndication"]',
                    'iframe[src*="adsterra"]',
                    'iframe[src*="popads"]',
                    'iframe[src*="exoclick"]',
                    'iframe[src*="bonuscaf"]',
                    'iframe[src*="bonuscasf"]',
                    'iframe[src*="1xbet"]',
                    'a[href*="bonuscaf"]',
                    'a[href*="bonuscasf"]',
                    'a[href*="1xbet"]',
                    '[id*="ad-"]',
                    '[id^="ad_"]',
                    '[class*="ad-banner"]',
                    '[class*="popup-ad"]',
                    '[class*="popunder"]',
                    '[class*="floating-ad"]',
                    '[class*="sticky-ad"]',
                    '[class*="inpage-push"]',
                    '[class*="vignette"]'
                ].join(',');

                function isProtectedMedia(el) {
                    if (!el || !el.tagName) return true;
                    var tag = el.tagName.toUpperCase();
                    if (tag === 'HTML' || tag === 'BODY' || tag === 'VIDEO' || tag === 'AUDIO' || tag === 'MAIN') return true;
                    if (el.querySelector && el.querySelector('video, audio')) return true;
                    return false;
                }

                function hasPromoSignature(el) {
                    try {
                        var idCls = ((el.id || '') + ' ' + (typeof el.className === 'string' ? el.className : '')).toLowerCase();
                        if (promoRegex.test(idCls)) return true;
                        var txt = (el.innerText || el.textContent || '').trim();
                        if (txt.length > 0 && txt.length <= 280 && promoRegex.test(txt)) return true;
                        if (el.querySelector && el.querySelector('a[href*="1xbet"], a[href*="bonuscaf"], a[href*="bonuscasf"], img[src*="1xbet"], img[alt*="1xbet" i]')) {
                            return true;
                        }
                    } catch (e) {}
                    return false;
                }

                function cleanRoot(root, observedShadows) {
                    if (!root || !root.querySelectorAll) return;
                    try {
                        var matched = root.querySelectorAll(selectors);
                        for (var i = 0; i < matched.length; i++) {
                            var node = matched[i];
                            if (node.tagName && node.tagName.toUpperCase() === 'A') {
                                var container = node.closest('div, section, aside, article') || node;
                                var stA = container ? window.getComputedStyle(container) : null;
                                if (container && !isProtectedMedia(container) && stA && (stA.position === 'fixed' || stA.position === 'sticky')) {
                                    container.remove();
                                } else if (!isProtectedMedia(node)) {
                                    node.remove();
                                }
                            } else if (!isProtectedMedia(node)) {
                                node.remove();
                            }
                        }

                        var vw = window.innerWidth || 360;
                        var vh = window.innerHeight || 640;
                        var candidates = root.querySelectorAll('div, section, aside, a, iframe, ins');
                        for (var j = 0; j < candidates.length; j++) {
                            var el = candidates[j];
                            if (el.shadowRoot) {
                                cleanRoot(el.shadowRoot, observedShadows);
                                if (observedShadows && !el.shadowRoot.__myDownloaderObserved) {
                                    el.shadowRoot.__myDownloaderObserved = true;
                                    try {
                                        var sObs = new MutationObserver(function() { cleanAll(); });
                                        sObs.observe(el.shadowRoot, { childList: true, subtree: true });
                                    } catch (e) {}
                                }
                            }
                            if (isProtectedMedia(el)) continue;
                            var st = window.getComputedStyle(el);
                            if (!st) continue;
                            if (st.position === 'fixed' || st.position === 'sticky') {
                                var z = parseInt(st.zIndex, 10) || 0;
                                var op = parseFloat(st.opacity);
                                var rect = el.getBoundingClientRect();
                                var coversLargeArea = rect.width >= vw * 0.65 && rect.height >= vh * 0.45;
                                var isInvisibleHijack = z >= 999 && (op <= 0.15 || st.backgroundColor === 'rgba(0, 0, 0, 0)' || st.backgroundColor === 'transparent');
                                if ((coversLargeArea && isInvisibleHijack) || (z >= 2147483000 && op <= 0.15)) {
                                    el.remove();
                                    continue;
                                }

                                var tag = el.tagName.toUpperCase();
                                var nearTop = rect.top <= 180 && rect.bottom <= vh * 0.45;
                                var nearBottom = (vh - rect.bottom) <= 180 && rect.top >= vh * 0.55;
                                if ((nearTop || nearBottom) && rect.height >= 24 && rect.width >= vw * 0.4) {
                                    if (hasPromoSignature(el)) {
                                        el.remove();
                                        continue;
                                    }
                                    if (tag !== 'HEADER' && tag !== 'NAV' && z >= 999 && rect.height <= vh * 0.35) {
                                        var hasAdMarkers = el.querySelector && el.querySelector('[class*="close" i], [aria-label*="close" i], iframe, a[target="_blank"], a[rel*="sponsored" i]');
                                        if (hasAdMarkers) {
                                            el.remove();
                                        }
                                    }
                                }
                            }
                        }
                    } catch (err) {}
                }

                function cleanAll() {
                    cleanRoot(document, true);
                }

                cleanAll();
                if (!window.__myDownloaderAdObserver) {
                    window.__myDownloaderAdObserver = true;
                    var attachObserver = function() {
                        if (!document.body) return;
                        cleanAll();
                        var observer = new MutationObserver(function() { cleanAll(); });
                        observer.observe(document.body, { childList: true, subtree: true });
                    };
                    if (document.body) {
                        attachObserver();
                    } else {
                        document.addEventListener('DOMContentLoaded', attachObserver);
                    }
                }
            })();
        """.trimIndent()
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        ThemeManager.applyThemeBeforeSetContent(this)
        super.onCreate(savedInstanceState)
        NewPipeDownloaderImpl.ensureInitialized()
        BookmarkManager.init(applicationContext)
        enableEdgeToEdge()
        binding = ActivityBrowserBinding.inflate(layoutInflater)
        setContentView(binding.root)
        ThemeManager.applySystemBars(this)

        ViewCompat.setOnApplyWindowInsetsListener(binding.browserRoot) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        CookieManager.getInstance().setAcceptCookie(true)
        SearchEngineManager.applyAllEngineSafeSearchCookies(SearchEngineManager.getUniversalSafeSearch(this))
        defaultUserAgent = runCatching {
            stripWebViewTokensFromUa(WebSettings.getDefaultUserAgent(this))
        }.getOrDefault(FormatUtils.MOBILE_USER_AGENT)

        setupControls()
        setupBackNavigation()

        val extraInitialUrl = intent.getStringExtra("initial_url")
        val initialUrl = extraInitialUrl ?: homeUrlForEngine()
        createNewTab(initialUrl = initialUrl, switchToIt = true)

        if (extraInitialUrl.isNullOrBlank() && !AppPreferences.hasChosenSearchEngine(this)) {
            openSearchEnginePicker()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val newUrl = intent.getStringExtra("initial_url")
        if (!newUrl.isNullOrBlank()) {
            val tab = activeTab()
            if (tab != null) {
                loadQueryOrUrlInTab(tab, newUrl)
            } else {
                createNewTab(initialUrl = newUrl, switchToIt = true)
            }
        }
    }

    private fun activeTab(): BrowserTab? = tabs.firstOrNull { it.id == activeTabId }

    private fun homeUrlForEngine(): String {
        val engine = SearchEngineManager.getSelectedEngine(this)
        val safeSearch = SearchEngineManager.getUniversalSafeSearch(this)
        return SearchEngineManager.buildHomeUrl(engine, safeSearch)
    }

    private fun syncSearchEngineChip() {
        val engine = SearchEngineManager.getSelectedEngine(this)
        binding.btnSearchEngine.setImageResource(engine.iconRes)
        binding.btnSearchEngine.contentDescription = "Search Engine: ${engine.displayName}"
    }

    private fun openSearchEnginePicker() {
        if (supportFragmentManager.findFragmentByTag("search_engine_picker") != null) return
        val picker = SearchEnginePickerDialog.newInstance()
        picker.listener = this
        picker.show(supportFragmentManager, "search_engine_picker")
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureWebView(webView: WebView) {
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)
        webView.settings.apply {
            userAgentString = defaultUserAgent
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            allowFileAccess = true
            allowContentAccess = true
            loadWithOverviewMode = true
            useWideViewPort = true
            builtInZoomControls = true
            displayZoomControls = false
            setSupportMultipleWindows(false)
            javaScriptCanOpenWindowsAutomatically = true
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createNewTab(initialUrl: String? = null, switchToIt: Boolean = true): BrowserTab {
        val webView = WebView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            visibility = View.GONE
        }

        configureWebView(webView)

        val tab = BrowserTab(
            webView = webView,
            currentUrl = initialUrl,
            title = initialUrl?.takeIf { it.isNotBlank() } ?: "New Tab"
        )
        webView.addJavascriptInterface(SafeSearchJsBridge(tab), "MyDownloaderSafeSearch")
        tabs.add(tab)
        binding.webViewTabsContainer.addView(webView)

        configureTabClients(tab)
        updateTabCounter()

        if (switchToIt || activeTabId == null) {
            switchToTab(tab.id)
        }

        loadQueryOrUrlInTab(tab, initialUrl ?: homeUrlForEngine())
        return tab
    }

    private fun switchToTab(tabId: String) {
        if (tabs.none { it.id == tabId }) return
        activeTabId = tabId
        for (tab in tabs) {
            val isTarget = tab.id == tabId
            tab.webView.visibility = if (isTarget) View.VISIBLE else View.GONE
            if (isTarget) {
                tab.webView.bringToFront()
            }
        }
        val active = activeTab() ?: return
        val visibleUrl = active.webView.url ?: active.currentUrl.orEmpty()
        if (!binding.etUrlBar.hasFocus()) {
            binding.etUrlBar.setText(visibleUrl)
        }
        syncDesktopButtonColor(active)
        updateNavButtons()
        updateBookmarkStar()
        restoreDownloadFabState()
        updateTabCounter()
    }

    private fun syncDesktopButtonColor(tab: BrowserTab) {
        binding.btnDesktop.setColorFilter(
            ContextCompat.getColor(
                this,
                if (tab.isDesktopMode) R.color.app_accent else R.color.white
            )
        )
    }

    private fun updateTabCounter() {
        binding.tvTabCount.text = tabs.size.coerceAtLeast(1).toString()
    }

    private fun buildTabSummaries(): List<TabsAndBookmarksBottomSheet.TabSummary> {
        return tabs.map { tab ->
            val resolvedUrl = tab.webView.url ?: tab.currentUrl.orEmpty()
            val resolvedTitle = tab.webView.title?.takeIf { it.isNotBlank() }
                ?: tab.title.takeIf { it.isNotBlank() }
                ?: resolvedUrl.ifBlank { "New Tab" }
            TabsAndBookmarksBottomSheet.TabSummary(
                id = tab.id,
                title = resolvedTitle,
                url = resolvedUrl,
                isActive = tab.id == activeTabId
            )
        }
    }

    private fun updateBookmarkStar() {
        val tab = activeTab()
        val url = tab?.webView?.url ?: tab?.currentUrl
        val saved = BookmarkManager.isBookmarked(url, this)
        binding.btnBookmarkStar.setImageResource(
            if (saved) R.drawable.ic_star_filled else R.drawable.ic_star_outline
        )
        binding.btnBookmarkStar.setColorFilter(
            if (saved) Color.parseColor("#FFD54F")
            else ContextCompat.getColor(this, R.color.white)
        )
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureTabClients(tab: BrowserTab) {
        val webView = tab.webView

        webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                if (tab.id != activeTabId) return
                if (newProgress in 1..99) {
                    binding.progressBrowser.visibility = View.VISIBLE
                    binding.progressBrowser.progress = newProgress
                } else {
                    binding.progressBrowser.visibility = View.GONE
                }
            }

            override fun onReceivedTitle(view: WebView?, title: String?) {
                super.onReceivedTitle(view, title)
                if (!title.isNullOrBlank()) {
                    tab.title = title
                }
            }

            override fun onPermissionRequest(request: PermissionRequest?) {
                if (request == null) return
                runOnUiThread {
                    val missingPerms = mutableListOf<String>()
                    val immediateResources = mutableListOf<String>()
                    for (res in request.resources) {
                        when (res) {
                            PermissionRequest.RESOURCE_AUDIO_CAPTURE -> {
                                if (ContextCompat.checkSelfPermission(
                                        this@BrowserActivity,
                                        Manifest.permission.RECORD_AUDIO
                                    ) == PackageManager.PERMISSION_GRANTED
                                ) {
                                    immediateResources.add(res)
                                } else {
                                    missingPerms.add(Manifest.permission.RECORD_AUDIO)
                                }
                            }
                            PermissionRequest.RESOURCE_VIDEO_CAPTURE -> {
                                if (ContextCompat.checkSelfPermission(
                                        this@BrowserActivity,
                                        Manifest.permission.CAMERA
                                    ) == PackageManager.PERMISSION_GRANTED
                                ) {
                                    immediateResources.add(res)
                                } else {
                                    missingPerms.add(Manifest.permission.CAMERA)
                                }
                            }
                        }
                    }

                    if (missingPerms.isNotEmpty()) {
                        pendingPermissionRequest?.deny()
                        pendingPermissionRequest = request
                        webPermissionLauncher.launch(missingPerms.distinct().toTypedArray())
                    } else if (immediateResources.isNotEmpty()) {
                        request.grant(immediateResources.toTypedArray())
                    } else {
                        request.deny()
                    }
                }
            }

            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                if (filePathCallback == null) return false
                pendingFilePathCallback?.onReceiveValue(null)
                pendingFilePathCallback = filePathCallback
                pendingCameraOutputUri = null

                val acceptTypes = fileChooserParams?.acceptTypes
                    ?.map { it.lowercase(Locale.ROOT) }
                    ?: emptyList()
                val wantsImageOrAny = acceptTypes.isEmpty() ||
                    acceptTypes.all { it.isBlank() } ||
                    acceptTypes.any { it.contains("image") || it == "*/*" }

                val cameraGranted = ContextCompat.checkSelfPermission(
                    this@BrowserActivity,
                    Manifest.permission.CAMERA
                ) == PackageManager.PERMISSION_GRANTED

                var cameraIntent: Intent? = null
                if ((fileChooserParams?.isCaptureEnabled == true || wantsImageOrAny) && cameraGranted) {
                    runCatching {
                        val photoFile = File(cacheDir, "lens_capture_${System.currentTimeMillis()}.jpg")
                        val photoUri = FileProvider.getUriForFile(
                            this@BrowserActivity,
                            "${packageName}.fileprovider",
                            photoFile
                        )
                        val cap = Intent(MediaStore.ACTION_IMAGE_CAPTURE).apply {
                            putExtra(MediaStore.EXTRA_OUTPUT, photoUri)
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                        }
                        if (cap.resolveActivity(packageManager) != null) {
                            pendingCameraOutputUri = photoUri
                            cameraIntent = cap
                        }
                    }
                }

                val baseContentIntent = runCatching {
                    fileChooserParams?.createIntent()
                }.getOrNull() ?: Intent(Intent.ACTION_GET_CONTENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = if (wantsImageOrAny) "image/*" else "*/*"
                }
                if (fileChooserParams?.mode == FileChooserParams.MODE_OPEN_MULTIPLE) {
                    baseContentIntent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                }

                val chooser = Intent(Intent.ACTION_CHOOSER).apply {
                    putExtra(Intent.EXTRA_INTENT, baseContentIntent)
                    putExtra(Intent.EXTRA_TITLE, "Choose file or capture")
                    cameraIntent?.let { cap ->
                        putExtra(Intent.EXTRA_INITIAL_INTENTS, arrayOf(cap))
                    }
                }

                return try {
                    fileChooserLauncher.launch(chooser)
                    true
                } catch (_: Exception) {
                    pendingFilePathCallback?.onReceiveValue(null)
                    pendingFilePathCallback = null
                    pendingCameraOutputUri = null
                    false
                }
            }
        }

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val uri = request?.url ?: return false
                val url = uri.toString()
                val scheme = uri.scheme?.lowercase(Locale.ROOT).orEmpty()

                if (scheme != "http" && scheme != "https") {
                    return true
                }

                val destHost = uri.host?.lowercase(Locale.ROOT).orEmpty()
                if (SearchEngineManager.isSupportedSearchHost(destHost)) {
                    SearchEngineManager.detectSafeSearchChangeFromGoogleUrl(url)?.let { detected ->
                        SearchEngineManager.setUniversalSafeSearch(
                            this@BrowserActivity,
                            detected,
                            applyCookies = true
                        )
                    }
                    if (!tab.isNavigatingBack && request.isForMainFrame) {
                        val activeSafe = SearchEngineManager.getUniversalSafeSearch(this@BrowserActivity)
                        val enforcedUrl = SearchEngineManager.enforceSafeSearchOnUrl(url, activeSafe)
                        val loopKey = SearchEngineManager.extractSafeSearchLoopKey(url)
                            ?.let { "$it|${activeSafe.prefValue}" }
                        val alreadyHandledKey = loopKey != null && tab.lastSafeSearchRewriteKey == loopKey
                        if (enforcedUrl != url &&
                            !alreadyHandledKey &&
                            tab.lastSafeSearchRewrittenUrl != url &&
                            tab.lastSafeSearchRewrittenUrl != enforcedUrl
                        ) {
                            tab.lastSafeSearchRewrittenUrl = url
                            tab.lastSafeSearchRewriteKey = loopKey
                            SearchEngineManager.applyAllEngineSafeSearchCookies(activeSafe)
                            (view ?: tab.webView).loadUrl(enforcedUrl)
                            return true
                        }
                    }
                    return false
                }

                if (AppPreferences.isAdBlockerEnabled(this@BrowserActivity) && AdBlocker.isAdHost(destHost)) {
                    return true
                }

                val currentHost = tab.currentUrl?.let {
                    runCatching { URI(it).host?.lowercase(Locale.ROOT) }.getOrNull()
                }.orEmpty()

                if (isYouTubeHost(destHost) && currentHost.isNotBlank() && !isYouTubeHost(currentHost)) {
                    val hit = view?.hitTestResult
                    val isDirectMatchingAnchorTap = (hit?.type == WebView.HitTestResult.SRC_ANCHOR_TYPE ||
                        hit?.type == WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE) &&
                        hit.extra?.trim() == url &&
                        !request.isRedirect
                    if (isDirectMatchingAnchorTap || tab.userAllowedYouTubeUrl == url) {
                        tab.userAllowedYouTubeUrl = url
                    } else {
                        return true
                    }
                }

                return false
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                SearchEngineManager.detectSafeSearchChangeFromGoogleUrl(url)?.let { mode ->
                    SearchEngineManager.setUniversalSafeSearch(this@BrowserActivity, mode, applyCookies = false)
                }
                val pageHost = url?.let { runCatching { URI(it).host }.getOrNull() }
                if (url != null && url != tab.currentUrl) {
                    tab.currentUrl = url
                    clearSniffedMedia(tab)
                }
                if (tab.id == activeTabId) {
                    if (!binding.etUrlBar.hasFocus()) {
                        binding.etUrlBar.setText(url)
                    }
                    updateNavButtons()
                    updateBookmarkStar()
                }
                if (!SearchEngineManager.isSupportedSearchHost(pageHost)) {
                    injectChromeCompatibilityScript(view)
                    if (AppPreferences.isAdBlockerEnabled(this@BrowserActivity)) {
                        injectAdBlockerScript(view)
                    }
                }
            }

            override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                super.doUpdateVisitedHistory(view, url, isReload)
                if (!url.isNullOrBlank()) {
                    SearchEngineManager.detectSafeSearchChangeFromGoogleUrl(url)?.let { mode ->
                        SearchEngineManager.setUniversalSafeSearch(this@BrowserActivity, mode, applyCookies = false)
                    }
                    val prevBase = tab.currentUrl?.substringBefore("#")
                    val nextBase = url.substringBefore("#")
                    tab.currentUrl = url
                    if (prevBase != nextBase) {
                        clearSniffedMedia(tab)
                    }
                    if (!view?.title.isNullOrBlank()) {
                        tab.title = view?.title!!
                    }
                    if (tab.id == activeTabId) {
                        if (!binding.etUrlBar.hasFocus()) {
                            binding.etUrlBar.setText(url)
                        }
                        updateNavButtons()
                        updateBookmarkStar()
                    }
                    if (url.startsWith("http://", ignoreCase = true) ||
                        url.startsWith("https://", ignoreCase = true)
                    ) {
                        BrowserHistoryManager.addVisit(
                            title = view?.title?.takeIf { it.isNotBlank() } ?: url,
                            url = url,
                            context = this@BrowserActivity
                        )
                    }
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                tab.isNavigatingBack = false
                SearchEngineManager.detectSafeSearchChangeFromGoogleUrl(url)?.let { mode ->
                    SearchEngineManager.setUniversalSafeSearch(this@BrowserActivity, mode, applyCookies = false)
                }
                val pageHost = url?.let { runCatching { URI(it).host }.getOrNull() }
                if (SearchEngineManager.isSupportedSearchHost(pageHost)) {
                    SearchEngineManager.applyAllEngineSafeSearchCookies(
                        SearchEngineManager.getUniversalSafeSearch(this@BrowserActivity)
                    )
                } else {
                    CookieManager.getInstance().flush()
                }
                if (!url.isNullOrBlank()) {
                    tab.currentUrl = url
                    if (!view?.title.isNullOrBlank()) {
                        tab.title = view?.title!!
                    }
                    if (url.startsWith("http://", ignoreCase = true) ||
                        url.startsWith("https://", ignoreCase = true)
                    ) {
                        BrowserHistoryManager.addVisit(
                            title = view?.title?.takeIf { it.isNotBlank() } ?: url,
                            url = url,
                            context = this@BrowserActivity
                        )
                    }
                }
                if (tab.id == activeTabId) {
                    if (!binding.etUrlBar.hasFocus()) {
                        binding.etUrlBar.setText(url)
                    }
                    updateNavButtons()
                    updateBookmarkStar()
                }
                if (SearchEngineManager.isSupportedSearchHost(pageHost)) {
                    if (isGoogleSafeSearchSettingsUrl(url)) {
                        injectGoogleSafeSearchObserver(view)
                    }
                } else {
                    injectChromeCompatibilityScript(view)
                    if (AppPreferences.isAdBlockerEnabled(this@BrowserActivity)) {
                        injectAdBlockerScript(view)
                    }
                }
            }

            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                val uri = request?.url ?: return super.shouldInterceptRequest(view, request)
                val url = uri.toString()

                if (SearchEngineManager.isGoogleDomain(uri.host)) {
                    SearchEngineManager.detectSafeSearchChangeFromGoogleUrl(url)?.let { detected ->
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed) {
                                SearchEngineManager.setUniversalSafeSearch(
                                    this@BrowserActivity,
                                    detected,
                                    applyCookies = true
                                )
                            }
                        }
                    }
                    return null
                }

                if (LinkAnalyzer.isDisallowedScheme(url)) {
                    return super.shouldInterceptRequest(view, request)
                }

                if (!SearchEngineManager.isSupportedSearchHost(uri.host) &&
                    AppPreferences.isAdBlockerEnabled(this@BrowserActivity) &&
                    AdBlocker.isAdHost(uri.host)
                ) {
                    return WebResourceResponse("", "", null)
                }

                if (request.isForMainFrame && isYouTubeHost(uri.host)) {
                    val currentHost = tab.currentUrl?.let { runCatching { Uri.parse(it).host }.getOrNull() }
                    if (!currentHost.isNullOrBlank() &&
                        !isYouTubeHost(currentHost) &&
                        tab.userAllowedYouTubeUrl != url &&
                        (request.isRedirect || !request.hasGesture())
                    ) {
                        return WebResourceResponse("", "", null)
                    }
                }

                if (isSniffableMediaUrl(uri)) {
                    val headers = request.requestHeaders
                    val reqReferer = headerIgnoreCase(headers, "Referer") ?: tab.currentUrl
                    val reqUa = headerIgnoreCase(headers, "User-Agent") ?: currentUserAgentFor(tab)
                    val reqCookie = headerIgnoreCase(headers, "Cookie")
                        ?: runCatching { CookieManager.getInstance().getCookie(url) }.getOrNull()
                    recordSniffedMedia(
                        tab = tab,
                        url = url,
                        referer = reqReferer,
                        userAgent = reqUa,
                        cookie = reqCookie
                    )
                }

                return super.shouldInterceptRequest(view, request)
            }

            override fun onRenderProcessGone(
                view: WebView?,
                detail: RenderProcessGoneDetail?
            ): Boolean {
                recoverTabFromRendererCrash(tab, view)
                return true
            }
        }

        webView.setDownloadListener { url, userAgent, contentDisposition, mimetype, contentLength ->
            if (LinkAnalyzer.isDisallowedScheme(url)) {
                Toast.makeText(this, "Unsupported blob/data download URL", Toast.LENGTH_SHORT).show()
                return@setDownloadListener
            }

            val fileName = FormatUtils.sanitizeFileName(URLUtil.guessFileName(url, contentDisposition, mimetype))
            val resolvedMime = FormatUtils.guessMimeType(fileName, mimetype)
            val extLabel = fileName.substringAfterLast('.', "").uppercase(Locale.ROOT)
            val pageReferer = tab.webView.url ?: tab.currentUrl
            val effectiveUa = userAgent?.takeIf { it.isNotBlank() } ?: currentUserAgentFor(tab)
            val capturedCookie = runCatching { CookieManager.getInstance().getCookie(url) }.getOrNull()

            val candidate = DownloadCandidate(
                url = url,
                fileName = fileName,
                mimeType = resolvedMime,
                sizeBytes = contentLength,
                referer = pageReferer,
                userAgent = effectiveUa,
                cookie = capturedCookie,
                qualityLabel = extLabel.ifBlank { "File" },
                mediaGroup = FormatUtils.inferMediaGroup(fileName, resolvedMime)
            )
            val info = FileInfo(
                sourceUrl = pageReferer ?: url,
                title = fileName,
                fileName = fileName,
                sizeBytes = contentLength,
                mimeType = resolvedMime,
                isMediaPage = false,
                candidates = LinkAnalyzer.ensureDualAudioOption(listOf(candidate))
            )
            DownloadOptionsBottomSheet.newInstance(
                fileInfo = info,
                userAgent = effectiveUa
            ).show(supportFragmentManager, "browser_download_options")
        }
    }

    private fun recoverTabFromRendererCrash(tab: BrowserTab, deadView: WebView?) {
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            val toDestroy = deadView ?: tab.webView
            binding.webViewTabsContainer.removeView(toDestroy)
            runCatching {
                toDestroy.stopLoading()
                toDestroy.removeAllViews()
                toDestroy.destroy()
            }
            if (tabs.none { it.id == tab.id }) return@runOnUiThread

            val freshWebView = WebView(this).apply {
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
                visibility = if (tab.id == activeTabId) View.VISIBLE else View.GONE
            }
            configureWebView(freshWebView)
            if (tab.isDesktopMode) {
                freshWebView.settings.userAgentString = FormatUtils.DESKTOP_USER_AGENT
            }
            freshWebView.addJavascriptInterface(SafeSearchJsBridge(tab), "MyDownloaderSafeSearch")
            tab.webView = freshWebView
            binding.webViewTabsContainer.addView(freshWebView)
            configureTabClients(tab)
            if (tab.id == activeTabId) {
                freshWebView.bringToFront()
            }
            val restoreUrl = tab.currentUrl?.takeIf {
                it.startsWith("http://", ignoreCase = true) ||
                    it.startsWith("https://", ignoreCase = true)
            } ?: homeUrlForEngine()
            freshWebView.loadUrl(restoreUrl)
        }
    }

    private fun currentUserAgentFor(tab: BrowserTab?): String {
        return tab?.webView?.settings?.userAgentString?.takeIf { it.isNotBlank() }
            ?: if (tab?.isDesktopMode == true) FormatUtils.DESKTOP_USER_AGENT else defaultUserAgent
    }

    private fun isYouTubeHost(host: String?): Boolean {
        val h = host?.lowercase(Locale.ROOT)?.trim().orEmpty()
        return h == "youtu.be" ||
            h.endsWith(".youtu.be") ||
            h == "youtube.com" ||
            h.endsWith(".youtube.com") ||
            h == "youtube-nocookie.com" ||
            h.endsWith(".youtube-nocookie.com")
    }

    private fun injectChromeCompatibilityScript(view: WebView?) {
        view?.evaluateJavascript(CHROME_NAVIGATOR_SHIM_JS, null)
    }

    private fun injectAdBlockerScript(view: WebView?) {
        view?.evaluateJavascript(AD_COSMETIC_JS, null)
    }

    private fun injectGoogleSafeSearchObserver(view: WebView?) {
        view?.evaluateJavascript(GOOGLE_SAFESEARCH_OBSERVER_JS, null)
    }

    private fun applyQuickSafeSearchSelection(mode: UniversalSafeSearch) {
        SearchEngineManager.setUniversalSafeSearch(this, mode, applyCookies = true)
        Toast.makeText(this, "SafeSearch: ${mode.displayName}", Toast.LENGTH_SHORT).show()

        val tab = activeTab() ?: return
        val curUrl = tab.webView.url ?: tab.currentUrl ?: return
        val host = runCatching { URI(curUrl).host }.getOrNull()
        tab.lastSafeSearchRewrittenUrl = null
        tab.lastSafeSearchRewriteKey = null
        if (SearchEngineManager.isSupportedSearchHost(host)) {
            val updated = SearchEngineManager.enforceSafeSearchOnUrl(curUrl, mode)
            if (updated != curUrl) {
                tab.webView.loadUrl(updated)
            } else {
                val engine = SearchEngineManager.detectEngineForHost(host)
                if (engine != null && engine != SearchEngine.GOOGLE && curUrl.trimEnd('/') == engine.homeUrl) {
                    tab.webView.loadUrl(SearchEngineManager.buildHomeUrl(engine, mode))
                } else {
                    tab.webView.reload()
                }
            }
        }
    }

    private fun showBrowserOverflowMenu() {
        val popup = PopupMenu(this, binding.btnBrowserMenu)
        val menu = popup.menu
        val currentSafe = SearchEngineManager.getUniversalSafeSearch(this)
        val currentEngine = SearchEngineManager.getSelectedEngine(this)

        menu.add(0, 100, 0, "Engine: ${currentEngine.displayName}")

        val itemOff = menu.add(1, 101, 1, "SafeSearch: Off")
        val itemModerate = menu.add(1, 102, 2, "SafeSearch: Moderate")
        val itemStrict = menu.add(1, 103, 3, "SafeSearch: Strict")
        menu.setGroupCheckable(1, true, true)
        when (currentSafe) {
            UniversalSafeSearch.OFF -> itemOff.isChecked = true
            UniversalSafeSearch.MODERATE -> itemModerate.isChecked = true
            UniversalSafeSearch.STRICT -> itemStrict.isChecked = true
        }

        val active = activeTab()
        val itemDesktop = menu.add(2, 202, 4, "Desktop Mode").apply {
            isCheckable = true
            isChecked = active?.isDesktopMode == true
        }
        menu.add(2, 203, 5, "Tabs & Bookmarks")

        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                100 -> {
                    openSearchEnginePicker()
                    true
                }
                101 -> {
                    applyQuickSafeSearchSelection(UniversalSafeSearch.OFF)
                    true
                }
                102 -> {
                    applyQuickSafeSearchSelection(UniversalSafeSearch.MODERATE)
                    true
                }
                103 -> {
                    applyQuickSafeSearchSelection(UniversalSafeSearch.STRICT)
                    true
                }
                202 -> {
                    itemDesktop.isChecked = !(active?.isDesktopMode == true)
                    binding.btnDesktop.performClick()
                    true
                }
                203 -> {
                    TabsAndBookmarksBottomSheet.newInstance(
                        tabs = buildTabSummaries(),
                        startOnBookmarks = true
                    ).show(supportFragmentManager, "tabs_bookmarks_sheet")
                    true
                }
                else -> false
            }
        }
        popup.show()
    }

    private fun headerIgnoreCase(headers: Map<String, String>?, name: String): String? {
        if (headers == null) return null
        return headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }
            ?.value?.takeIf { it.isNotBlank() }
    }

    private fun setupControls() {
        syncSearchEngineChip()
        binding.btnSearchEngine.setOnClickListener { openSearchEnginePicker() }
        binding.btnCloseBrowser.setOnClickListener { finish() }

        binding.btnBack.setOnClickListener {
            activeTab()?.let { navigateBackCleanly(it) }
        }

        binding.btnForward.setOnClickListener {
            val wv = activeTab()?.webView ?: return@setOnClickListener
            if (wv.canGoForward()) wv.goForward()
        }

        binding.btnBookmarkStar.setOnClickListener {
            val tab = activeTab() ?: return@setOnClickListener
            val currentUrl = (tab.webView.url ?: tab.currentUrl)?.trim()
            if (currentUrl.isNullOrBlank() ||
                (!currentUrl.startsWith("http://", ignoreCase = true) &&
                    !currentUrl.startsWith("https://", ignoreCase = true))
            ) {
                Toast.makeText(this, "Open a webpage first", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val title = tab.webView.title?.takeIf { it.isNotBlank() } ?: tab.title
            val saved = BookmarkManager.toggleBookmark(title, currentUrl, this)
            updateBookmarkStar()
            Toast.makeText(
                this,
                if (saved) "Bookmark saved" else "Bookmark removed",
                Toast.LENGTH_SHORT
            ).show()
        }

        binding.btnBookmarkStar.setOnLongClickListener {
            TabsAndBookmarksBottomSheet.newInstance(
                tabs = buildTabSummaries(),
                startOnBookmarks = true
            ).show(supportFragmentManager, "tabs_bookmarks_sheet")
            true
        }

        binding.btnTabCounter.setOnClickListener {
            TabsAndBookmarksBottomSheet.newInstance(
                tabs = buildTabSummaries(),
                startOnBookmarks = false
            ).show(supportFragmentManager, "tabs_bookmarks_sheet")
        }

        binding.btnReload.setOnClickListener {
            val tab = activeTab() ?: return@setOnClickListener
            clearSniffedMedia(tab)
            tab.webView.reload()
        }

        binding.btnDesktop.setOnClickListener {
            val tab = activeTab() ?: return@setOnClickListener
            tab.isDesktopMode = !tab.isDesktopMode
            tab.webView.settings.userAgentString = if (tab.isDesktopMode) {
                FormatUtils.DESKTOP_USER_AGENT
            } else {
                defaultUserAgent
            }
            syncDesktopButtonColor(tab)
            clearSniffedMedia(tab)
            tab.webView.reload()
            Toast.makeText(
                this,
                if (tab.isDesktopMode) "Desktop Mode ON" else "Desktop Mode OFF",
                Toast.LENGTH_SHORT
            ).show()
        }

        binding.btnBrowserMenu.setOnClickListener {
            showBrowserOverflowMenu()
        }

        binding.etUrlBar.setOnEditorActionListener { v, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_DONE) {
                val query = binding.etUrlBar.text?.toString()?.trim().orEmpty()
                if (query.isNotBlank()) {
                    val tab = activeTab() ?: createNewTab(switchToIt = true)
                    loadQueryOrUrlInTab(tab, query)
                    v.clearFocus()
                    val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
                    imm.hideSoftInputFromWindow(v.windowToken, 0)
                }
                true
            } else {
                false
            }
        }

        binding.fabBrowserDownload.setOnClickListener {
            val tab = activeTab() ?: return@setOnClickListener
            val currentUrl = tab.webView.url ?: tab.currentUrl
            if (currentUrl.isNullOrBlank()) {
                Snackbar.make(binding.browserRoot, "Load a webpage first", Snackbar.LENGTH_SHORT)
                    .setAnchorView(binding.fabBrowserDownload)
                    .show()
                return@setOnClickListener
            }

            val pageTitle = tab.webView.title?.takeIf { it.isNotBlank() } ?: "Detected Media"
            val uaSnapshot = currentUserAgentFor(tab)

            val normalizedForExtractor = LinkAnalyzer.stripYouTubeTrackingParams(currentUrl)
            val isExtractorSupportedVideo =
                runCatching { NewPipe.getServiceByUrl(normalizedForExtractor) }.isSuccess ||
                    LinkAnalyzer.extractYouTubeVideoId(currentUrl) != null ||
                    LinkAnalyzer.extractVimeoVideoId(currentUrl) != null

            val filteredSniffed = synchronized(tab.sniffedCandidates) {
                tab.sniffedCandidates.values.filterNot { isThumbnailOrIconUrl(it.url) }
            }

            if (isExtractorSupportedVideo) {
                analyzeCurrentPageInBrowser(tab, currentUrl, pageTitle, uaSnapshot)
            } else if (filteredSniffed.isNotEmpty()) {
                resolveAndOpenSniffed(tab, filteredSniffed, currentUrl, pageTitle, uaSnapshot)
            } else {
                analyzeCurrentPageInBrowser(tab, currentUrl, pageTitle, uaSnapshot)
            }
        }

        setupDraggableDownloadFab()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupDraggableDownloadFab() {
        val fab = binding.fabBrowserDownload
        val parent = binding.webContentContainer
        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop.toFloat()
        val edgeMarginPx = 8f * resources.displayMetrics.density

        fun computeBounds(): FloatArray? {
            val pw = parent.width.toFloat()
            val ph = parent.height.toFloat()
            val fw = fab.width.toFloat()
            val fh = fab.height.toFloat()
            if (pw <= 0f || ph <= 0f || fw <= 0f || fh <= 0f) return null

            val topInsetRel = (binding.browserAppBar.bottom - parent.top).coerceAtLeast(0).toFloat()
            val minX = edgeMarginPx
            val maxX = (pw - fw - edgeMarginPx).coerceAtLeast(minX)
            val minY = topInsetRel + edgeMarginPx
            val maxY = (ph - fh - edgeMarginPx).coerceAtLeast(minY)
            return floatArrayOf(minX, maxX, minY, maxY)
        }

        fun applySavedFabPosition() {
            val bounds = computeBounds() ?: return
            val prefs = getSharedPreferences(PREFS_BROWSER_FAB, MODE_PRIVATE)
            if (!prefs.contains(KEY_FAB_X_RATIO) || !prefs.contains(KEY_FAB_Y_RATIO)) return

            val xRatio = prefs.getFloat(KEY_FAB_X_RATIO, 1f).coerceIn(0f, 1f)
            val yRatio = prefs.getFloat(KEY_FAB_Y_RATIO, 1f).coerceIn(0f, 1f)
            val (minX, maxX, minY, maxY) = bounds
            fab.x = minX + xRatio * (maxX - minX)
            fab.y = minY + yRatio * (maxY - minY)
        }

        fun saveFabPosition(x: Float, y: Float, bounds: FloatArray) {
            val (minX, maxX, minY, maxY) = bounds
            val spanX = (maxX - minX).coerceAtLeast(1f)
            val spanY = (maxY - minY).coerceAtLeast(1f)
            val xRatio = ((x - minX) / spanX).coerceIn(0f, 1f)
            val yRatio = ((y - minY) / spanY).coerceIn(0f, 1f)
            getSharedPreferences(PREFS_BROWSER_FAB, MODE_PRIVATE)
                .edit()
                .putFloat(KEY_FAB_X_RATIO, xRatio)
                .putFloat(KEY_FAB_Y_RATIO, yRatio)
                .apply()
        }

        fab.post { applySavedFabPosition() }

        fab.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            if (!isFabDragging) {
                fab.post {
                    if (!isFabDragging && !isFinishing && !isDestroyed) {
                        applySavedFabPosition()
                    }
                }
            }
        }

        var downRawX = 0f
        var downRawY = 0f
        var startX = 0f
        var startY = 0f

        fab.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startX = view.x
                    startY = view.y
                    isFabDragging = false
                    view.isPressed = true
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (!isFabDragging && hypot(dx.toDouble(), dy.toDouble()) > touchSlop) {
                        isFabDragging = true
                        view.isPressed = false
                        view.parent?.requestDisallowInterceptTouchEvent(true)
                    }
                    if (isFabDragging) {
                        val bounds = computeBounds()
                        if (bounds != null) {
                            val (minX, maxX, minY, maxY) = bounds
                            view.x = (startX + dx).coerceIn(minX, maxX)
                            view.y = (startY + dy).coerceIn(minY, maxY)
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    view.isPressed = false
                    view.parent?.requestDisallowInterceptTouchEvent(false)
                    if (!isFabDragging) {
                        view.performClick()
                    } else {
                        val bounds = computeBounds()
                        if (bounds != null) {
                            saveFabPosition(view.x, view.y, bounds)
                        }
                    }
                    isFabDragging = false
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    view.isPressed = false
                    view.parent?.requestDisallowInterceptTouchEvent(false)
                    if (isFabDragging) {
                        val bounds = computeBounds()
                        if (bounds != null) {
                            saveFabPosition(view.x, view.y, bounds)
                        }
                    }
                    isFabDragging = false
                    true
                }
                else -> false
            }
        }
    }

    private fun isThumbnailOrIconUrl(url: String): Boolean {
        val lower = url.lowercase(Locale.ROOT)
        return lower.contains("ytimg.com") ||
            lower.contains("maxresdefault.jpg") ||
            lower.contains("hqdefault.jpg") ||
            lower.contains("favicon")
    }

    private fun analyzeCurrentPageInBrowser(
        tab: BrowserTab,
        pageUrl: String,
        pageTitle: String,
        uaSnapshot: String
    ) {
        binding.fabBrowserDownload.isEnabled = false
        binding.fabBrowserDownload.text = "Analyzing..."
        binding.progressBrowser.visibility = View.VISIBLE
        binding.progressBrowser.isIndeterminate = true

        lifecycleScope.launch {
            val result = LinkAnalyzer(this@BrowserActivity).analyze(pageUrl)
            if (isFinishing || isDestroyed) return@launch

            binding.progressBrowser.isIndeterminate = false
            binding.progressBrowser.visibility = View.GONE
            restoreDownloadFabState()

            result.onSuccess { analyzed ->
                if (analyzed.candidates.isEmpty()) {
                    Snackbar.make(
                        binding.browserRoot,
                        "No downloadable media or files found on this page",
                        Snackbar.LENGTH_LONG
                    ).setAnchorView(binding.fabBrowserDownload).show()
                    return@onSuccess
                }
                val enrichedCandidates = analyzed.candidates.map { cand ->
                    val cookie = cand.cookie?.takeIf { it.isNotBlank() }
                        ?: runCatching { CookieManager.getInstance().getCookie(cand.url) }.getOrNull()
                    cand.copy(
                        referer = cand.referer ?: pageUrl,
                        userAgent = cand.userAgent ?: uaSnapshot,
                        cookie = cookie
                    )
                }
                val updatedInfo = analyzed.copy(
                    title = analyzed.title.ifBlank { pageTitle },
                    candidates = enrichedCandidates
                )
                DownloadOptionsBottomSheet.newInstance(
                    fileInfo = updatedInfo,
                    userAgent = uaSnapshot
                ).show(supportFragmentManager, "browser_analyzed_options")
            }.onFailure { err ->
                Snackbar.make(
                    binding.browserRoot,
                    err.message ?: "No downloadable media or files found on this page",
                    Snackbar.LENGTH_LONG
                ).setAnchorView(binding.fabBrowserDownload).show()
            }
        }
    }

    private fun resolveAndOpenSniffed(
        tab: BrowserTab,
        rawList: List<DownloadCandidate>,
        pageUrl: String,
        pageTitle: String,
        uaSnapshot: String
    ) {
        binding.fabBrowserDownload.isEnabled = false
        binding.fabBrowserDownload.text = "Checking..."
        binding.progressBrowser.visibility = View.VISIBLE
        binding.progressBrowser.isIndeterminate = true

        lifecycleScope.launch {
            val resolvedList = withContext(Dispatchers.IO) {
                resolveSniffedCandidates(rawList, pageUrl, uaSnapshot)
            }
            if (isFinishing || isDestroyed) return@launch

            binding.progressBrowser.isIndeterminate = false
            binding.progressBrowser.visibility = View.GONE
            restoreDownloadFabState()

            val primary = resolvedList.firstOrNull() ?: return@launch
            val info = FileInfo(
                sourceUrl = pageUrl,
                title = pageTitle,
                fileName = primary.fileName,
                sizeBytes = primary.sizeBytes,
                mimeType = primary.mimeType,
                isMediaPage = true,
                candidates = resolvedList
            )
            DownloadOptionsBottomSheet.newInstance(
                fileInfo = info,
                userAgent = primary.userAgent ?: uaSnapshot
            ).show(supportFragmentManager, "browser_sniffed_options")
        }
    }

    private suspend fun resolveSniffedCandidates(
        rawList: List<DownloadCandidate>,
        pageUrl: String?,
        fallbackUa: String
    ): List<DownloadCandidate> = coroutineScope {
        rawList.map { cand ->
            async(Dispatchers.IO) {
                val effectiveReferer = cand.referer ?: pageUrl
                val effectiveUa = cand.userAgent ?: fallbackUa
                val effectiveCookie = cand.cookie?.takeIf { it.isNotBlank() }
                    ?: runCatching { CookieManager.getInstance().getCookie(cand.url) }.getOrNull()

                val probed = probeCandidateWithHeaders(
                    url = cand.url,
                    referer = effectiveReferer,
                    userAgent = effectiveUa,
                    cookie = effectiveCookie
                )

                if (probed != null) {
                    val (resolvedName, resolvedMime, resolvedSize) = probed
                    val finalName = if (cand.isHls && resolvedName.endsWith(".m3u8", ignoreCase = true)) {
                        resolvedName.replace(".m3u8", ".mp4", ignoreCase = true)
                    } else {
                        resolvedName
                    }
                    val finalMime = if (cand.isHls) "video/mp4" else FormatUtils.guessMimeType(finalName, resolvedMime)
                    val extLabel = finalName.substringAfterLast('.', "").uppercase(Locale.ROOT)
                    cand.copy(
                        fileName = finalName,
                        mimeType = finalMime,
                        sizeBytes = resolvedSize,
                        referer = effectiveReferer,
                        userAgent = effectiveUa,
                        cookie = effectiveCookie,
                        qualityLabel = if (cand.isHls) "HLS" else extLabel.ifBlank { cand.qualityLabel },
                        mediaGroup = if (cand.isHls) MediaGroup.VIDEO else FormatUtils.inferMediaGroup(finalName, finalMime)
                    )
                } else {
                    cand.copy(
                        referer = effectiveReferer,
                        userAgent = effectiveUa,
                        cookie = effectiveCookie
                    )
                }
            }
        }.awaitAll()
    }

    private fun probeCandidateWithHeaders(
        url: String,
        referer: String?,
        userAgent: String?,
        cookie: String?
    ): Triple<String, String, Long>? {
        fun buildProbeReq(isHead: Boolean): Request {
            val builder = Request.Builder().url(url)
            if (isHead) builder.head() else builder.get().header("Range", "bytes=0-1")
            if (!userAgent.isNullOrBlank()) builder.header("User-Agent", userAgent)
            if (!referer.isNullOrBlank()) builder.header("Referer", referer)
            if (!cookie.isNullOrBlank()) builder.header("Cookie", cookie)
            return builder.build()
        }

        val headResult = runCatching {
            probeClient.newCall(buildProbeReq(isHead = true)).execute().use { res ->
                if (!res.isSuccessful) return@use null
                val ct = res.header("Content-Type")?.substringBefore(";")?.trim().orEmpty()
                val cl = res.header("Content-Length")?.toLongOrNull() ?: -1L
                val cd = res.header("Content-Disposition")
                val name = LinkAnalyzer.extractFileNameFromHeaders(res.request.url.toString(), cd, ct)
                Triple(name, ct, cl)
            }
        }.getOrNull()

        if (headResult != null && headResult.third > 0L) {
            return headResult
        }

        return runCatching {
            probeClient.newCall(buildProbeReq(isHead = false)).execute().use { res ->
                if (!res.isSuccessful && res.code != 206) return@use headResult
                val ct = res.header("Content-Type")?.substringBefore(";")?.trim().orEmpty()
                val cd = res.header("Content-Disposition")
                val name = LinkAnalyzer.extractFileNameFromHeaders(res.request.url.toString(), cd, ct)
                val rangeTotal = res.header("Content-Range")?.substringAfterLast('/')?.trim()?.toLongOrNull() ?: -1L
                val size = if (res.code == 206) rangeTotal else (res.header("Content-Length")?.toLongOrNull() ?: rangeTotal)
                Triple(name, ct, size)
            }
        }.getOrNull() ?: headResult
    }

    private fun navigateBackCleanly(tab: BrowserTab): Boolean {
        val history = tab.webView.copyBackForwardList()
        val curIdx = history.currentIndex
        if (curIdx <= 0) return false

        var targetIdx = curIdx - 1
        while (targetIdx >= 0) {
            val itemUrl = history.getItemAtIndex(targetIdx)?.url.orEmpty()
            val itemHost = runCatching { Uri.parse(itemUrl).host }.getOrNull()
            val isBlankOrAd = itemUrl.isBlank() ||
                itemUrl.equals("about:blank", ignoreCase = true) ||
                (AppPreferences.isAdBlockerEnabled(this) && AdBlocker.isAdHost(itemHost))
            if (!isBlankOrAd) {
                break
            }
            targetIdx--
        }

        if (targetIdx < 0) return false
        val steps = targetIdx - curIdx
        tab.isNavigatingBack = true
        tab.webView.goBackOrForward(steps)
        tab.webView.postDelayed({
            tab.isNavigatingBack = false
        }, 1200L)
        return true
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val tab = activeTab()
                if (tab != null && navigateBackCleanly(tab)) {
                    return
                }
                isEnabled = false
                onBackPressedDispatcher.onBackPressed()
            }
        })
    }

    private fun loadQueryOrUrlInTab(tab: BrowserTab, input: String) {
        val trimmed = LinkAnalyzer.unwrapUrl(input)
        val looksLikeUrl = input.trim().startsWith("http://", ignoreCase = true) ||
            input.trim().startsWith("https://", ignoreCase = true) ||
            (!input.trim().contains(" ") && Patterns.WEB_URL.matcher(input.trim()).matches())

        val activeSafe = SearchEngineManager.getUniversalSafeSearch(this)
        val rawTarget = if (looksLikeUrl) {
            trimmed
        } else {
            AppPreferences.getSearchUrl(this, input.trim())
        }
        val target = SearchEngineManager.enforceSafeSearchOnUrl(rawTarget, activeSafe)
        val targetHost = runCatching { URI(target).host }.getOrNull()
        if (SearchEngineManager.isSupportedSearchHost(targetHost)) {
            SearchEngineManager.applyAllEngineSafeSearchCookies(activeSafe)
        }
        tab.lastSafeSearchRewrittenUrl = null
        tab.lastSafeSearchRewriteKey = null
        tab.userAllowedYouTubeUrl = target
        tab.webView.loadUrl(target)
    }

    private fun isSniffableMediaUrl(uri: Uri): Boolean {
        val url = uri.toString()
        if (isThumbnailOrIconUrl(url)) return false
        val path = uri.path?.lowercase(Locale.ROOT).orEmpty()
        return SNIFF_EXTENSIONS.any { ext ->
            path.endsWith(ext) || url.contains("$ext?", ignoreCase = true)
        }
    }

    private fun recordSniffedMedia(
        tab: BrowserTab,
        url: String,
        referer: String?,
        userAgent: String?,
        cookie: String?
    ) {
        synchronized(tab.sniffedCandidates) {
            val existing = tab.sniffedCandidates[url]
            if (existing != null) {
                tab.sniffedCandidates[url] = existing.copy(
                    referer = referer ?: existing.referer,
                    userAgent = userAgent ?: existing.userAgent,
                    cookie = cookie ?: existing.cookie
                )
                return
            }
            val fileName = LinkAnalyzer.extractFileNameFromHeaders(url, null, null)
            val mimeType = FormatUtils.guessMimeType(fileName, null)
            val extLabel = fileName.substringAfterLast('.', "").uppercase(Locale.ROOT)
            val isHls = url.contains(".m3u8", ignoreCase = true)
            tab.sniffedCandidates[url] = DownloadCandidate(
                url = url,
                fileName = if (isHls) fileName.replace(".m3u8", ".mp4", ignoreCase = true) else fileName,
                mimeType = if (isHls) "video/mp4" else mimeType,
                sizeBytes = -1L,
                referer = referer,
                userAgent = userAgent,
                cookie = cookie,
                qualityLabel = if (isHls) "HLS" else extLabel.ifBlank { "File" },
                mediaGroup = if (isHls) MediaGroup.VIDEO else FormatUtils.inferMediaGroup(fileName, mimeType),
                isHls = isHls
            )
        }
        if (tab.id == activeTabId) {
            runOnUiThread {
                if (!isFinishing && !isDestroyed && tab.id == activeTabId) {
                    restoreDownloadFabState()
                }
            }
        }
    }

    private fun restoreDownloadFabState() {
        val tab = activeTab()
        val count = if (tab != null) synchronized(tab.sniffedCandidates) { tab.sniffedCandidates.size } else 0
        binding.fabBrowserDownload.isEnabled = true
        binding.fabBrowserDownload.visibility = View.VISIBLE
        binding.fabBrowserDownload.text = if (count > 0) "Download ($count)" else "Download"
        val tintColor = ContextCompat.getColor(
            this,
            if (count > 0) R.color.app_accent else R.color.app_primary
        )
        binding.fabBrowserDownload.backgroundTintList = ColorStateList.valueOf(tintColor)
    }

    private fun clearSniffedMedia(tab: BrowserTab) {
        synchronized(tab.sniffedCandidates) {
            tab.sniffedCandidates.clear()
        }
        if (tab.id == activeTabId) {
            restoreDownloadFabState()
        }
    }

    private fun updateNavButtons() {
        val wv = activeTab()?.webView
        binding.btnBack.alpha = if (wv?.canGoBack() == true) 1.0f else 0.45f
        binding.btnForward.alpha = if (wv?.canGoForward() == true) 1.0f else 0.45f
    }

    override fun onDownloadQueued(item: DownloadItem) {
        Snackbar.make(binding.browserRoot, "Queued: ${item.fileName}", Snackbar.LENGTH_LONG)
            .setAnchorView(binding.fabBrowserDownload)
            .setAction("Queue") {
                val mainIntent = Intent(this, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                    putExtra(MainActivity.EXTRA_OPEN_TAB, R.id.nav_queue)
                }
                startActivity(mainIntent)
                finish()
            }
            .show()
    }

    override fun onSelectTab(tabId: String) {
        switchToTab(tabId)
    }

    override fun onCloseTab(tabId: String): List<TabsAndBookmarksBottomSheet.TabSummary> {
        val index = tabs.indexOfFirst { it.id == tabId }
        if (index != -1) {
            val removed = tabs.removeAt(index)
            binding.webViewTabsContainer.removeView(removed.webView)
            runCatching {
                removed.webView.stopLoading()
                removed.webView.loadUrl("about:blank")
                removed.webView.removeAllViews()
                removed.webView.destroy()
            }
            if (tabs.isEmpty()) {
                createNewTab(initialUrl = homeUrlForEngine(), switchToIt = true)
            } else if (activeTabId == tabId) {
                val fallbackIndex = (index - 1).coerceIn(0, tabs.lastIndex)
                switchToTab(tabs[fallbackIndex].id)
            } else {
                updateTabCounter()
            }
        }
        return buildTabSummaries()
    }

    override fun onCreateNewTab() {
        createNewTab(initialUrl = homeUrlForEngine(), switchToIt = true)
    }

    override fun onOpenBookmark(url: String) {
        val tab = activeTab() ?: createNewTab(initialUrl = url, switchToIt = true)
        loadQueryOrUrlInTab(tab, url)
    }

    override fun onBookmarkDeleted() {
        updateBookmarkStar()
    }

    override fun onSearchEngineSelected(engine: SearchEngine, safeSearch: UniversalSafeSearch) {
        syncSearchEngineChip()
        SearchEngineManager.applyAllEngineSafeSearchCookies(safeSearch)
        val tab = activeTab() ?: createNewTab(switchToIt = true)
        tab.lastSafeSearchRewrittenUrl = null
        tab.lastSafeSearchRewriteKey = null
        val targetUrl = SearchEngineManager.buildHomeUrl(engine, safeSearch)
        tab.webView.loadUrl(targetUrl)
        Toast.makeText(this, "Search Engine: ${engine.displayName}", Toast.LENGTH_SHORT).show()
    }

    override fun onUniversalSafeSearchChanged(safeSearch: UniversalSafeSearch) {
        applyQuickSafeSearchSelection(safeSearch)
    }

    override fun onPause() {
        runCatching { CookieManager.getInstance().flush() }
        super.onPause()
    }

    override fun onDestroy() {
        pendingFilePathCallback?.onReceiveValue(null)
        pendingFilePathCallback = null
        pendingPermissionRequest?.deny()
        pendingPermissionRequest = null
        for (tab in tabs) {
            runCatching {
                tab.webView.stopLoading()
                tab.webView.removeAllViews()
                tab.webView.destroy()
            }
        }
        tabs.clear()
        super.onDestroy()
    }
}
