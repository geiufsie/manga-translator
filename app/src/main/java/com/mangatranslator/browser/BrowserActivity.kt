package com.mangatranslator.browser

import android.annotation.SuppressLint
import android.app.Dialog
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.provider.MediaStore
import android.text.InputType
import android.text.TextUtils
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.Window
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.webkit.ProfileStore
import androidx.webkit.ScriptHandler
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.mangatranslator.MainActivity
import com.mangatranslator.R
import com.mangatranslator.service.QuickPanelUiKit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * Embedded multi-tab browser tailored for manga reading & translation:
 *  - Monochrome dark Start Page with saved sites grid & recent history.
 *  - Multi-tab support with incognito tabs (isolated WebView profile when supported).
 *  - Copy/share/open-in-external-browser actions and translated-first image saving / file downloads.
 *  - In-browser switcher to launch **Overlay mode** (for external apps).
 *  - DoH (OkHttp) + HTTP/SOCKS5 Proxy (WebKit ProxyController) anti-blocking networking.
 *  - Inline DOM image translation toggle on the toolbar.
 */
class BrowserActivity : AppCompatActivity() {

    companion object {
        const val TAG = "MTBrowser"
        private const val STATE_LAST_URL = "state_last_url"
        private const val INCOGNITO_PROFILE_NAME = "mt_incognito"
        private const val INCOGNITO_ACCENT = 0xFFA78BFA.toInt()
        private const val INCOGNITO_BG = 0xFF14111D.toInt()
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val tabManager = BrowserTabManager()
    private val tabWebViews = linkedMapOf<Int, WebView>()
    private val tabCookieManagers = ConcurrentHashMap<Int, CookieManager>()
    private val tabShieldScripts = ConcurrentHashMap<Int, ScriptHandler>()
    private val tabThumbnails = HashMap<Int, Bitmap>()
    private val tabPaused = mutableSetOf<Int>()
    private lateinit var prefs: android.content.SharedPreferences
    private lateinit var kit: QuickPanelUiKit
    private lateinit var toolbar: LinearLayout
    private lateinit var toolbarSpacer: View
    private lateinit var toolbarDivider: View
    private lateinit var backBtn: ImageView
    private lateinit var appIconView: ImageView
    private lateinit var incognitoChip: ImageView
    private lateinit var tabCountBtn: FrameLayout
    private lateinit var tabCountText: TextView
    private lateinit var tabCountBox: View
    private lateinit var contentFrame: FrameLayout
    private lateinit var pullRefreshLayout: BrowserPullToRefreshLayout
    private var webView: WebView? = null
    private var webViewFallbackView: View? = null
    private lateinit var startPageView: BrowserStartPageView
    private lateinit var urlBar: EditText
    private lateinit var progressBar: ProgressBar
    private lateinit var inlineToggleBtn: BrowserUi.InlineProgressPillView
    private lateinit var preloadStripView: BrowserUi.PreloadProgressStripView
    private lateinit var errorBanner: LinearLayout
    private lateinit var errorBannerText: TextView
    private lateinit var inlineTranslator: InlineWebTranslator
    private lateinit var pageTextTranslator: WebPageTextTranslator

    private var isStartPageVisible = true
    private var webViewPaused = false
    private var lastActiveUrl: String? = null
    private var singlePageAlignJob: Job? = null

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences(BrowserStorage.PREFS_NAME, Context.MODE_PRIVATE)
        BrowserStorage.ensureDefaultBookmarks(prefs)

        val density = resources.displayMetrics.density
        val dp = { v: Int -> (v * density).toInt() }
        kit = QuickPanelUiKit(this, dp)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        BrowserUi.applyDarkSystemBars(this, kit.BG, kit.BG)

        // Detect system VPN before applying DoH/Proxy so VPN traffic stays on native Chromium
        val vpnActive = BrowserNetworkManager.refreshVpnState(this)
        val netSettings = BrowserNetworkConfig.load(prefs)
        BrowserNetworkManager.applySettings(netSettings, mainExecutor)
        BrowserAdBlocker.setAllowlistedHosts(BrowserStorage.getAdBlockAllowlist(prefs))
        BrowserAdBlocker.setEnabled(BrowserStorage.isAdBlockEnabled(prefs))
        scope.launch { BrowserAdBlockFilters.loadCachedOrRefresh(applicationContext) }
        Log.i(TAG, "BrowserActivity opened | ${BrowserNetworkConfig.summary(netSettings, vpnActive)} adBlock=${BrowserAdBlocker.isEnabled()} rules=${BrowserAdBlocker.getCompiledRuleCount()}")

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(kit.BG)
        }

