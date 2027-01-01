package com.mangatranslator.browser

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.text.TextUtils
import android.util.Base64
import android.util.Log
import android.util.LruCache
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import com.mangatranslator.service.QuickPanelUiKit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Native Reader Mode supporting:
 *  - **Webtoon** (vertical continuous scroll via `RecyclerView`).
 *  - **Manga / Comic** (paged via `ViewPager2`, RTL for Manga / LTR for Comic).
 *  - Instant per-page **Translated ↔ Original** toggle on single tap, pinch/double-tap zoom.
 *  - **Auto Pre-translate**: current visible page + up to 2 upcoming pages in background,
 *    cancelling stale jobs when jumping away, backed by a 150 MB disk LRU cache.
 */
class ReaderActivity : AppCompatActivity() {

    companion object {
        const val TAG = "MTReader"
        private const val PRETRANSLATE_AHEAD = 2
    }

    private enum class PageStatus { IDLE, LOADING_IMG, TRANSLATING, DONE, ERROR }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private lateinit var prefs: android.content.SharedPreferences
    private lateinit var kit: QuickPanelUiKit
    private lateinit var session: ChapterSession
    private lateinit var diskCache: ReaderTranslationCache
    private lateinit var translationEngine: PageTranslationEngine

    private lateinit var hudTop: LinearLayout
    private lateinit var hudBottom: LinearLayout
    private lateinit var pageIndicator: TextView
    private lateinit var modeToggleBtn: TextView
    private lateinit var segTranslatedBtn: TextView
    private lateinit var segOriginalBtn: TextView
    private lateinit var translateNowBtn: TextView
    private lateinit var readerContainer: FrameLayout

    private var recyclerView: RecyclerView? = null
    private var viewPager: ViewPager2? = null
    private var adapter: PageAdapter? = null

    private var currentIndex = 0
    private var readerMode = BrowserStorage.MODE_WEBTOON
    private var showTranslatedGlobally = true
    private var hudVisible = true
    private var engineAcquired = false
    private var lastConfigSig: PageTranslationEngine.ConfigSignature? = null

    // Per-page state
    private val pageStatus = ConcurrentHashMap<Int, PageStatus>()
    private val pageError = ConcurrentHashMap<Int, String>()
    private val showOriginalOverride = ConcurrentHashMap<Int, Boolean>()
    private val activeJobs = ConcurrentHashMap<Int, Job>()