        // --- TOP TOOLBAR ---
        toolbar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(kit.BG)
            setPadding(dp(8), dp(6), dp(8), dp(6))
        }

        backBtn = BrowserUi.iconView(this, kit, BrowserUi.Icon.BACK, "Quay lại", sizeDp = 36, iconPaddingDp = 8) {
            handleBackNavigation()
        }
        appIconView = ImageView(this).apply {
            contentDescription = "Trang chủ"
            scaleType = ImageView.ScaleType.FIT_CENTER
            setImageDrawable(ContextCompat.getDrawable(this@BrowserActivity, R.mipmap.ic_launcher))
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, dp(7).toFloat())
                }
            }
            foreground = kit.rippleBg(null, 7)
            isClickable = true
            isFocusable = true
            setOnClickListener {
                hideKeyboard()
                showStartPage(clearSavedLastUrl = true)
            }
        }
        val initSym = currentSourceSymbol()
        inlineToggleBtn = BrowserUi.InlineProgressPillView(this, kit, 16).apply {
            text = initSym
            setLabelMinWidth(dp(36))
            setLabelTextSizeSp(13f)
            setLabelPadding(dp(10), dp(4), dp(10), dp(4))
            updateState(enabled = false, done = 0, total = 0, busy = false, itemProgress = 0f, langSymbol = initSym)
            setOnClickListener {
                val next = !inlineTranslator.enabled
                BrowserStorage.setInlineAutoTranslate(prefs, next)
                inlineTranslator.setEnabled(next, triggerScan = !isStartPageVisible)
                Toast.makeText(
                    this@BrowserActivity,
                    if (next) "Đã bật tự dịch" else "Đã tắt tự dịch",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
        toolbar.addView(backBtn)
        toolbar.addView(appIconView, LinearLayout.LayoutParams(dp(28), dp(28)).apply {
            marginStart = dp(4)
            marginEnd = dp(4)
        })
        toolbar.addView(inlineToggleBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(32)).apply {
            marginStart = dp(2)
            marginEnd = dp(4)
        })

        toolbarSpacer = View(this).apply { visibility = View.GONE }
        toolbar.addView(toolbarSpacer, LinearLayout.LayoutParams(0, 1, 1f))

        urlBar = EditText(this).apply {
            hint = "Tìm kiếm hoặc nhập địa chỉ"
            setHintTextColor(kit.MUTED_FG)
            setTextColor(kit.CARD_FG)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            isSingleLine = true
            setSelectAllOnFocus(true)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            imeOptions = EditorInfo.IME_ACTION_GO
            background = kit.borderedBg(kit.SEC_50, kit.BORDER, 19, 1)
            setPadding(dp(12), dp(7), dp(12), dp(7))
            setOnEditorActionListener { _, actionId, event ->
                if (actionId == EditorInfo.IME_ACTION_GO || (event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)) {
                    navigateTo(text.toString())
                    hideKeyboard()
                    true
                } else false
            }
        }
        toolbar.addView(urlBar, LinearLayout.LayoutParams(0, dp(38), 1f).apply {
            marginStart = dp(4)
            marginEnd = dp(4)
        })

        incognitoChip = BrowserUi.iconView(
            this, kit, BrowserUi.Icon.INCOGNITO, "Chế độ ẩn danh",
            tint = INCOGNITO_ACCENT, sizeDp = 26, iconPaddingDp = 4
        ).apply {
            visibility = View.GONE
        }
        toolbar.addView(incognitoChip, LinearLayout.LayoutParams(dp(26), dp(26)).apply {
            marginEnd = dp(2)
        })

        tabCountBox = View(this).apply {
            background = kit.borderedBg(Color.TRANSPARENT, kit.CARD_FG, 6, 1)
        }
        tabCountText = TextView(this).apply {
            text = "1"
            gravity = Gravity.CENTER
            setTextColor(kit.CARD_FG)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.DEFAULT_BOLD
            isSingleLine = true
        }
        tabCountBtn = FrameLayout(this).apply {
            contentDescription = "Danh sách tab"
            background = kit.rippleBg(null, 18)
            isClickable = true
            isFocusable = true
            addView(tabCountBox, FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER))
            addView(tabCountText, FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER))
            setOnClickListener { showTabSwitcherSheet() }
        }
        toolbar.addView(tabCountBtn, LinearLayout.LayoutParams(dp(36), dp(36)))

        toolbar.addView(
            BrowserUi.iconView(this, kit, BrowserUi.Icon.SETTINGS, "Cài đặt", sizeDp = 36, iconPaddingDp = 8) {
                openSettingsSheet()
            }
        )
        toolbar.addView(
            BrowserUi.iconView(this, kit, BrowserUi.Icon.MORE, "Menu", sizeDp = 36, iconPaddingDp = 8) {
                showMenuDialog()
            }
        )
        root.addView(toolbar)

        toolbarDivider = View(this).apply {
            setBackgroundColor(kit.BORDER)
            visibility = View.GONE
        }
        root.addView(toolbarDivider, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1))

        // Ultra-slim 4dp centered 5-slot strip ([prev2, prev1, current, next1, next2])
        preloadStripView = BrowserUi.PreloadProgressStripView(this, kit).apply {
            visibility = View.GONE
        }
        root.addView(preloadStripView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(4)).apply {
            marginStart = dp(8)
            marginEnd = dp(8)
            topMargin = dp(1)
            bottomMargin = dp(1)
        })

        // Progress bar
        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            visibility = View.GONE
            progressTintList = android.content.res.ColorStateList.valueOf(kit.PRIMARY)
            progressBackgroundTintList = android.content.res.ColorStateList.valueOf(kit.BG)
        }
        root.addView(progressBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(2)))

        // Solid slim network error strip docked below progressBar so it never overlaps webpage text
        errorBanner = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF1F1415.toInt())
            visibility = View.GONE
        }
        val errorBannerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(7), dp(8), dp(7))
        }
        errorBannerText = TextView(this).apply {
            text = "Không tải được trang"
            setTextColor(0xFFFCA5A5.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        }
        errorBannerRow.addView(errorBannerText, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        errorBannerRow.addView(TextView(this).apply {
            text = "Mạng"
            setTextColor(kit.CARD_FG)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            background = kit.rippleBg(kit.borderedBg(kit.SECONDARY, kit.BORDER, 8, 1), 8)
            setPadding(dp(11), dp(5), dp(11), dp(5))
            setOnClickListener {
                errorBanner.visibility = View.GONE
                openSettingsSheet(expandNetwork = true)
            }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginEnd = dp(4)
        })
        errorBannerRow.addView(
            BrowserUi.iconView(this, kit, BrowserUi.Icon.CLOSE, "Đóng", tint = kit.MUTED_FG, sizeDp = 30, iconPaddingDp = 7) {
                errorBanner.visibility = View.GONE
            }
        )
        errorBanner.addView(errorBannerRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        errorBanner.addView(View(this).apply {
            setBackgroundColor(0xFF4A2626.toInt())
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1))
        root.addView(errorBanner, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // WebView (wrapped in pull-to-refresh) + Start Page container
        contentFrame = FrameLayout(this)
        pullRefreshLayout = BrowserPullToRefreshLayout(
            context = this,
            kit = kit,
            canPull = { !isStartPageVisible && webView != null && webViewFallbackView == null },
            canChildScrollUp = {
                val wv = webView
                wv == null || wv.scrollY > 0 || wv.canScrollVertically(-1)
            },
            onRefresh = {
                val wv = webView
                if (wv == null || isStartPageVisible) {
                    pullRefreshLayout.setRefreshing(false)
                } else {
                    errorBanner.visibility = View.GONE
                    inlineTranslator.onReload()
                    wv.reload()
                }
            }
        )
        contentFrame.addView(
            pullRefreshLayout,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
        createAndAttachWebView(pullRefreshLayout, tabManager.activeTabId, isIncognito = false)
        updateTabUiState()

        startPageView = BrowserStartPageView(
            activity = this,
            prefs = prefs,
            kit = kit,
            onOpenUrl = { raw -> navigateTo(raw) },
            onLaunchOverlay = { launchOverlayMode() },
            onBookmarksChanged = {}
        )
        contentFrame.addView(startPageView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        inlineTranslator = InlineWebTranslator(
            context = applicationContext,
            scope = scope,
            webViewProvider = { webView },
            onProgress = { enabled, done, total, busy, itemProgress, stripSlots ->
                runOnUiThread { updateInlineToggleUi(enabled, done, total, busy, itemProgress, stripSlots) }
            },
            cookieManagerProvider = {
                val active = tabManager.activeTab
                cookieManagerForTab(active.id, active.isIncognito)
            }
        )
        // Always start OFF on cold launch until user taps the toolbar translate button
        BrowserStorage.setInlineAutoTranslate(prefs, false)
        inlineTranslator.setEnabled(false, triggerScan = false)

        pageTextTranslator = WebPageTextTranslator(
            scope = scope,
            webViewProvider = { webView }
        ).apply {
            setLanguages(
                source = BrowserStorage.getWebTranslateSource(prefs),
                target = BrowserStorage.getWebTranslateTarget(prefs)
            )
            if (BrowserStorage.isWebTranslateEnabled(prefs)) {
                setEnabled(true, triggerNow = false)
            }
        }

        root.addView(contentFrame, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            toolbar.setPadding(dp(8) + bars.left, dp(6) + bars.top, dp(8) + bars.right, dp(6))
            errorBanner.setPadding(bars.left, 0, bars.right, 0)
            contentFrame.setPadding(bars.left, 0, bars.right, maxOf(bars.bottom, ime.bottom))
            insets
        }
        setContentView(root)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                handleBackNavigation()
            }
        })

        val restoredUrl = (
            savedInstanceState?.getString(STATE_LAST_URL)
                ?: BrowserStorage.getLastUrl(prefs)
            )?.takeIf {
            it.startsWith("http://", true) || it.startsWith("https://", true)
        }
        if (restoredUrl != null) {
            Log.i(TAG, "Restoring last session URL host=${uriHost(restoredUrl)}")
            navigateTo(restoredUrl)
        } else {
            showStartPage(clearSavedLastUrl = false)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createAndAttachWebView(
        container: FrameLayout,
        tabId: Int = tabManager.activeTabId,
        isIncognito: Boolean = tabManager.getTab(tabId)?.isIncognito == true
    ): WebView? {
        removeWebViewFallback()
        val existing = tabWebViews[tabId]
        if (existing != null) {
            if (tabId == tabManager.activeTabId) {
                webView = existing
                webViewPaused = tabPaused.contains(tabId)
            }
            return existing
        }

        val multiProfileOk = isIncognito && WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)
        val created = runCatching {
            WebView(this).apply {
                setBackgroundColor(Color.WHITE)
                visibility = View.GONE
                if (multiProfileOk) {
                    runCatching {
                        WebViewCompat.setProfile(this, INCOGNITO_PROFILE_NAME)
                        Log.d(TAG, "Tab #$tabId bound to isolated WebView profile=$INCOGNITO_PROFILE_NAME")
                    }.onFailure { e ->
                        Log.w(TAG, "Failed setting incognito profile on tab #$tabId: ${e.message}")
                    }
                }
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.loadWithOverviewMode = true
                settings.useWideViewPort = true
                settings.builtInZoomControls = true
                settings.displayZoomControls = false
                settings.setSupportMultipleWindows(true)
                settings.javaScriptCanOpenWindowsAutomatically = false
                settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                if (isIncognito) {
                    @Suppress("DEPRECATION")
                    settings.saveFormData = false
                    settings.cacheMode = WebSettings.LOAD_NO_CACHE
                    settings.setGeolocationEnabled(false)
                }
            }
        }.getOrElse { e ->
            Log.e(TAG, "Failed creating WebView: ${e.javaClass.simpleName}: ${e.message}", e)
            showWebViewFallback(
                title = "Không khởi tạo được trình duyệt",
                message = "Android System WebView đang gặp lỗi hoặc đang cập nhật. Bạn vẫn có thể dùng chế độ dịch Overlay.",
                reloadUrl = lastActiveUrl
            )
            return null
        }

        val tabCookieManager: CookieManager? = runCatching {
            val cm = if (multiProfileOk) {
                runCatching { WebViewCompat.getProfile(created).cookieManager }.getOrNull()
                    ?: CookieManager.getInstance()
            } else {
                CookieManager.getInstance()
            }
            cm.apply {
                setAcceptCookie(true)
                setAcceptThirdPartyCookies(created, true)
            }
            if (isIncognito && !multiProfileOk) null else cm
        }.onFailure { e ->
            Log.w(TAG, "CookieManager init failed: ${e.javaClass.simpleName}: ${e.message}")
        }.getOrNull()
        if (tabCookieManager != null) {
            tabCookieManagers[tabId] = tabCookieManager
        } else {
            tabCookieManagers.remove(tabId)
        }
        installDocumentStartShield(tabId, created)

        created.setDownloadListener { url, userAgent, contentDisposition, mimetype, contentLength ->
            handleFileDownload(tabId, url, userAgent, contentDisposition, mimetype, contentLength, isIncognito)
        }

        created.setOnLongClickListener { view ->
            if (tabId != tabManager.activeTabId || isStartPageVisible) return@setOnLongClickListener false
            handleWebViewLongClick(tabId, isIncognito, view as WebView)
        }

        created.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                if (tabId != tabManager.activeTabId || isStartPageVisible) return
                progressBar.progress = newProgress
                progressBar.visibility = if (newProgress in 1..99) View.VISIBLE else View.GONE
            }

            override fun onReceivedTitle(view: WebView?, title: String?) {
                val clean = title?.trim().orEmpty()
                if (clean.isNotEmpty() && clean != "about:blank") {
                    tabManager.updateTab(tabId, title = clean)
                }
            }

            override fun onCreateWindow(
                view: WebView?,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: android.os.Message?
            ): Boolean {
                // Block unsolicited popup/ad windows
                Log.d(TAG, "Blocked popup window (isDialog=$isDialog isUserGesture=$isUserGesture)")
                return false
            }
        }
        created.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                if (request == null) return null
                inlineTranslator.interceptVirtualImageRequest(request)?.let { return it }
                BrowserAdBlocker.interceptRequest(request)?.let { return it }
                inlineTranslator.interceptCachedOriginalImage(request)?.let { return it }
                return BrowserNetworkManager.interceptWebViewRequest(
                    request = request,
                    cookieManager = tabCookieManager,
                    flushCookies = !isIncognito
                )
            }

            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val uri = request?.url ?: return false
                val scheme = uri.scheme?.lowercase() ?: ""
                if (scheme == "http" || scheme == "https") {
                    if (BrowserAdBlocker.isAdRedirectUrl(uri.toString())) {
                        BrowserAdBlocker.recordRedirectBlocked(uri.toString())
                        return true
                    }
                    return false
                }
                // Block intent://, market://, and other external redirect traps silently
                Log.d(TAG, "Blocked non-HTTP scheme redirect: $scheme")
                return true
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                if (url.isNullOrBlank() || url == "about:blank") return
                tabManager.updateTab(tabId, url = url, isStartPage = false)
                if (tabId != tabManager.activeTabId) return
                singlePageAlignJob?.cancel()
                lastActiveUrl = url
                errorBanner.visibility = View.GONE
                BrowserAdBlocker.onPageStarted(url)
                inlineTranslator.onPageStarted(url)
                pageTextTranslator.onPageStarted()
                if (!isStartPageVisible) {
                    urlBar.setText(url)
                    Log.d(TAG, "Page start host=${uriHost(url)} incognito=$isIncognito")
                }
            }

            override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                if (url.isNullOrBlank() || (!url.startsWith("http://", true) && !url.startsWith("https://", true))) return
                val prevTab = tabManager.getTab(tabId)
                val prev = prevTab?.url?.takeIf { it.isNotBlank() } ?: if (tabId == tabManager.activeTabId) lastActiveUrl else null
                tabManager.updateTab(tabId, url = url, title = view?.title?.takeIf { it.isNotBlank() }, isStartPage = false)
                if (tabId != tabManager.activeTabId || isStartPageVisible) return
                lastActiveUrl = url
                if (!urlBar.hasFocus()) {
                    urlBar.setText(url)
                }
                val urlChanged = prev == null || BrowserStorage.canonicalUrlKey(prev) != BrowserStorage.canonicalUrlKey(url)
                if (!isIncognito) {
                    if (urlChanged) {
                        BrowserStorage.recordHistory(prefs, view?.title ?: url, url)
                    } else {
                        BrowserStorage.setLastUrl(prefs, url)
                    }
                }
                if (urlChanged) {
                    pageTextTranslator.onSpaNavigation()
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                if (!isIncognito) {
                    BrowserNetworkManager.flushCookies()
                }
                if (tabId != tabManager.activeTabId) return
                if (::pullRefreshLayout.isInitialized) {
                    pullRefreshLayout.setRefreshing(false)
                }
                if (isStartPageVisible) return
                if (url.isNullOrBlank() || url == "about:blank") return
                val mainUrl = view?.url?.takeIf { it.isNotBlank() && it != "about:blank" }
                if (mainUrl != null &&
                    BrowserStorage.canonicalUrlKey(mainUrl) != BrowserStorage.canonicalUrlKey(url)
                ) {
                    Log.d(TAG, "Ignoring subframe/stale Page finish host=${uriHost(url)} main=${uriHost(mainUrl)}")
                    return
                }
                lastActiveUrl = url
                val pageTitle = view?.title?.takeIf { it.isNotBlank() } ?: url
                tabManager.updateTab(tabId, url = url, title = pageTitle, isStartPage = false)
                if (BrowserAdBlocker.isEnabled() && !BrowserAdBlocker.isPausedForHost(uriHost(url))) {
                    view?.evaluateJavascript(BrowserAdBlocker.COSMETIC_HIDE_CSS_JS, null)
                }
                if (!isIncognito) {
                    BrowserStorage.recordHistory(prefs, pageTitle, url)
                }
                urlBar.setText(url)
                Log.d(TAG, "Page finish host=${uriHost(url)} titleLen=${pageTitle.length} blocked=${BrowserAdBlocker.getPageBlockedCount()} incognito=$isIncognito")
                scheduleSinglePageAlign(view)
                inlineTranslator.onPageFinished(url)
                pageTextTranslator.onPageFinished()
            }

            override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                if (tabId != tabManager.activeTabId) return
                if (request?.isForMainFrame == true && !isStartPageVisible) {
                    if (::pullRefreshLayout.isInitialized) {
                        pullRefreshLayout.setRefreshing(false)
                    }
                    val code = error?.errorCode ?: 0
                    val desc = error?.description?.toString().orEmpty()
                    Log.w(TAG, "Main-frame load error host=${uriHost(request.url?.toString())} code=$code desc=$desc")
                    errorBannerText.text = "Không tải được trang"
                    errorBanner.visibility = View.VISIBLE
                }
            }

            override fun onRenderProcessGone(view: WebView?, detail: android.webkit.RenderProcessGoneDetail?): Boolean {
                val crashed = detail?.didCrash() == true
                val reloadTarget = tabManager.getTab(tabId)?.url?.takeIf { it.isNotBlank() } ?: view?.url
                Log.e(TAG, "WebView render process gone (tab=#$tabId didCrash=$crashed host=${uriHost(reloadTarget)})")
                destroyTabWebView(tabId)
                if (tabId == tabManager.activeTabId) {
                    if (::pullRefreshLayout.isInitialized) {
                        pullRefreshLayout.setRefreshing(false)
                    }
                    if (::inlineTranslator.isInitialized) {
                        inlineTranslator.onPause()
                    }
                    progressBar.visibility = View.GONE
                    errorBanner.visibility = View.GONE
                    showWebViewFallback(
                        title = "Trình duyệt đã bị dừng",
                        message = if (crashed) {
                            "Tiến trình hiển thị web gặp sự cố. Nhấn Tải lại để mở lại trang."
                        } else {
                            "Hệ thống tạm thu hồi bộ nhớ trình duyệt. Nhấn Tải lại để tiếp tục."
                        },
                        reloadUrl = reloadTarget
                    )
                }
                return true
            }
        }
        created.setOnScrollChangeListener { _, _, _, _, _ ->
            if (tabId == tabManager.activeTabId && !isStartPageVisible) {
                singlePageAlignJob?.cancel()
                inlineTranslator.onScrollChanged()
            }
        }
        container.addView(
            created,
            0,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
        tabWebViews[tabId] = created
        if (tabId == tabManager.activeTabId) {
            webView = created
            webViewPaused = false
        } else {
            created.onPause()
            tabPaused.add(tabId)
        }
        return created
    }

    private fun cookieManagerForTab(tabId: Int, isIncognito: Boolean): CookieManager? {
        tabCookieManagers[tabId]?.let { return it }
        return if (isIncognito) null else runCatching { CookieManager.getInstance() }.getOrNull()
    }

    private fun captureTabThumbnail(tabId: Int) {
        val wv = tabWebViews[tabId] ?: return
        val tab = tabManager.getTab(tabId) ?: return
        if (tab.isStartPage || wv.width <= 0 || wv.height <= 0 || wv.visibility != View.VISIBLE) return
        val targetW = 280
        val scale = targetW.toFloat() / wv.width.toFloat()
        val targetH = (wv.height * scale).toInt().coerceIn(180, 460)
        runCatching {
            val bmp = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.RGB_565)
            val canvas = android.graphics.Canvas(bmp)
            canvas.scale(scale, scale)
            canvas.translate(-wv.scrollX.toFloat(), -wv.scrollY.toFloat())
            wv.draw(canvas)
            tabThumbnails.put(tabId, bmp)?.let { old -> if (!old.isRecycled) old.recycle() }
        }
    }

    private fun clearTabThumbnails() {
        for (bmp in tabThumbnails.values) {
            if (!bmp.isRecycled) bmp.recycle()
        }
        tabThumbnails.clear()
    }

    private fun installDocumentStartShield(tabId: Int, wv: WebView) {
        tabShieldScripts.remove(tabId)?.let { runCatching { it.remove() } }
        if (!BrowserAdBlocker.isEnabled()) return
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) return
        runCatching {
            val script = BrowserAdBlocker.buildDocumentStartScript(BrowserAdBlocker.getAllowlistedHosts())
            val handler = WebViewCompat.addDocumentStartJavaScript(wv, script, setOf("*"))
            tabShieldScripts[tabId] = handler
        }.onFailure { e ->
            Log.w(TAG, "DOCUMENT_START_SCRIPT attach failed: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun refreshAllShieldScripts() {
        tabWebViews.forEach { (id, wv) -> installDocumentStartShield(id, wv) }
    }

    private fun destroyTabWebView(tabId: Int) {
        tabShieldScripts.remove(tabId)?.let { runCatching { it.remove() } }
        tabCookieManagers.remove(tabId)
        tabThumbnails.remove(tabId)?.let { old -> if (!old.isRecycled) old.recycle() }
        val wv = tabWebViews.remove(tabId) ?: return
        tabPaused.remove(tabId)
        if (webView === wv) {
            webView = null
            webViewPaused = true
        }
        runCatching {
            wv.stopLoading()
            (wv.parent as? ViewGroup)?.removeView(wv)
            wv.destroy()
        }
    }

    private fun detachAndDestroyWebView() {
        val ids = tabWebViews.keys.toList()
        for (id in ids) {
            destroyTabWebView(id)
        }
        webView = null
        webViewPaused = true
    }

    private fun removeWebViewFallback() {
        val fb = webViewFallbackView ?: return
        webViewFallbackView = null
        runCatching { (fb.parent as? ViewGroup)?.removeView(fb) }
    }

    private fun showWebViewFallback(title: String, message: String, reloadUrl: String?) {
        removeWebViewFallback()
        val dp = kit.dpToPx
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(kit.BG)
            setPadding(dp(24), dp(24), dp(24), dp(24))
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = kit.borderedBg(kit.CARD, kit.BORDER, 16, 1)
            setPadding(dp(20), dp(22), dp(20), dp(20))
        }
        card.addView(TextView(this).apply {
            text = title
            setTextColor(kit.CARD_FG)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(8)
        })
        card.addView(TextView(this).apply {
            text = message
            setTextColor(kit.MUTED_FG)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            gravity = Gravity.CENTER
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(18)
        })
        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        btnRow.addView(TextView(this).apply {
            text = "Tải lại"
            gravity = Gravity.CENTER
            setTextColor(kit.PRIMARY_FG)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            background = kit.rippleBg(kit.roundBg(kit.PRIMARY, 9), 9, 0x33000000)
            setPadding(dp(18), dp(10), dp(18), dp(10))
            setOnClickListener {
                val recreated = createAndAttachWebView(pullRefreshLayout)
                if (recreated != null) {
                    if (!reloadUrl.isNullOrBlank() && reloadUrl != "about:blank") {
                        navigateTo(reloadUrl)
                    } else {
                        showStartPage()
                    }
                }
            }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginEnd = dp(10)
        })
        btnRow.addView(TextView(this).apply {
            text = "Dùng Overlay"
            gravity = Gravity.CENTER
            setTextColor(kit.CARD_FG)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            background = kit.rippleBg(kit.borderedBg(kit.SECONDARY, kit.BORDER, 9, 1), 9)
            setPadding(dp(16), dp(10), dp(16), dp(10))
            setOnClickListener { launchOverlayMode() }
        })
        card.addView(btnRow)
        panel.addView(card, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        webViewFallbackView = panel
        contentFrame.addView(panel, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    private fun showStartPage(clearSavedLastUrl: Boolean = false) {
        val activeTab = tabManager.activeTab
        tabManager.updateTab(activeTab.id, url = "", title = "", isStartPage = true)
        isStartPageVisible = true
        lastActiveUrl = null
        if (clearSavedLastUrl && !activeTab.isIncognito) {
            BrowserStorage.clearLastUrl(prefs)
        }
        if (::pullRefreshLayout.isInitialized) {
            pullRefreshLayout.setRefreshing(false)
        }
        if (::inlineTranslator.isInitialized) {
            inlineTranslator.onPause()
        }
        if (::pageTextTranslator.isInitialized) {
            pageTextTranslator.onPause()
        }
        webView?.let { wv ->
            wv.stopLoading()
            if (!webViewPaused) {
                wv.onPause()
                webViewPaused = true
                tabPaused.add(activeTab.id)
            }
            wv.visibility = View.GONE
        }
        errorBanner.visibility = View.GONE
        BrowserAdBlocker.clearCurrentPage()
        progressBar.visibility = View.GONE
        backBtn.visibility = View.GONE
        appIconView.visibility = View.VISIBLE
        inlineToggleBtn.visibility = View.GONE
        urlBar.visibility = View.GONE
        toolbarSpacer.visibility = View.VISIBLE
        toolbarDivider.visibility = View.GONE
        if (::preloadStripView.isInitialized) preloadStripView.visibility = View.GONE
        val bg = if (activeTab.isIncognito) INCOGNITO_BG else kit.BG
        toolbar.setBackgroundColor(bg)
        BrowserUi.applyDarkSystemBars(this, bg, kit.BG)
        startPageView.clearSearchText()
        startPageView.refresh()
        startPageView.visibility = View.VISIBLE
        urlBar.setText("")
        urlBar.clearFocus()
        updateTabUiState()
    }

    private fun hideStartPage() {
        val activeTab = tabManager.activeTab
        tabManager.updateTab(activeTab.id, isStartPage = false)
        isStartPageVisible = false
        startPageView.visibility = View.GONE
        backBtn.visibility = View.VISIBLE
        appIconView.visibility = View.VISIBLE
        inlineToggleBtn.visibility = View.VISIBLE
        urlBar.visibility = View.VISIBLE
        toolbarSpacer.visibility = View.GONE
        toolbarDivider.visibility = View.VISIBLE
        val barColor = if (activeTab.isIncognito) INCOGNITO_BG else kit.CARD
        toolbar.setBackgroundColor(barColor)
        BrowserUi.applyDarkSystemBars(this, barColor, kit.BG)
        webView?.let { wv ->
            if (webViewPaused) {
                wv.onResume()
                webViewPaused = false
                tabPaused.remove(activeTab.id)
            }
            wv.visibility = View.VISIBLE
        }
        updateTabUiState()
    }

    private fun updateTabUiState() {
        if (!::tabCountText.isInitialized) return
        val count = tabManager.count
        tabCountText.text = if (count > 99) "99+" else count.toString()
        val isInc = tabManager.activeTab.isIncognito
        val accent = if (isInc) INCOGNITO_ACCENT else kit.CARD_FG
        tabCountBox.background = kit.borderedBg(Color.TRANSPARENT, accent, 6, 1)
        tabCountText.setTextColor(accent)
        if (::incognitoChip.isInitialized) {
            incognitoChip.visibility = if (isInc && isStartPageVisible) View.VISIBLE else View.GONE
        }
        if (::urlBar.isInitialized) {
            val border = if (isInc) INCOGNITO_ACCENT else kit.BORDER
            urlBar.background = kit.borderedBg(kit.SEC_50, border, 19, 1)
        }
    }

    private fun openNewTab(
        url: String? = null,
        isIncognito: Boolean = false,
        activate: Boolean = true,
        groupId: Int? = null
    ) {
        val created = tabManager.openTab(
            url = url,
            isIncognito = isIncognito,
            activate = activate,
            groupId = groupId
        )
        if (created == null) {
            Toast.makeText(this, "Tối đa ${tabManager.maxTabs} tab", Toast.LENGTH_SHORT).show()
            return
        }
        if (activate) {
            activateTab(created.id, initialUrl = url)
        } else {
            updateTabUiState()
            Toast.makeText(
                this,
                if (isIncognito) "Đã mở tab ẩn danh" else "Đã mở tab mới",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun activateTab(tabId: Int, initialUrl: String? = null) {
        val prevId = tabManager.activeTabId
        if (prevId != tabId) captureTabThumbnail(prevId)
        val target = tabManager.switchTo(tabId) ?: return
        removeWebViewFallback()
        // Hide and pause all non-active WebViews
        for ((id, wv) in tabWebViews) {
            if (id != target.id) {
                wv.visibility = View.GONE
                if (tabPaused.add(id)) {
                    wv.onPause()
                }
            }
        }
        val activeWv = createAndAttachWebView(pullRefreshLayout, target.id, target.isIncognito)
        webView = activeWv
        webViewPaused = tabPaused.contains(target.id)
        errorBanner.visibility = View.GONE
        progressBar.visibility = View.GONE

        val urlToLoad = initialUrl?.takeIf { BrowserDownloadHelper.isHttpOrHttps(it) }
        if (urlToLoad != null) {
            lastActiveUrl = urlToLoad
            hideStartPage()
            inlineTranslator.onTabSwitched(urlToLoad, target.isIncognito)
            pageTextTranslator.onPageStarted()
            BrowserAdBlocker.onPageStarted(urlToLoad)
            urlBar.setText(urlToLoad)
            urlBar.clearFocus()
            activeWv?.loadUrl(urlToLoad)
        } else if (target.isStartPage || target.url.isBlank()) {
            inlineTranslator.onTabSwitched("", target.isIncognito)
            showStartPage(clearSavedLastUrl = false)
        } else {
            lastActiveUrl = target.url
            hideStartPage()
            BrowserAdBlocker.onPageStarted(target.url)
            inlineTranslator.onTabSwitched(target.url, target.isIncognito)
            urlBar.setText(target.url)
            urlBar.clearFocus()
            if (activeWv != null && activeWv.url.isNullOrBlank()) {
                pageTextTranslator.onPageStarted()
                activeWv.loadUrl(target.url)
            }
        }
        updateTabUiState()
    }

    private fun closeTab(tabId: Int) {
        val wasLastIncognito = tabManager.isLastIncognitoTab(tabId)
        val (nextActive, closed) = tabManager.closeTab(tabId)
        if (closed == null) return
        destroyTabWebView(closed.id)
        if (wasLastIncognito) {
            clearIncognitoProfileData()
        }
        activateTab(nextActive.id)
    }

    private fun closeAllTabs() {
        val hadIncognito = tabManager.hasIncognitoTabs()
        val closed = tabManager.closeAllTabs()
        for (tab in closed) {
            destroyTabWebView(tab.id)
        }
        if (hadIncognito) {
            clearIncognitoProfileData()
        }
        activateTab(tabManager.activeTabId)
    }

    private fun clearIncognitoProfileData() {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) return
        runCatching {
            val profile = ProfileStore.getInstance().getProfile(INCOGNITO_PROFILE_NAME) ?: return@runCatching
            val cm = profile.cookieManager
            cm.removeAllCookies { runCatching { cm.flush() } }
            profile.webStorage.deleteAllData()
            Log.i(TAG, "Cleared isolated incognito WebView profile data")
        }.onFailure { e ->
            Log.w(TAG, "Failed clearing incognito profile: ${e.message}")
        }
    }

    private fun clearAllSiteData() {
        runCatching {
            val cm = CookieManager.getInstance()
            cm.removeAllCookies { runCatching { cm.flush() } }
        }.onFailure { e -> Log.w(TAG, "removeAllCookies failed: ${e.message}") }
        runCatching {
            WebStorage.getInstance().deleteAllData()
        }.onFailure { e -> Log.w(TAG, "WebStorage.deleteAllData failed: ${e.message}") }
        clearIncognitoProfileData()
        if (::inlineTranslator.isInitialized) {
            inlineTranslator.clearTransientFrames()
        }
        for (wv in tabWebViews.values) {
            runCatching {
                wv.clearCache(true)
                wv.clearFormData()
                wv.clearHistory()
            }
        }
        Toast.makeText(this, "Đã xóa Cookie & dữ liệu web", Toast.LENGTH_SHORT).show()
        Log.i(TAG, "Cleared cookies, web storage, form data, and cache across ${tabWebViews.size} tabs")
    }

    private fun closeAllTabsInMode(isIncognitoOnly: Boolean) {
        val hadIncognito = if (isIncognitoOnly) tabManager.hasIncognitoTabs() else false
        val closed = tabManager.closeAllTabs(isIncognitoOnly = isIncognitoOnly)
        for (tab in closed) {
            destroyTabWebView(tab.id)
        }
        if (hadIncognito) {
            clearIncognitoProfileData()
        }
        activateTab(tabManager.activeTabId)
    }

    private fun closeGroup(groupId: Int) {
        val members = tabManager.getTabsInGroup(groupId)
        val hadInc = members.any { it.isIncognito }
        val (nextActive, closed) = tabManager.closeGroup(groupId)
        for (tab in closed) {
            destroyTabWebView(tab.id)
        }
        if (hadInc && !tabManager.hasIncognitoTabs()) {
            clearIncognitoProfileData()
        }
        activateTab(nextActive.id)
    }

    private fun showTabSwitcherSheet() {
        if (isFinishing || isDestroyed) return
        // Capture live preview of the current active tab before opening the 2-column grid
        captureTabThumbnail(tabManager.activeTabId)
        BrowserTabManagerView.show(
            activity = this,
            kit = kit,
            tabManager = tabManager,
            callbacks = object : BrowserTabManagerView.Callbacks {
                override fun getThumbnail(tabId: Int): Bitmap? = tabThumbnails[tabId]

                override fun onSelectTab(tabId: Int) {
                    if (tabId != tabManager.activeTabId) activateTab(tabId)
                }

                override fun onNewTab(isIncognito: Boolean, groupId: Int?) {
                    openNewTab(isIncognito = isIncognito, activate = true, groupId = groupId)
                }

                override fun onCloseTab(tabId: Int): ClosedTabRecord? {
                    val wasLastInc = tabManager.isLastIncognitoTab(tabId)
                    val (nextActive, record) = tabManager.closeTabWithRecord(tabId)
                    if (record != null) {
                        // Destroy live WebView immediately unless user taps Undo (which reloads URL cleanly)
                        destroyTabWebView(record.tab.id)
                        if (wasLastInc) clearIncognitoProfileData()
                        activateTab(nextActive.id)
                    }
                    return record
                }

                override fun onUndoClose(record: ClosedTabRecord) {
                    val restored = tabManager.restoreClosedTab(record) ?: return
                    activateTab(restored.id)
                }

                override fun onCloseGroup(groupId: Int) {
                    closeGroup(groupId)
                }

                override fun onCloseAllInMode(isIncognito: Boolean) {
                    closeAllTabsInMode(isIncognito)
                }

                override fun onCreateGroup(
                    name: String,
                    colorArgb: Int,
                    isIncognito: Boolean,
                    initialTabIds: List<Int>
                ): BrowserTabGroup = tabManager.createGroup(name, colorArgb, isIncognito, initialTabIds)

                override fun onRenameGroup(groupId: Int, name: String) {
                    tabManager.renameGroup(groupId, name)
                }

                override fun onRecolorGroup(groupId: Int, colorArgb: Int) {
                    tabManager.recolorGroup(groupId, colorArgb)
                }

                override fun onMoveTabToGroup(tabId: Int, groupId: Int?) {
                    tabManager.moveTabToGroup(tabId, groupId)
                }

                override fun onUngroup(groupId: Int) {
                    tabManager.ungroup(groupId)
                }
            }
        )
    }

    private fun handleBackNavigation() {
        if (!isStartPageVisible) {
            val wv = webView
            if (wv != null && wv.canGoBack()) {
                wv.goBack()
            } else {
                showStartPage(clearSavedLastUrl = (tabManager.count == 1))
            }
        } else {
            finish()
        }
    }

    private fun launchOverlayMode() {
        Log.i(TAG, "Switching from Browser to Overlay mode")
        if (::inlineTranslator.isInitialized) {
            inlineTranslator.onPause()
        }
        if (::pageTextTranslator.isInitialized) {
            pageTextTranslator.onPause()
        }
        SharedPageTranslationEngine.requestCloseWhenIdle()
        val intent = Intent(this, MainActivity::class.java).apply {
            putExtra(MainActivity.EXTRA_START_OVERLAY, true)
        }
        startActivity(intent)
    }

    private fun currentSourceSymbol(): String =
        BrowserUi.sourceLanguageSymbol(prefs.getString("source_language", "JP"))

    private fun updateInlineToggleUi(
        enabled: Boolean,
        done: Int,
        total: Int,
        busy: Boolean,
        itemProgress: Float,
        stripSlots: List<InlineStripSlot> = emptyList()
    ) {
        if (!::inlineToggleBtn.isInitialized) return
        inlineToggleBtn.updateState(enabled, done, total, busy, itemProgress, langSymbol = currentSourceSymbol())
        if (::preloadStripView.isInitialized) {
            preloadStripView.updateSlots(
                enabled = enabled && !isStartPageVisible,
                nextSlots = stripSlots,
                busy = busy
            )
        }
    }

    private fun uriHost(url: String?): String = BrowserStorage.displayHost(url.orEmpty()).ifBlank { "?" }

    private fun navigateTo(raw: String) {
        val url = BrowserNetworkConfig.normalizeInputToUrl(raw)
        if (url == "about:blank") {
            showStartPage()
            return
        }
        val wv = webView ?: createAndAttachWebView(pullRefreshLayout) ?: run {
            lastActiveUrl = url
            return
        }
        val wasStartPage = isStartPageVisible
        lastActiveUrl = url
        tabManager.updateTab(tabManager.activeTabId, url = url, isStartPage = false)
        hideStartPage()
        BrowserAdBlocker.onPageStarted(url)
        if (wasStartPage || BrowserStorage.canonicalUrlKey(wv.url.orEmpty()) == BrowserStorage.canonicalUrlKey(url)) {
            inlineTranslator.onReload()
        }
        urlBar.setText(url)
        urlBar.clearFocus()
        wv.loadUrl(url)
    }

    private fun scheduleSinglePageAlign(view: WebView?) {
        val targetWv = view ?: return
        singlePageAlignJob?.cancel()
        singlePageAlignJob = scope.launch {
            for (waitMs in listOf(150L, 600L, 1500L)) {
                delay(waitMs)
                if (isStartPageVisible || webView !== targetWv) break
                targetWv.evaluateJavascript(InlineWebProtocol.ALIGN_SINGLE_PAGE_JS) { raw ->
                    val info = WebPageImageExtractor.unquoteJsResult(raw)
                    if (info.isNotBlank()) {
                        Log.d(TAG, "Single-page align: $info")
                    }
                }
            }
        }
    }

    private fun openSettingsSheet(expandNetwork: Boolean = false) {
        BrowserSettingsSheet.show(
            activity = this,
            scope = scope,
            onNetworkChanged = { newSettings ->
                val vpn = BrowserNetworkManager.refreshVpnState(this)
                BrowserNetworkManager.applySettings(newSettings, mainExecutor)
                if (!isStartPageVisible) {
                    inlineTranslator.onReload()
                    webView?.reload()
                }
                Toast.makeText(this, "Đã lưu cài đặt mạng", Toast.LENGTH_SHORT).show()
                Log.i(TAG, "Network changed -> ${BrowserNetworkConfig.summary(newSettings, vpn)}")
            },
            onTranslationSettingsChanged = {
                inlineTranslator.onTranslationConfigChanged()
                if (!inlineTranslator.enabled) {
                    updateInlineToggleUi(false, 0, 0, false, 0f)
                }
            },
            onInlineTranslateChanged = { enabled ->
                inlineTranslator.setEnabled(enabled, triggerScan = !isStartPageVisible)
            },
            onPretranslateChanged = { enabled ->
                inlineTranslator.onPretranslateChanged(enabled)
            },
            onAdBlockChanged = { enabled ->
                BrowserAdBlocker.setEnabled(enabled)
                if (!isStartPageVisible) {
                    inlineTranslator.onReload()
                    webView?.reload()
                }
            },
            onClearSiteData = { clearAllSiteData() },
            onLaunchOverlay = { launchOverlayMode() },
            expandNetwork = expandNetwork
        )
    }

    private fun copyToClipboard(label: String, text: String, toastMsg: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
        Toast.makeText(this, toastMsg, Toast.LENGTH_SHORT).show()
    }

    private fun shareUrl(title: String?, url: String) {
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            if (!title.isNullOrBlank()) putExtra(Intent.EXTRA_SUBJECT, title)
            putExtra(Intent.EXTRA_TEXT, url)
        }
        runCatching {
            startActivity(Intent.createChooser(send, "Chia sẻ liên kết"))
        }.onFailure {
            Toast.makeText(this, "Không chia sẻ được liên kết", Toast.LENGTH_SHORT).show()
        }
    }

    private fun openInExternalBrowser(url: String) {
        if (!BrowserDownloadHelper.isHttpOrHttps(url)) return
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
            addCategory(Intent.CATEGORY_BROWSABLE)
        }
        try {
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, "Không tìm thấy trình duyệt ngoài", Toast.LENGTH_SHORT).show()
        } catch (_: Throwable) {
            Toast.makeText(this, "Không mở được liên kết ngoài", Toast.LENGTH_SHORT).show()
        }
    }

    private fun handleWebViewLongClick(tabId: Int, isIncognito: Boolean, wv: WebView): Boolean {
        val hit = wv.hitTestResult
        val extra = hit.extra?.trim().orEmpty()
        return when (hit.type) {
            WebView.HitTestResult.IMAGE_TYPE -> {
                if (extra.isEmpty()) return false
                showImageActionSheet(tabId = tabId, isIncognito = isIncognito, imgUrl = extra, linkUrl = null)
                true
            }
            WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE -> {
                val handler = Handler(Looper.getMainLooper()) { msg ->
                    val linkHref = msg.data?.getString("url")?.takeIf { BrowserDownloadHelper.isHttpOrHttps(it) }
                    val imgSrc = msg.data?.getString("src")?.takeIf { it.isNotBlank() } ?: extra
                    if (imgSrc.isNotBlank() || linkHref != null) {
                        showImageActionSheet(tabId = tabId, isIncognito = isIncognito, imgUrl = imgSrc, linkUrl = linkHref)
                    }
                    true
                }
                wv.requestFocusNodeHref(Message.obtain(handler))
                true
            }
            WebView.HitTestResult.SRC_ANCHOR_TYPE -> {
                if (!BrowserDownloadHelper.isHttpOrHttps(extra)) return false
                showLinkActionSheet(extra)
                true
            }
            else -> false
        }
    }

    private fun showLinkActionSheet(linkUrl: String) {
        BrowserUi.showActionSheet(
            activity = this,
            kit = kit,
            title = uriHost(linkUrl),
            items = listOf(
                BrowserUi.SheetItem("Mở trong tab mới") {
                    openNewTab(url = linkUrl, isIncognito = tabManager.activeTab.isIncognito, activate = true)
                },
                BrowserUi.SheetItem("Mở trong tab ẩn danh") {
                    openNewTab(url = linkUrl, isIncognito = true, activate = true)
                },
                BrowserUi.SheetItem("Sao chép liên kết") {
                    copyToClipboard("URL", linkUrl, "Đã sao chép liên kết")
                },
                BrowserUi.SheetItem("Chia sẻ") {
                    shareUrl(null, linkUrl)
                },
                BrowserUi.SheetItem("Mở bằng trình duyệt ngoài") {
                    openInExternalBrowser(linkUrl)
                }
            )
        )
    }

    private fun showImageActionSheet(tabId: Int, isIncognito: Boolean, imgUrl: String, linkUrl: String?) {
        scope.launch {
            val preferred = withContext(Dispatchers.IO) {
                BrowserDownloadHelper.resolvePreferredImageDownload(
                    hitUrl = imgUrl,
                    originalUrlProvider = { inlineTranslator.findOriginalUrlForVirtualUrl(it) },
                    translatedSourceProvider = { inlineTranslator.findTranslatedSourceForImage(it) }
                )
            }
            if (isFinishing || isDestroyed) return@launch
            val items = mutableListOf<BrowserUi.SheetItem>()
            if (preferred.isTranslated && preferred.translatedSource != null) {
                items.add(
                    BrowserUi.SheetItem("Lưu ảnh đã dịch", value = "Đã dịch", selected = true) {
                        saveImageTarget(tabId, isIncognito, preferred, forceOriginal = false)
                    }
                )
                if (preferred.originalUrl != null) {
                    items.add(
                        BrowserUi.SheetItem("Lưu ảnh gốc") {
                            saveImageTarget(tabId, isIncognito, preferred, forceOriginal = true)
                        }
                    )
                }
            } else if (preferred.originalUrl != null || preferred.dataUrl != null) {
                items.add(
                    BrowserUi.SheetItem("Lưu ảnh") {
                        saveImageTarget(tabId, isIncognito, preferred, forceOriginal = true)
                    }
                )
            }
            val copyImgUrl = preferred.originalUrl ?: imgUrl.takeIf { BrowserDownloadHelper.isHttpOrHttps(it) }
            if (copyImgUrl != null) {
                items.add(
                    BrowserUi.SheetItem("Sao chép địa chỉ ảnh") {
                        copyToClipboard("Image URL", copyImgUrl, "Đã sao chép địa chỉ ảnh")
                    }
                )
            }
            if (linkUrl != null) {
                items.add(
                    BrowserUi.SheetItem("Mở liên kết trong tab mới") {
                        openNewTab(url = linkUrl, isIncognito = tabManager.activeTab.isIncognito, activate = true)
                    }
                )
                items.add(
                    BrowserUi.SheetItem("Sao chép liên kết") {
                        copyToClipboard("URL", linkUrl, "Đã sao chép liên kết")
                    }
                )
            }
            if (items.isEmpty()) return@launch
            BrowserUi.showActionSheet(
                activity = this@BrowserActivity,
                kit = kit,
                title = if (preferred.isTranslated) "Ảnh (đã dịch)" else "Hình ảnh",
                items = items
            )
        }
    }

    private fun handleFileDownload(
        tabId: Int,
        url: String?,
        userAgent: String?,
        contentDisposition: String?,
        mimetype: String?,
        contentLength: Long,
        isIncognito: Boolean
    ) {
        val rawUrl = url?.trim().orEmpty()
        if (rawUrl.isEmpty()) return

        scope.launch {
            // Prefer translated image if the download link corresponds to a translated manga page
            val preferred = withContext(Dispatchers.IO) {
                BrowserDownloadHelper.resolvePreferredImageDownload(
                    hitUrl = rawUrl,
                    originalUrlProvider = { inlineTranslator.findOriginalUrlForVirtualUrl(it) },
                    translatedSourceProvider = { inlineTranslator.findTranslatedSourceForImage(it) }
                )
            }
            if (isFinishing || isDestroyed) return@launch
            if (preferred.isTranslated || preferred.dataUrl != null) {
                saveImageTarget(tabId, isIncognito, preferred, forceOriginal = false)
                return@launch
            }

            if (!BrowserDownloadHelper.isHttpOrHttps(rawUrl)) {
                Toast.makeText(this@BrowserActivity, "Không hỗ trợ tải liên kết này", Toast.LENGTH_SHORT).show()
                return@launch
            }

            if (contentLength > BrowserDownloadHelper.MAX_FILE_DOWNLOAD_BYTES) {
                Toast.makeText(this@BrowserActivity, "File quá lớn (tối đa 100 MB)", Toast.LENGTH_SHORT).show()
                return@launch
            }

            val rawName = BrowserDownloadHelper.extractFilenameFromContentDisposition(contentDisposition)
                ?: BrowserDownloadHelper.extractFilenameFromUrl(rawUrl)
            val fileName = BrowserDownloadHelper.sanitizeFilename(rawName, fallbackMime = mimetype, defaultBase = "download_${System.currentTimeMillis()}")
            val cookie = cookieManagerForTab(tabId, isIncognito)?.let { cm ->
                runCatching { cm.getCookie(rawUrl) }.getOrNull()
            }
            Toast.makeText(this@BrowserActivity, "Đang tải $fileName…", Toast.LENGTH_SHORT).show()

            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val reqBuilder = Request.Builder().url(rawUrl).get()
                    if (!userAgent.isNullOrBlank()) reqBuilder.header("User-Agent", userAgent)
                    if (!cookie.isNullOrEmpty()) reqBuilder.header("Cookie", cookie)

                    BrowserNetworkManager.getClient().newCall(reqBuilder.build()).execute().use { resp ->
                        if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
                        val body = resp.body ?: throw IOException("Empty body")
                        if (body.contentLength() > BrowserDownloadHelper.MAX_FILE_DOWNLOAD_BYTES) {
                            throw IllegalStateException("OVERSIZED")
                        }
                        val respMime = resp.header("Content-Type")?.substringBefore(';')?.trim()
                            ?.takeIf { it.isNotEmpty() } ?: mimetype ?: "application/octet-stream"
                        val finalName = if (!fileName.contains('.')) {
                            BrowserDownloadHelper.sanitizeFilename(fileName, fallbackMime = respMime)
                        } else fileName
                        val bytes = BrowserNetworkManager.readBytesBounded(
                            body.byteStream(),
                            BrowserDownloadHelper.MAX_FILE_DOWNLOAD_BYTES.toInt(),
                            "download"
                        )
                        val isImage = respMime.startsWith("image/", ignoreCase = true)
                        if (isImage) {
                            writeImageToMediaStore(finalName, BrowserDownloadHelper.guessImageMimeFromBytes(bytes, respMime), bytes)
                        } else {
                            writeFileToDownloadsMediaStore(finalName, respMime, bytes)
                        }
                        finalName
                    }
                }.onFailure { e ->
                    Log.w(TAG, "Download failed host=${uriHost(rawUrl)}: ${e.javaClass.simpleName}: ${e.message}")
                }
            }
            val savedName = result.getOrNull()
            when {
                savedName != null -> Toast.makeText(this@BrowserActivity, "Đã tải $savedName", Toast.LENGTH_SHORT).show()
                result.exceptionOrNull()?.message == "OVERSIZED" ->
                    Toast.makeText(this@BrowserActivity, "File quá lớn (tối đa 100 MB)", Toast.LENGTH_SHORT).show()
                else -> Toast.makeText(this@BrowserActivity, "Tải thất bại", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun saveImageTarget(
        tabId: Int,
        isIncognito: Boolean,
        target: BrowserDownloadHelper.PreferredImageTarget,
        forceOriginal: Boolean
    ) {
        val cookieForOrig = if ((forceOriginal || target.translatedSource == null) && target.originalUrl != null) {
            cookieManagerForTab(tabId, isIncognito)?.let { cm ->
                runCatching { cm.getCookie(target.originalUrl) }.getOrNull()
            }
        } else null
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    when {
                        !forceOriginal && target.translatedSource != null -> {
                            val src = target.translatedSource
                            val bytes = src.bytes ?: src.file?.readBytes() ?: throw IOException("Missing translated image")
                            val mime = BrowserDownloadHelper.guessImageMimeFromBytes(bytes, "image/jpeg")
                            val name = BrowserDownloadHelper.buildImageSaveFilename(target.originalUrl, mime, isTranslated = true)
                            writeImageToMediaStore(name, mime, bytes)
                            true to name
                        }
                        target.dataUrl != null -> {
                            val (mime, bytes) = BrowserDownloadHelper.parseDataImageUri(target.dataUrl)
                                ?: throw IOException("Invalid data image URI")
                            val name = BrowserDownloadHelper.buildImageSaveFilename(null, mime, isTranslated = false)
                            writeImageToMediaStore(name, mime, bytes)
                            false to name
                        }
                        target.originalUrl != null -> {
                            val url = target.originalUrl
                            val reqBuilder = Request.Builder().url(url).get()
                            if (!cookieForOrig.isNullOrEmpty()) reqBuilder.header("Cookie", cookieForOrig)
                            BrowserNetworkManager.getClient().newCall(reqBuilder.build()).execute().use { resp ->
                                if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
                                val body = resp.body ?: throw IOException("Empty image body")
                                val bytes = BrowserNetworkManager.readBytesBounded(
                                    body.byteStream(),
                                    InlineWebProtocol.MAX_IMAGE_BYTES,
                                    "image-save"
                                )
                                val mime = BrowserDownloadHelper.guessImageMimeFromBytes(bytes, resp.header("Content-Type"))
                                val name = BrowserDownloadHelper.buildImageSaveFilename(url, mime, isTranslated = false)
                                writeImageToMediaStore(name, mime, bytes)
                                false to name
                            }
                        }
                        else -> throw IOException("No image source")
                    }
                }.onFailure { e ->
                    Log.w(TAG, "Save image failed: ${e.javaClass.simpleName}: ${e.message}")
                }.getOrNull()
            }
            if (result != null) {
                val (wasTranslated, _) = result
                Toast.makeText(
                    this@BrowserActivity,
                    if (wasTranslated) "Đã lưu ảnh đã dịch" else "Đã lưu ảnh",
                    Toast.LENGTH_SHORT
                ).show()
            } else {
                Toast.makeText(this@BrowserActivity, "Không lưu được ảnh", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun writeImageToMediaStore(fileName: String, mimeType: String, bytes: ByteArray) {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Images.Media.MIME_TYPE, mimeType)
            put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/MangaTranslator")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val resolver = contentResolver
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("MediaStore insert returned null")
        try {
            resolver.openOutputStream(uri)?.use { it.write(bytes) }
                ?: throw IOException("Unable to open MediaStore output stream")
            val done = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
            resolver.update(uri, done, null, null)
            Log.i(TAG, "Saved image to Pictures/MangaTranslator ($fileName, ${bytes.size} bytes)")
        } catch (t: Throwable) {
            runCatching { resolver.delete(uri, null, null) }
            throw t
        }
    }

    private fun writeFileToDownloadsMediaStore(fileName: String, mimeType: String, bytes: ByteArray) {
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, fileName)
            put(MediaStore.Downloads.MIME_TYPE, mimeType)
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val resolver = contentResolver
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("MediaStore Downloads insert returned null")
        try {
            resolver.openOutputStream(uri)?.use { it.write(bytes) }
                ?: throw IOException("Unable to open Downloads output stream")
            val done = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
            resolver.update(uri, done, null, null)
            Log.i(TAG, "Saved file to Downloads ($fileName, ${bytes.size} bytes)")
        } catch (t: Throwable) {
            runCatching { resolver.delete(uri, null, null) }
            throw t
        }
    }

    private fun showMenuDialog() {
        val items = mutableListOf<BrowserUi.SheetItem>()
        val wv = webView
        if (!isStartPageVisible && wv != null) {
            val cur = wv.url
            if (!cur.isNullOrBlank() && cur != "about:blank") {
                val saved = BrowserStorage.isBookmarked(prefs, cur)
                items.add(
                    BrowserUi.SheetItem(
                        label = if (saved) "Bỏ lưu trang này" else "Lưu trang này",
                        value = if (saved) "Đã lưu" else null,
                        selected = saved
                    ) {
                        val added = BrowserStorage.toggleBookmark(prefs, wv.title ?: cur, cur)
                        startPageView.refresh()
                        Toast.makeText(this, if (added) "Đã lưu trang" else "Đã bỏ lưu", Toast.LENGTH_SHORT).show()
                    }
                )
            }
            if (wv.canGoForward()) {
                items.add(BrowserUi.SheetItem("Tiến tới") { wv.goForward() })
            }
            items.add(BrowserUi.SheetItem("Tải lại") {
                inlineTranslator.onReload()
                wv.reload()
            })
            val webTrOn = ::pageTextTranslator.isInitialized && pageTextTranslator.enabled
            items.add(
                BrowserUi.SheetItem(
                    label = "Dịch sang tiếng Việt",
                    value = if (webTrOn) "Bật" else "Tắt",
                    selected = webTrOn
                ) {
                    val next = !webTrOn
                    BrowserStorage.setWebTranslateEnabled(prefs, next)
                    pageTextTranslator.setLanguages(
                        source = BrowserStorage.getWebTranslateSource(prefs),
                        target = BrowserStorage.getWebTranslateTarget(prefs)
                    )
                    pageTextTranslator.setEnabled(next, triggerNow = !isStartPageVisible)
                    Toast.makeText(
                        this,
                        if (next) "Đang dịch trang web → Tiếng Việt" else "Đã khôi phục văn bản gốc",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            )
            if (!cur.isNullOrBlank() && BrowserDownloadHelper.isHttpOrHttps(cur)) {
                items.add(
                    BrowserUi.SheetItem("Sao chép liên kết") {
                        copyToClipboard("URL", cur, "Đã sao chép liên kết")
                    }
                )
                items.add(
                    BrowserUi.SheetItem("Chia sẻ") {
                        shareUrl(wv.title, cur)
                    }
                )
                items.add(
                    BrowserUi.SheetItem("Mở bằng trình duyệt ngoài") {
                        openInExternalBrowser(cur)
                    }
                )
            }
        }
        val adBlockOn = BrowserAdBlocker.isEnabled()
        val pageBlocked = BrowserAdBlocker.getPageBlockedCount()
        val ruleCount = BrowserAdBlocker.getCompiledRuleCount()
        val ruleLabel = if (ruleCount >= 1000) "${ruleCount / 1000}k" else "$ruleCount"
        val adBlockBadge = when {
            !adBlockOn -> "Tắt"
            pageBlocked > 0 -> "$pageBlocked chặn · $ruleLabel"
            else -> "Bật · $ruleLabel"
        }
        items.add(
            BrowserUi.SheetItem(
                label = "Chặn quảng cáo",
                value = adBlockBadge,
                selected = adBlockOn
            ) {
                val next = !adBlockOn
                BrowserStorage.setAdBlockEnabled(prefs, next)
                BrowserAdBlocker.setEnabled(next)
                refreshAllShieldScripts()
                if (!isStartPageVisible) {
                    inlineTranslator.onReload()
                    webView?.reload()
                }
                Toast.makeText(
                    this,
                    if (next) "Đã bật chặn quảng cáo ($ruleLabel rule)" else "Đã tắt chặn quảng cáo",
                    Toast.LENGTH_SHORT
                ).show()
            }
        )
        val activeHost = if (!isStartPageVisible) BrowserAdBlocker.extractHost(webView?.url) else null
        if (adBlockOn && !activeHost.isNullOrBlank()) {
            val pausedForSite = BrowserStorage.isSiteAdBlockAllowed(prefs, activeHost)
            items.add(
                BrowserUi.SheetItem(
                    label = "Chặn QC: $activeHost",
                    value = if (pausedForSite) "Đang bỏ qua" else "Đang bảo vệ",
                    selected = !pausedForSite
                ) {
                    val nowAllowed = BrowserStorage.toggleSiteAdBlockAllowed(prefs, activeHost)
                    BrowserAdBlocker.setAllowlistedHosts(BrowserStorage.getAdBlockAllowlist(prefs))
                    refreshAllShieldScripts()
                    inlineTranslator.onReload()
                    webView?.reload()
                    Toast.makeText(
                        this,
                        if (nowAllowed) "Đã tạm tắt chặn QC cho $activeHost" else "Đã bật lại chặn QC cho $activeHost",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            )
        }
        items.add(BrowserUi.SheetItem("Trang đã lưu") {
            showEntriesDialog("Trang đã lưu", BrowserStorage.loadBookmarks(prefs), isBookmarks = true)
        })
        items.add(BrowserUi.SheetItem("Lịch sử") {
            showEntriesDialog("Lịch sử", BrowserStorage.loadHistory(prefs), isBookmarks = false)
        })
        items.add(BrowserUi.SheetItem("Xóa Cookie & dữ liệu web", destructive = true) {
            BrowserUi.showConfirmDialog(
                activity = this,
                kit = kit,
                title = "Xóa Cookie & dữ liệu web?",
                message = "Toàn bộ cookie, phiên đăng nhập và bộ nhớ tạm web sẽ bị xóa. Trang đã lưu vẫn giữ nguyên.",
                confirmLabel = "Xóa",
                destructive = true
            ) {
                clearAllSiteData()
            }
        })
        items.add(BrowserUi.SheetItem("Dịch trên ứng dụng khác", value = "Overlay") {
            launchOverlayMode()
        })

        BrowserUi.showActionSheet(
            activity = this,
            kit = kit,
            title = "Menu",
            items = items
        )
    }

    private fun showEntriesDialog(title: String, entries: List<BrowserEntry>, isBookmarks: Boolean) {
        if (entries.isEmpty()) {
            if (isBookmarks) {
                BrowserStartPageView.showBookmarkEditorDialog(this, prefs) {
                    startPageView.refresh()
                }
            } else {
                Toast.makeText(this, "Chưa có lịch sử", Toast.LENGTH_SHORT).show()
            }
            return
        }
        BrowserUi.showActionSheet(
            activity = this,
            kit = kit,
            title = title,
            items = entries.map { entry ->
                BrowserUi.SheetItem(
                    label = entry.title,
                    subtitle = uriHost(entry.url)
                ) { navigateTo(entry.url) }
            },
            headerActionLabel = if (isBookmarks) "Thêm" else "Xóa hết",
            headerActionDestructive = !isBookmarks,
            onHeaderAction = {
                if (isBookmarks) {
                    BrowserStartPageView.showBookmarkEditorDialog(this, prefs) {
                        startPageView.refresh()
                    }
                } else {
                    BrowserUi.showConfirmDialog(
                        activity = this,
                        kit = kit,
                        title = "Xóa lịch sử?",
                        message = "Toàn bộ trang đã truy cập gần đây sẽ bị xóa.",
                        confirmLabel = "Xóa",
                        destructive = true
                    ) {
                        BrowserStorage.clearHistory(prefs)
                        startPageView.refresh()
                    }
                }
            }
        )
    }

    private fun hideKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
        val token = currentFocus?.windowToken ?: urlBar.windowToken
        imm.hideSoftInputFromWindow(token, 0)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        if (!isStartPageVisible && !tabManager.activeTab.isIncognito) {
            val cur = webView?.url ?: lastActiveUrl
            if (!cur.isNullOrBlank() && cur != "about:blank") {
                outState.putString(STATE_LAST_URL, cur)
            }
        }
        super.onSaveInstanceState(outState)
    }

    override fun onResume() {
        super.onResume()
        BrowserNetworkManager.refreshVpnState(this)
        updateTabUiState()
        if (isStartPageVisible) {
            startPageView.refresh()
        } else {
            webView?.let { wv ->
                if (webViewPaused) {
                    wv.onResume()
                    webViewPaused = false
                    tabPaused.remove(tabManager.activeTabId)
                }
            }
            if (::inlineTranslator.isInitialized) {
                inlineTranslator.onResume()
            }
        }
    }

    override fun onPause() {
        if (::inlineTranslator.isInitialized) {
            inlineTranslator.onPause()
        }
        if (::pageTextTranslator.isInitialized) {
            pageTextTranslator.onPause()
        }
        webView?.let { wv ->
            if (!webViewPaused) {
                wv.onPause()
                webViewPaused = true
                tabPaused.add(tabManager.activeTabId)
            }
        }
        if (!isStartPageVisible && !tabManager.activeTab.isIncognito) {
            val cur = webView?.url ?: lastActiveUrl
            if (!cur.isNullOrBlank() && (cur.startsWith("http://", true) || cur.startsWith("https://", true))) {
                BrowserStorage.setLastUrl(prefs, cur)
            }
        }
        if (!tabManager.activeTab.isIncognito) {
            BrowserNetworkManager.flushCookies()
        }
        super.onPause()
    }

    override fun onStop() {
        SharedPageTranslationEngine.requestCloseWhenIdle()
        super.onStop()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (com.mangatranslator.App.shouldTrimMemory(level)) {
            clearTabThumbnails()
            if (::inlineTranslator.isInitialized) {
                inlineTranslator.trimMemory()
            }
            SharedPageTranslationEngine.releaseInactiveOcrIfIdle()
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        clearTabThumbnails()
        if (::inlineTranslator.isInitialized) {
            inlineTranslator.trimMemory()
        }
        SharedPageTranslationEngine.releaseInactiveOcrIfIdle()
    }

    override fun onDestroy() {
        BrowserUi.dismissTrackedDialogs(this)
        if (::pullRefreshLayout.isInitialized) {
            pullRefreshLayout.setRefreshing(false)
        }
        if (::inlineTranslator.isInitialized) {
            inlineTranslator.destroy()
        }
        if (::pageTextTranslator.isInitialized) {
            pageTextTranslator.destroy()
        }
        BrowserNetworkManager.flushCookies()
        val hadIncognito = tabManager.hasIncognitoTabs()
        scope.cancel()
        clearTabThumbnails()
        detachAndDestroyWebView()
        if (hadIncognito) {
            clearIncognitoProfileData()
        }
        SharedPageTranslationEngine.requestCloseWhenIdle()
        super.onDestroy()
    }
}