    // Bounded in-memory LRU Bitmap caches (~36 MB total ceiling)
    private val origMemCache = object : LruCache<Int, Bitmap>(18 * 1024) {
        override fun sizeOf(key: Int, value: Bitmap): Int = value.byteCount / 1024
    }
    private val trMemCache = object : LruCache<Int, Bitmap>(18 * 1024) {
        override fun sizeOf(key: Int, value: Bitmap): Int = value.byteCount / 1024
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val loaded = ReaderSessionStore.current
        if (loaded == null || loaded.pages.isEmpty()) {
            Toast.makeText(this, "Không có dữ liệu chương để đọc", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        session = loaded
        prefs = getSharedPreferences(BrowserStorage.PREFS_NAME, Context.MODE_PRIVATE)
        BrowserNetworkManager.refreshVpnState(this)
        readerMode = BrowserStorage.getReaderMode(prefs)
        diskCache = ReaderTranslationCache(File(cacheDir, "reader_translated"))
        translationEngine = SharedPageTranslationEngine.acquire(applicationContext)
        engineAcquired = true

        val density = resources.displayMetrics.density
        val dp = { v: Int -> (v * density).toInt() }
        kit = QuickPanelUiKit(this, dp)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        BrowserUi.applyDarkSystemBars(this, Color.BLACK, Color.BLACK)
        lastConfigSig = translationEngine.currentConfigSignature()

        Log.i(TAG, "ReaderActivity opened: pages=${session.pages.size} mode=$readerMode autoPre=${BrowserStorage.isAutoPretranslate(prefs)}")

        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }
        readerContainer = FrameLayout(this)
        root.addView(readerContainer, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        // Top HUD (bar + 1px hairline border)
        hudTop = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xE60C0C0E.toInt())
            isClickable = true
            isFocusable = true
        }
        val hudTopBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }
        hudTopBar.addView(
            BrowserUi.iconView(this, kit, BrowserUi.Icon.BACK, "Quay lại", sizeDp = 36, iconPaddingDp = 8) {
                finish()
            }
        )
        hudTopBar.addView(TextView(this).apply {
            text = session.title.ifBlank { "Đọc truyện" }
            setTextColor(kit.CARD_FG)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = dp(4)
            marginEnd = dp(8)
        })
        pageIndicator = TextView(this).apply {
            text = "1 / ${session.pages.size}"
            setTextColor(kit.CARD_FG)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.DEFAULT_BOLD
            background = kit.borderedBg(kit.SECONDARY, kit.BORDER, 8, 1)
            setPadding(dp(9), dp(4), dp(9), dp(4))
        }
        hudTopBar.addView(pageIndicator, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginEnd = dp(4)
        })
        hudTopBar.addView(
            BrowserUi.iconView(this, kit, BrowserUi.Icon.SETTINGS, "Cài đặt", sizeDp = 36, iconPaddingDp = 8) {
                BrowserSettingsSheet.show(
                    activity = this@ReaderActivity,
                    scope = scope,
                    onNetworkChanged = { newSettings ->
                        BrowserNetworkManager.refreshVpnState(this@ReaderActivity)
                        BrowserNetworkManager.applySettings(newSettings, mainExecutor)
                    },
                    onTranslationSettingsChanged = {
                        val nextSig = translationEngine.currentConfigSignature()
                        translationEngine.reloadConfig()
                        if (nextSig != lastConfigSig) {
                            lastConfigSig = nextSig
                            activeJobs.values.forEach { it.cancel() }
                            activeJobs.clear()
                            trMemCache.evictAll()
                            pageStatus.clear()
                            pageError.clear()
                            showOriginalOverride.clear()
                            adapter?.notifyDataSetChanged()
                            scheduleWindow(currentIndex)
                            refreshTranslateButton()
                        }
                    }
                )
            }
        )
        hudTop.addView(hudTopBar)
        hudTop.addView(View(this).apply {
            setBackgroundColor(kit.BORDER)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1))
        root.addView(hudTop, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP))

        // Bottom HUD (1px hairline border + bar)
        hudBottom = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xE60C0C0E.toInt())
            isClickable = true
            isFocusable = true
        }
        hudBottom.addView(View(this).apply {
            setBackgroundColor(kit.BORDER)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1))

        val hudBottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(12))
        }

        modeToggleBtn = TextView(this).apply {
            text = modeLabel(readerMode)
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(kit.CARD_FG)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            background = kit.rippleBg(kit.borderedBg(kit.SECONDARY, kit.BORDER, 9, 1), 9)
            setPadding(dp(8), dp(9), dp(8), dp(9))
            setOnClickListener { cycleReaderMode() }
        }

        // Compact monochrome segmented toggle: Dịch | Gốc
        val segContainer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = kit.borderedBg(kit.SEC_60, kit.BORDER, 9, 1)
            setPadding(dp(2), dp(2), dp(2), dp(2))
        }
        segTranslatedBtn = TextView(this).apply {
            text = "Dịch"
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(dp(6), dp(7), dp(6), dp(7))
            setOnClickListener { setGlobalTranslated(true) }
        }
        segOriginalBtn = TextView(this).apply {
            text = "Gốc"
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(dp(6), dp(7), dp(6), dp(7))
            setOnClickListener { setGlobalTranslated(false) }
        }
        segContainer.addView(segTranslatedBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        segContainer.addView(segOriginalBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        updateOrigSegmentUi()

        translateNowBtn = TextView(this).apply {
            text = "Dịch trang"
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(kit.PRIMARY_FG)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            background = kit.rippleBg(kit.roundBg(kit.PRIMARY, 9), 9, 0x33000000)
            setPadding(dp(8), dp(9), dp(8), dp(9))
            setOnClickListener { enqueuePage(currentIndex, forceTranslate = true) }
        }

        hudBottomBar.addView(modeToggleBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
        hudBottomBar.addView(segContainer, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
        hudBottomBar.addView(translateNowBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        hudBottom.addView(hudBottomBar)
        root.addView(hudBottom, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))

        // Respect notches, punch-holes, and gesture/3-button navigation bars
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            hudTop.setPadding(bars.left, bars.top, bars.right, 0)
            hudBottom.setPadding(bars.left, 0, bars.right, bars.bottom)
            insets
        }

        setContentView(root)
        buildReaderView()
        scheduleWindow(0)
        refreshTranslateButton()
    }

    private fun modeLabel(mode: String): String = when (mode) {
        BrowserStorage.MODE_MANGA -> "Manga ←"
        BrowserStorage.MODE_COMIC -> "Comic →"
        else -> "Webtoon"
    }

    private fun cycleReaderMode() {
        readerMode = when (readerMode) {
            BrowserStorage.MODE_WEBTOON -> BrowserStorage.MODE_MANGA
            BrowserStorage.MODE_MANGA -> BrowserStorage.MODE_COMIC
            else -> BrowserStorage.MODE_WEBTOON
        }
        BrowserStorage.setReaderMode(prefs, readerMode)
        modeToggleBtn.text = modeLabel(readerMode)
        Log.i(TAG, "Switched reader mode -> $readerMode (at page $currentIndex)")
        buildReaderView()
    }

    private fun setGlobalTranslated(showTranslated: Boolean) {
        if (showTranslatedGlobally == showTranslated && showOriginalOverride.isEmpty()) return
        showTranslatedGlobally = showTranslated
        showOriginalOverride.clear()
        updateOrigSegmentUi()
        adapter?.notifyDataSetChanged()
    }

    private fun updateOrigSegmentUi() {
        segTranslatedBtn.background = if (showTranslatedGlobally) kit.roundBg(kit.PRIMARY, 7) else null
        segTranslatedBtn.setTextColor(if (showTranslatedGlobally) kit.PRIMARY_FG else kit.MUTED_FG)
        segTranslatedBtn.setTypeface(null, if (showTranslatedGlobally) Typeface.BOLD else Typeface.NORMAL)

        segOriginalBtn.background = if (!showTranslatedGlobally) kit.roundBg(kit.PRIMARY, 7) else null
        segOriginalBtn.setTextColor(if (!showTranslatedGlobally) kit.PRIMARY_FG else kit.MUTED_FG)
        segOriginalBtn.setTypeface(null, if (!showTranslatedGlobally) Typeface.BOLD else Typeface.NORMAL)
    }

    private fun refreshTranslateButton() {
        if (!::translateNowBtn.isInitialized) return
        val st = pageStatus[currentIndex] ?: PageStatus.IDLE
        when (st) {
            PageStatus.LOADING_IMG, PageStatus.TRANSLATING -> {
                translateNowBtn.text = "Đang dịch…"
                translateNowBtn.alpha = 0.65f
                translateNowBtn.isEnabled = false
            }
            PageStatus.DONE -> {
                translateNowBtn.text = "Đã dịch"
                translateNowBtn.alpha = 0.55f
                translateNowBtn.isEnabled = false
            }
            else -> {
                translateNowBtn.text = "Dịch trang"
                translateNowBtn.alpha = 1f
                translateNowBtn.isEnabled = true
            }
        }
    }

    private fun toggleHud() {
        hudVisible = !hudVisible
        val targetAlpha = if (hudVisible) 1f else 0f
        hudTop.animate().cancel()
        hudBottom.animate().cancel()
        if (hudVisible) {
            hudTop.visibility = View.VISIBLE
            hudBottom.visibility = View.VISIBLE
        }
        hudTop.animate().alpha(targetAlpha).setDuration(150L).withEndAction {
            if (!hudVisible) hudTop.visibility = View.GONE
        }.start()
        hudBottom.animate().alpha(targetAlpha).setDuration(150L).withEndAction {
            if (!hudVisible) hudBottom.visibility = View.GONE
        }.start()
    }

    private fun buildReaderView() {
        readerContainer.removeAllViews()
        recyclerView = null
        viewPager = null
        val pageAdapter = PageAdapter()
        adapter = pageAdapter

        if (readerMode == BrowserStorage.MODE_WEBTOON) {
            val rv = RecyclerView(this).apply {
                layoutManager = LinearLayoutManager(this@ReaderActivity, RecyclerView.VERTICAL, false)
                adapter = pageAdapter
                addOnScrollListener(object : RecyclerView.OnScrollListener() {
                    override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                        val lm = rv.layoutManager as LinearLayoutManager
                        val first = lm.findFirstVisibleItemPosition().coerceAtLeast(0)
                        if (first != currentIndex && first < session.pages.size) {
                            onPageChanged(first)
                        }
                    }
                })
            }
            readerContainer.addView(rv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            rv.scrollToPosition(currentIndex)
            recyclerView = rv
        } else {
            val vp = ViewPager2(this).apply {
                orientation = ViewPager2.ORIENTATION_HORIZONTAL
                layoutDirection = if (readerMode == BrowserStorage.MODE_MANGA) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
                adapter = pageAdapter
                offscreenPageLimit = 1
                registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
                    override fun onPageSelected(position: Int) {
                        onPageChanged(position)
                    }
                })
            }
            readerContainer.addView(vp, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            vp.setCurrentItem(currentIndex, false)
            viewPager = vp
        }
        updateIndicator()
    }

    private fun onPageChanged(newIndex: Int) {
        currentIndex = newIndex
        updateIndicator()
        refreshTranslateButton()
        scheduleWindow(newIndex)
    }

    private fun updateIndicator() {
        pageIndicator.text = "${currentIndex + 1} / ${session.pages.size}"
    }

    /**
     * Schedules current visible page + up to [PRETRANSLATE_AHEAD] upcoming pages,
     * and cancels stale background jobs outside the active reading window.
     */
    private fun scheduleWindow(centerIdx: Int) {
        val autoPre = BrowserStorage.isAutoPretranslate(prefs)
        val endIdx = if (autoPre) minOf(session.pages.lastIndex, centerIdx + PRETRANSLATE_AHEAD) else centerIdx
        val window = (centerIdx..endIdx).toSet()

        // Cancel out-of-window jobs so we don't burn API quota or CPU
        activeJobs.entries.toList().forEach { (idx, job) ->
            if (idx !in window && job.isActive) {
                Log.d(TAG, "Cancelling stale pre-translate job for page[$idx] (window=$window)")
                job.cancel()
                activeJobs.remove(idx)
                if (pageStatus[idx] == PageStatus.TRANSLATING || pageStatus[idx] == PageStatus.LOADING_IMG) {
                    pageStatus[idx] = PageStatus.IDLE
                }
            }
        }

        for (idx in centerIdx..endIdx) {
            enqueuePage(idx, forceTranslate = autoPre)
        }
    }

    private fun enqueuePage(idx: Int, forceTranslate: Boolean) {
        if (idx !in session.pages.indices) return
        if (activeJobs[idx]?.isActive == true) return
        if (trMemCache.get(idx) != null && pageStatus[idx] == PageStatus.DONE) return
        if (!forceTranslate && origMemCache.get(idx) != null) return

        val job = scope.launch {
            try {
                val page = session.pages[idx]
                // 1. Ensure original Bitmap is loaded (always useful for instant toggle)
                var orig = origMemCache.get(idx)
                if (orig == null) {
                    pageStatus[idx] = PageStatus.LOADING_IMG
                    adapter?.notifyItemChanged(idx)
                    if (idx == currentIndex) refreshTranslateButton()
                    orig = withContext(Dispatchers.IO) { downloadOrDecode(page) }
                    origMemCache.put(idx, orig)
                    adapter?.notifyItemChanged(idx)
                }

                if (!forceTranslate) {
                    pageStatus[idx] = PageStatus.IDLE
                    adapter?.notifyItemChanged(idx)
                    if (idx == currentIndex) refreshTranslateButton()
                    return@launch
                }

                // 2. Check disk LRU cache first
                val cfg = translationEngine.currentConfigSignature()
                val cacheKey = ReaderTranslationCache.buildKey(
                    imageUrl = page.url,
                    srcLang = cfg.srcLang,
                    tgtLang = cfg.tgtLang,
                    engine = cfg.engine,
                    inpaintEnabled = cfg.inpaintEnabled,
                    dilatePx = cfg.dilatePx,
                    speechFont = cfg.speechFont,
                    thoughtFont = cfg.thoughtFont,
                    bubbleDistinction = cfg.bubbleDistinction
                )

                val cachedFile = withContext(Dispatchers.IO) { diskCache.getFile(cacheKey) }
                if (cachedFile != null) {
                    val cachedBmp = withContext(Dispatchers.IO) { decodeFileSafely(cachedFile.absolutePath) }
                    if (cachedBmp != null) {
                        trMemCache.put(idx, cachedBmp)
                        pageStatus[idx] = PageStatus.DONE
                        Log.d(TAG, "Cache HIT page[$idx] key=${cacheKey.take(10)}")
                        adapter?.notifyItemChanged(idx)
                        if (idx == currentIndex) refreshTranslateButton()
                        return@launch
                    }
                }

                // 3. Run AI pipeline serialized through semaphore (safe memory & CPU usage)
                pageStatus[idx] = PageStatus.TRANSLATING
                pageError.remove(idx)
                adapter?.notifyItemChanged(idx)
                if (idx == currentIndex) refreshTranslateButton()

                val translated = SharedPageTranslationEngine.withPermit {
                    translationEngine.translatePage(orig, idx)
                }
                trMemCache.put(idx, translated)
                pageStatus[idx] = PageStatus.DONE
                adapter?.notifyItemChanged(idx)
                if (idx == currentIndex) refreshTranslateButton()

                // 4. Persist rendered JPEG to LRU disk cache in background
                withContext(Dispatchers.IO) {
                    val baos = ByteArrayOutputStream()
                    translated.compress(Bitmap.CompressFormat.JPEG, 90, baos)
                    diskCache.putBytes(cacheKey, baos.toByteArray())
                }
                Log.i(TAG, "Completed & cached page[$idx] key=${cacheKey.take(10)}")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Log.e(TAG, "Page[$idx] failed: ${e.javaClass.simpleName}: ${e.message}", e)
                pageStatus[idx] = PageStatus.ERROR
                pageError[idx] = e.message ?: e.javaClass.simpleName
                adapter?.notifyItemChanged(idx)
                if (idx == currentIndex) refreshTranslateButton()
            } finally {
                activeJobs.remove(idx)
            }
        }
        activeJobs[idx] = job
    }

    private fun downloadOrDecode(page: ExtractedPage): Bitmap {
        val bytes = if (!page.dataUrl.isNullOrBlank()) {
            val marker = ";base64,"
            val idx = page.dataUrl.indexOf(marker, ignoreCase = true)
            if (idx < 0) {
                throw IllegalStateException("Dữ liệu ảnh không hợp lệ (trang ${page.index + 1})")
            }
            val b64 = page.dataUrl.substring(idx + marker.length)
            if (!InlineWebProtocol.isBase64WithinLimit(b64.length)) {
                throw IllegalStateException("Ảnh quá lớn (trang ${page.index + 1})")
            }
            Base64.decode(b64, Base64.DEFAULT)
        } else {
            if (page.url.startsWith("blob:", ignoreCase = true)) {
                throw IllegalStateException("Không đọc được ảnh blob: (trang ${page.index + 1})")
            }
            // Scope cookies strictly to the image URL rather than forwarding pageUrl cookies to CDNs
            val scopedCookie = if (page.url.startsWith("http://", true) || page.url.startsWith("https://", true)) {
                runCatching { CookieManager.getInstance().getCookie(page.url) }.getOrNull()
            } else null
            BrowserNetworkManager.fetchBytes(
                url = page.url,
                referer = session.pageUrl,
                userAgent = session.userAgent,
                cookieHeader = scopedCookie
            )
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            throw IllegalStateException("Không giải mã được ảnh trang ${page.index + 1}")
        }
        var sample = InlineWebProtocol.computeSafeSampleSize(bounds.outWidth, bounds.outHeight)
        var lastOom: OutOfMemoryError? = null
        while (sample <= 64) {
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            try {
                return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                    ?: throw IllegalStateException("Không giải mã được ảnh trang ${page.index + 1}")
            } catch (oom: OutOfMemoryError) {
                lastOom = oom
                Log.w(TAG, "OOM decoding reader page ${page.index + 1} (${bounds.outWidth}x${bounds.outHeight}) at sample=$sample, retrying")
                sample *= 2
            }
        }
        throw IllegalStateException("Không đủ bộ nhớ giải mã ảnh trang ${page.index + 1}", lastOom)
    }

    private inner class PageAdapter : RecyclerView.Adapter<PageVH>() {
        override fun getItemCount(): Int = session.pages.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PageVH {
            val frame = FrameLayout(parent.context).apply {
                setBackgroundColor(Color.BLACK)
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    if (readerMode == BrowserStorage.MODE_WEBTOON) {
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    } else {
                        ViewGroup.LayoutParams.MATCH_PARENT
                    }
                )
            }
            val img = ZoomableImageView(parent.context)
            frame.addView(img, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

            val density = parent.context.resources.displayMetrics.density
            val dp = { v: Int -> (v * density).toInt() }
            val badge = TextView(parent.context).apply {
                setTextColor(kit.CARD_FG)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                typeface = Typeface.DEFAULT_BOLD
                maxLines = 1
                background = kit.borderedBg(0xCC16161A.toInt(), kit.BORDER, 10, 1)
                setPadding(dp(8), dp(4), dp(8), dp(4))
            }
            frame.addView(badge, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.TOP or Gravity.END
                topMargin = dp(10)
                marginEnd = dp(10)
            })
            return PageVH(frame, img, badge)
        }

        override fun onBindViewHolder(holder: PageVH, position: Int) {
            val page = session.pages[position]
            val screenW = resources.displayMetrics.widthPixels

            if (readerMode == BrowserStorage.MODE_WEBTOON) {
                val aspect = if (page.width > 0 && page.height > 0) page.height.toFloat() / page.width.toFloat() else 1.45f
                val targetH = (screenW * aspect).toInt().coerceIn(screenW / 2, screenW * 4)
                val lp = holder.frame.layoutParams as? RecyclerView.LayoutParams
                    ?: RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, targetH)
                if (lp.height != targetH || lp.width != ViewGroup.LayoutParams.MATCH_PARENT) {
                    lp.width = ViewGroup.LayoutParams.MATCH_PARENT
                    lp.height = targetH
                    holder.frame.layoutParams = lp
                }
            } else {
                val lp = holder.frame.layoutParams as? RecyclerView.LayoutParams
                    ?: RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                if (lp.height != ViewGroup.LayoutParams.MATCH_PARENT || lp.width != ViewGroup.LayoutParams.MATCH_PARENT) {
                    lp.width = ViewGroup.LayoutParams.MATCH_PARENT
                    lp.height = ViewGroup.LayoutParams.MATCH_PARENT
                    holder.frame.layoutParams = lp
                }
            }

            val trBmp = trMemCache.get(position)
            val origBmp = origMemCache.get(position)
            val forceOrig = showOriginalOverride[position] ?: !showTranslatedGlobally
            val displayBmp = when {
                !forceOrig && trBmp != null -> trBmp
                else -> origBmp
            }
            holder.imageView.setImageBitmap(displayBmp)

            val st = pageStatus[position] ?: PageStatus.IDLE
            when (st) {
                PageStatus.LOADING_IMG -> {
                    holder.badge.text = "Đang tải…"
                    holder.badge.setTextColor(kit.MUTED_FG)
                    holder.badge.background = kit.borderedBg(0xCC16161A.toInt(), kit.BORDER, 10, 1)
                    holder.badge.alpha = 1f
                    holder.badge.visibility = View.VISIBLE
                    holder.badge.setOnClickListener(null)
                }
                PageStatus.TRANSLATING -> {
                    holder.badge.text = "Đang dịch…"
                    holder.badge.setTextColor(kit.CARD_FG)
                    holder.badge.background = kit.borderedBg(0xCC1C1C21.toInt(), kit.HANDLE, 10, 1)
                    holder.badge.alpha = 1f
                    holder.badge.visibility = View.VISIBLE
                    holder.badge.setOnClickListener(null)
                }
                PageStatus.ERROR -> {
                    holder.badge.text = "Thử lại"
                    holder.badge.setTextColor(kit.DESTRUCTIVE)
                    holder.badge.background = kit.borderedBg(0xDD1F1415.toInt(), 0x88E05252.toInt(), 10, 1)
                    holder.badge.alpha = 1f
                    holder.badge.visibility = View.VISIBLE
                    holder.badge.setOnClickListener { enqueuePage(position, forceTranslate = true) }
                }
                PageStatus.DONE -> {
                    holder.badge.text = if (forceOrig) "Gốc" else "Dịch"
                    holder.badge.setTextColor(if (forceOrig) kit.PRIMARY_FG else kit.CARD_FG)
                    holder.badge.background = if (forceOrig) {
                        kit.roundBg(kit.PRIMARY, 10)
                    } else {
                        kit.borderedBg(0xB816161A.toInt(), kit.BORDER, 10, 1)
                    }
                    holder.badge.alpha = if (forceOrig) 0.92f else 0.68f
                    holder.badge.visibility = View.VISIBLE
                    holder.badge.setOnClickListener {
                        showOriginalOverride[position] = !forceOrig
                        notifyItemChanged(position)
                    }
                }
                PageStatus.IDLE -> {
                    holder.badge.text = "Dịch"
                    holder.badge.setTextColor(kit.CARD_FG)
                    holder.badge.background = kit.borderedBg(0xCC16161A.toInt(), kit.HANDLE, 10, 1)
                    holder.badge.alpha = 0.85f
                    holder.badge.visibility = if (origBmp != null) View.VISIBLE else View.GONE
                    holder.badge.setOnClickListener { enqueuePage(position, forceTranslate = true) }
                }
            }

            holder.imageView.onSingleTap = {
                if (trBmp != null) {
                    showOriginalOverride[position] = !forceOrig
                    notifyItemChanged(position)
                } else {
                    toggleHud()
                }
            }
            holder.imageView.onLongTap = { toggleHud() }
        }
    }

    private class PageVH(
        val frame: FrameLayout,
        val imageView: ZoomableImageView,
        val badge: TextView
    ) : RecyclerView.ViewHolder(frame)

    private fun decodeFileSafely(path: String): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = InlineWebProtocol.computeSafeSampleSize(bounds.outWidth, bounds.outHeight)
        while (sample <= 64) {
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            try {
                return BitmapFactory.decodeFile(path, opts)
            } catch (_: OutOfMemoryError) {
                Log.w(TAG, "OOM decoding cached file (${bounds.outWidth}x${bounds.outHeight}) at sample=$sample, retrying")
                sample *= 2
            }
        }
        return null
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (com.mangatranslator.App.shouldTrimMemory(level)) {
            origMemCache.evictAll()
            trMemCache.evictAll()
            SharedPageTranslationEngine.releaseInactiveOcrIfIdle()
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        origMemCache.evictAll()
        trMemCache.evictAll()
        SharedPageTranslationEngine.releaseInactiveOcrIfIdle()
    }

    override fun onDestroy() {
        BrowserUi.dismissTrackedDialogs(this)
        activeJobs.values.forEach { it.cancel() }
        activeJobs.clear()
        scope.cancel()
        origMemCache.evictAll()
        trMemCache.evictAll()
        if (engineAcquired) {
            engineAcquired = false
            SharedPageTranslationEngine.release(closeWhenIdle = true)
        }
        super.onDestroy()
    }
}
