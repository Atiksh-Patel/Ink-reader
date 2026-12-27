package com.manhwa.reader

import android.animation.ValueAnimator
import android.app.Activity
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.provider.OpenableColumns
import android.provider.Settings
import android.util.LruCache
import android.view.Gravity
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.ScaleGestureDetector
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import java.io.File
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

class MainActivity : Activity() {

    private val behind = 2
    private val ahead = 6
    private val maxPixels = 10_000_000L

    private lateinit var rv: RecyclerView
    private lateinit var lm: LinearLayoutManager
    private lateinit var scroller: ScrollerView
    private lateinit var banner: LinearLayout
    private lateinit var titleView: TextView
    private lateinit var status: TextView
    private lateinit var brightBar: BrightnessBar
    private lateinit var bottomScrim: View
    private lateinit var dots: DotsView
    private lateinit var menuPanel: GlassPanel
    private lateinit var upscaleSwitch: GlassSwitch
    private var menuOpen = false
    private var menuDismissGesture = false
    private var upscalerEnabled = false
    private lateinit var insetsCtl: WindowInsetsControllerCompat

    private var renderer: PdfRenderer? = null
    private var pfd: ParcelFileDescriptor? = null
    private val lock = Any()
    private val exec = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("positions", MODE_PRIVATE) }

    private var heights = IntArray(0)
    private var prefix = LongArray(1)
    private var total = 0L
    private var posKey: String? = null
    private var docTitle = ""
    private var screenW = 0
    private val inFlight = HashSet<Int>()
    @Volatile private var wantFirst = 0
    @Volatile private var wantLast = 0

    // where you are right now (visible pages)
    @Volatile private var focusFirst = 0
    @Volatile private var focusLast = 0

    /**
     * Page cache that drops the pages farthest from where you are reading
     * (pages behind you go first). The visible pages and the next two are never dropped,
     * so a few very long pages can't push out the pages you're about to read.
     */
    private inner class PageCache {
        private val map = HashMap<Int, Bitmap>()
        private var bytes = 0L
        val budget: Long = Runtime.getRuntime().maxMemory() / 3

        @Synchronized fun get(k: Int): Bitmap? = map[k]

        @Synchronized fun put(k: Int, v: Bitmap) {
            map.put(k, v)?.let { bytes -= it.byteCount }
            bytes += v.byteCount
            trim()
        }

        @Synchronized fun evictAll() {
            map.clear()
            bytes = 0L
        }

        private fun trim() {
            while (bytes > budget) {
                var victim = -1
                var worst = -1
                for (k in map.keys) {
                    if (k >= focusFirst && k <= focusLast + 2) continue
                    val score = if (k > focusLast) k - focusLast else (focusFirst - k) + 2
                    if (score > worst) { worst = score; victim = k }
                }
                if (victim < 0) break
                bytes -= map.remove(victim)!!.byteCount
            }
        }
    }

    private val cache = PageCache()

    private var leanAt = 0L
    private var leanValue = false

    /** True in Battery Saver, or when the battery is at 20% or less and not charging. */
    private fun lean(): Boolean {
        val now = System.currentTimeMillis()
        if (now - leanAt < 5000) return leanValue
        leanAt = now
        var v = false
        try {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            v = pm.isPowerSaveMode
            if (!v) {
                val i = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                if (i != null) {
                    val level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                    val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
                    val status = i.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
                    val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                        status == BatteryManager.BATTERY_STATUS_FULL
                    v = !charging && level >= 0 && level * 100 / max(1, scale) <= 20
                }
            }
        } catch (_: Exception) {}
        leanValue = v
        return v
    }

    private fun pageBytes(p: Int): Long =
        min(screenW.toLong() * heights[p], maxPixels) * 4

    @Suppress("DEPRECATION")
    private fun enableHighRefresh() {
        try {
            val disp = if (Build.VERSION.SDK_INT >= 30) display else windowManager.defaultDisplay
            if (disp != null) {
                val a = window.attributes
                if (Build.VERSION.SDK_INT >= 23) {
                    val cur = disp.mode
                    val best = disp.supportedModes
                        .filter {
                            it.physicalWidth == cur.physicalWidth &&
                                it.physicalHeight == cur.physicalHeight
                        }
                        .maxByOrNull { it.refreshRate }
                    if (best != null) {
                        a.preferredDisplayModeId = best.modeId
                        a.preferredRefreshRate = best.refreshRate
                    }
                } else {
                    a.preferredRefreshRate = disp.supportedRefreshRates.maxOrNull() ?: 0f
                }
                window.attributes = a
            }
        } catch (_: Exception) {}
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (Build.VERSION.SDK_INT >= 28) {
            val a = window.attributes
            a.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            window.attributes = a
        }
        enableHighRefresh()
        WindowCompat.setDecorFitsSystemWindows(window, false)
        // no solid black behind the phone's bars: our own glass panels sit there instead
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= 29) {
            window.isStatusBarContrastEnforced = false
            window.isNavigationBarContrastEnforced = false
        }
        insetsCtl = WindowCompat.getInsetsController(window, window.decorView).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            // light icons, because the bars sit over dark scrims
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
            hide(WindowInsetsCompat.Type.systemBars())
        }
        screenW = resources.displayMetrics.widthPixels

        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }

        lm = LinearLayoutManager(this)
        rv = RecyclerView(this).apply {
            layoutManager = lm
            overScrollMode = View.OVER_SCROLL_NEVER
            itemAnimator = null
            setItemViewCacheSize(6)
            clipToPadding = false
            pivotX = 0f
            pivotY = 0f
        }
        root.addView(rv, FrameLayout.LayoutParams(-1, -1))

        status = TextView(this).apply {
            setTextColor(0xFF888888.toInt()); textSize = 15f; gravity = Gravity.CENTER
        }
        root.addView(status, FrameLayout.LayoutParams(-1, -1))

        // Soft dark fade behind the home button / gesture bar when the layout is showing
        bottomScrim = View(this).apply {
            background = glassBand(false)
            visibility = View.GONE
        }
        root.addView(bottomScrim, FrameLayout.LayoutParams(-1, dp(24), Gravity.BOTTOM))

        // Pin + page label (right edge)
        scroller = ScrollerView(this).apply { visibility = View.GONE }
        root.addView(
            scroller,
            FrameLayout.LayoutParams(dp(120), -1, Gravity.END).apply {
                topMargin = dp(76); bottomMargin = dp(40)
            }
        )
        scroller.onDrag = { f ->
            val maxOff = scrollRange()
            val off = (f * maxOff).toLong()
            scroller.label = pageLabelAt(off)
            scrollToOffset(off)
            rv.post { prefetch() }
        }

        // Minimal top banner: back arrow + title
        val back = BackView(this).apply { setOnClickListener { finish() } }
        titleView = TextView(this).apply {
            setTextColor(0xFFEDEDED.toInt()); textSize = 15f
            maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
            setShadowLayer(3f * resources.displayMetrics.density, 0f, 1f, 0xB0000000.toInt())
        }
        dots = DotsView(this).apply {
            setOnClickListener { if (menuOpen) closeMenu() else openMenu() }
        }
        banner = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = glassBand(true)
            setPadding(dp(4), dp(32), dp(8), dp(10))
            isClickable = true
            visibility = View.GONE
            addView(back, LinearLayout.LayoutParams(dp(44), dp(44)))
            addView(titleView, LinearLayout.LayoutParams(0, -2, 1f))
            addView(dots, LinearLayout.LayoutParams(dp(44), dp(44)))
        }
        root.addView(banner, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))

        // Three-dots menu: a glass card with the upscaler switch
        upscalerEnabled = prefs.getBoolean("upscaler_enabled", false)
        upscaleSwitch = GlassSwitch(this).apply {
            setState(upscalerEnabled, false)
            onChange = { on -> setUpscaler(on) }
        }
        val upscaleLabel = TextView(this).apply {
            text = "AI upscaler"
            setTextColor(0xFFF2F2F4.toInt())
            textSize = 15f
        }
        menuPanel = GlassPanel(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), dp(14), dp(16), dp(18))
            visibility = View.GONE
            alpha = 0f
            isClickable = true
            setOnClickListener { upscaleSwitch.toggle() }
            addView(upscaleLabel, LinearLayout.LayoutParams(0, -2, 1f))
            addView(upscaleSwitch, LinearLayout.LayoutParams(-2, -2))
        }
        root.addView(
            menuPanel,
            FrameLayout.LayoutParams(dp(230), -2, Gravity.TOP or Gravity.END).apply {
                rightMargin = dp(12)
            }
        )

        // Brightness bar (left edge, appears after holding the upper-left area)
        brightBar = BrightnessBar(this).apply {
            visibility = View.GONE
            alpha = 0f
            onLevel = { setBrightness(it) }
            onTouchStart = { main.removeCallbacks(hideBarRunnable) }
            onTouchEnd = { scheduleHideBar() }
        }
        root.addView(
            brightBar,
            FrameLayout.LayoutParams(dp(56), dp(230), Gravity.START or Gravity.TOP).apply {
                leftMargin = dp(24); topMargin = dp(140)
            }
        )
        setBrightness(prefs.getFloat("sub_brightness", 1f))

        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val top = max(
                insets.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.statusBars()).top,
                insets.getInsets(WindowInsetsCompat.Type.displayCutout()).top
            )
            banner.setPadding(dp(4), top + dp(8), dp(8), dp(10))
            val navBottom = insets.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.navigationBars()).bottom
            val panelH = max(navBottom, dp(16))
            val blp = bottomScrim.layoutParams
            if (blp.height != panelH) {
                blp.height = panelH
                bottomScrim.layoutParams = blp
            }
            insets
        }

        setContentView(root)

        setupZoom()
        setupTouch()
        handleIntent(intent)
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    /** Semi-transparent glass band: light tint, soft sheen, hairline on the inner edge. */
    private fun glassBand(top: Boolean): LayerDrawable {
        val base = GradientDrawable().apply { setColor(0x8010131A.toInt()) }
        val sheen = GradientDrawable(
            if (top) GradientDrawable.Orientation.TOP_BOTTOM else GradientDrawable.Orientation.BOTTOM_TOP,
            intArrayOf(0x30FFFFFF, 0x00FFFFFF)
        )
        val line = GradientDrawable().apply { setColor(0x40FFFFFF) }
        return LayerDrawable(arrayOf(base, sheen, line)).apply {
            setLayerGravity(2, if (top) Gravity.BOTTOM else Gravity.TOP)
            setLayerHeight(2, maxOf(1, dp(1)))
        }
    }

    // ---------- Opening ----------

    private fun handleIntent(i: Intent?) {
        val uri = i?.data
        if (uri != null) load(uri) else pick()
    }

    private fun pick() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE).setType("application/pdf")
        startActivityForResult(i, 1)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val u = data?.data
        if (resultCode == RESULT_OK && u != null) load(u) else finish()
    }

    private fun openRenderer(uri: Uri): Pair<PdfRenderer, ParcelFileDescriptor> {
        try {
            val f = contentResolver.openFileDescriptor(uri, "r")!!
            try { return PdfRenderer(f) to f } catch (e: Exception) { f.close(); throw e }
        } catch (e: Exception) {
            val file = File(cacheDir, "current.pdf")
            contentResolver.openInputStream(uri)!!.use { input ->
                file.outputStream().use { input.copyTo(it) }
            }
            val f = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            return PdfRenderer(f) to f
        }
    }

    private fun keyFor(uri: Uri): String {
        var name: String? = null
        var size = -1L
        try {
            contentResolver.query(
                uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null, null, null
            )?.use { c ->
                if (c.moveToFirst()) {
                    val n = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val s = c.getColumnIndex(OpenableColumns.SIZE)
                    if (n >= 0) name = c.getString(n)
                    if (s >= 0 && !c.isNull(s)) size = c.getLong(s)
                }
            }
        } catch (_: Exception) {}
        val nm = name ?: uri.lastPathSegment ?: uri.toString()
        if (size < 0 && uri.scheme == "file") size = File(uri.path ?: "").length()
        docTitle = nm.removeSuffix(".pdf").removeSuffix(".PDF")
        return "$nm|$size"
    }

    private fun load(uri: Uri) {
        savePosition()
        posKey = keyFor(uri)
        titleView.text = docTitle
        status.text = "Loading…"
        status.visibility = View.VISIBLE
        Thread {
            try {
                val (r, f) = openRenderer(uri)
                val h = IntArray(r.pageCount)
                for (i in h.indices) {
                    val p = r.openPage(i)
                    try {
                        h[i] = max(1, (screenW.toLong() * p.height / p.width).toInt())
                    } finally { p.close() }
                }
                main.post { show(r, f, h) }
            } catch (e: Exception) {
                main.post { posKey = null; status.text = "Couldn't open this PDF" }
            }
        }.start()
    }

    private fun show(r: PdfRenderer, f: ParcelFileDescriptor, h: IntArray) {
        synchronized(lock) {
            renderer?.close(); pfd?.close()
            renderer = r; pfd = f
        }
        cache.evictAll(); inFlight.clear()
        heights = h
        prefix = LongArray(h.size + 1)
        for (i in h.indices) prefix[i + 1] = prefix[i] + h[i]
        total = prefix[h.size]
        status.visibility = View.GONE
        resetZoom()

        var startPage = 0
        val saved = posKey?.let { prefs.getString(it, null) }?.split(":")
        var restore: Pair<Int, Float>? = null
        if (saved != null && saved.size == 2) {
            val p = saved[0].toIntOrNull()
            val fr = saved[1].toFloatOrNull()
            if (p != null && fr != null && p in h.indices) {
                startPage = p
                restore = p to fr
            }
        }
        wantFirst = max(0, startPage - behind)
        wantLast = min(h.size - 1, startPage + ahead)

        rv.adapter = PageAdapter()
        restore?.let { (p, fr) ->
            lm.scrollToPositionWithOffset(p, -(fr * h[p]).toInt())
        }

        rv.clearOnScrollListeners()
        rv.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                prefetch()
                if (scroller.visibility == View.VISIBLE && !scroller.dragging) {
                    updateScroller()
                    scheduleUiHide()
                }
            }
            override fun onScrollStateChanged(rv: RecyclerView, state: Int) {
                if (state == RecyclerView.SCROLL_STATE_IDLE) savePosition()
            }
        })
        rv.post { prefetch() }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    // ---------- Position memory ----------

    private fun savePosition() {
        val k = posKey ?: return
        if (heights.isEmpty()) return
        val first = lm.findFirstVisibleItemPosition()
        if (first < 0 || first >= heights.size) return
        val top = lm.findViewByPosition(first)?.top ?: 0
        val frac = (-top / heights[first].toFloat()).coerceIn(0f, 1f)
        prefs.edit().putString(k, "$first:$frac").apply()
    }

    override fun onPause() {
        super.onPause()
        savePosition()
        try { contentResolver.unregisterContentObserver(brightObserver) } catch (_: Exception) {}
    }
    override fun onStop() { super.onStop(); savePosition() }

    // ---------- Pin ----------

    /** "x/y" label. Blends from the top of the screen (start) to the bottom (end) so the last page shows at the end. */
    private fun pageLabelAt(off: Long): String {
        val n = heights.size
        if (n == 0) return ""
        val maxOff = scrollRange()
        val f = (off.toFloat() / maxOff).coerceIn(0f, 1f)
        val probe = off + (f * (rv.height / zoom)).toLong()
        var idx = java.util.Arrays.binarySearch(prefix, 0, n, probe)
        if (idx < 0) idx = -idx - 2
        val p = idx.coerceIn(0, n - 1)
        return "${p + 1}/$n"
    }

    private fun updateScroller(snap: Boolean = false) {
        if (heights.isEmpty()) return
        val first = lm.findFirstVisibleItemPosition()
        if (first < 0) return
        val top = lm.findViewByPosition(first)?.top ?: 0
        val cur = prefix[first] - top
        val maxOff = scrollRange()
        scroller.label = pageLabelAt(cur)
        scroller.setFrac(cur.toFloat() / maxOff, snap)
    }

    private fun scrollToOffset(off: Long) {
        val n = heights.size
        if (n == 0) return
        var idx = java.util.Arrays.binarySearch(prefix, 0, n, off)
        if (idx < 0) idx = -idx - 2
        val p = idx.coerceIn(0, n - 1)
        lm.scrollToPositionWithOffset(p, -(off - prefix[p]).toInt())
    }

    private val uiHideMs = 1500L   // layout hides this long after your last touch / scroll

    /** Shows/hides the phone's own bars (status bar + notch area, home button / gesture bar). */
    private fun setSystemBars(show: Boolean) {
        if (show) insetsCtl.show(WindowInsetsCompat.Type.systemBars())
        else insetsCtl.hide(WindowInsetsCompat.Type.systemBars())
    }

    private val hideUiRunnable = Runnable {
        forceCloseMenu()
        banner.visibility = View.GONE
        scroller.visibility = View.GONE
        bottomScrim.visibility = View.GONE
        setSystemBars(false)
    }

    private fun scheduleUiHide() {
        main.removeCallbacks(hideUiRunnable)
        if (menuOpen) return   // stay open while the menu is showing
        main.postDelayed(hideUiRunnable, uiHideMs)
    }

    // ---------- Three-dots menu ----------

    private fun setUpscaler(on: Boolean) {
        upscalerEnabled = on
        prefs.edit().putBoolean("upscaler_enabled", on).apply()
        // the upscaler (v2.0) will hook in here
    }

    private fun openMenu() {
        menuOpen = true
        main.removeCallbacks(hideUiRunnable)
        val lp = menuPanel.layoutParams as FrameLayout.LayoutParams
        lp.topMargin = banner.bottom + dp(6)
        menuPanel.layoutParams = lp
        menuPanel.animate().cancel()
        menuPanel.visibility = View.VISIBLE
        menuPanel.translationY = -dp(6).toFloat()
        menuPanel.animate().alpha(1f).translationY(0f).setDuration(160).start()
    }

    private fun closeMenu() {
        if (!menuOpen) return
        menuOpen = false
        menuPanel.animate().cancel()
        menuPanel.animate().alpha(0f).setDuration(120)
            .withEndAction { menuPanel.visibility = View.GONE }.start()
        scheduleUiHide()
    }

    private fun forceCloseMenu() {
        menuOpen = false
        menuPanel.animate().cancel()
        menuPanel.alpha = 0f
        menuPanel.visibility = View.GONE
    }

    private fun inMenuArea(x: Float, y: Float): Boolean {
        if (menuPanel.visibility == View.VISIBLE &&
            x >= menuPanel.left && x <= menuPanel.right &&
            y >= menuPanel.top && y <= menuPanel.bottom
        ) return true
        val dl = banner.left + dots.left
        val dt = banner.top + dots.top
        return x >= dl && x <= dl + dots.width && y >= dt && y <= dt + dots.height
    }

    private fun toggleUi() {
        if (banner.visibility == View.VISIBLE) {
            main.removeCallbacks(hideUiRunnable)
            forceCloseMenu()
            banner.visibility = View.GONE
            scroller.visibility = View.GONE
            bottomScrim.visibility = View.GONE
            setSystemBars(false)
        } else {
            banner.visibility = View.VISIBLE
            scroller.visibility = View.VISIBLE
            bottomScrim.visibility = View.VISIBLE
            setSystemBars(true)
            updateScroller(snap = true)
            scheduleUiHide()
        }
    }

    // ---------- Rendering / preloading ----------

    private fun prefetch() {
        val n = heights.size
        if (n == 0) return
        val first = max(0, lm.findFirstVisibleItemPosition())
        val last = max(first, lm.findLastVisibleItemPosition())
        focusFirst = first
        focusLast = last

        // Plan the window by memory as well as by page count, so very long pages
        // don't make the cache thrash. The next two pages are always preloaded.
        val budget = cache.budget * 9 / 10
        var used = 0L
        for (p in first..last) used += pageBytes(p)

        var hi = last
        var cnt = 0
        while (hi + 1 < n && cnt < ahead) {
            val b = pageBytes(hi + 1)
            if (cnt >= 2 && used + b > budget) break
            used += b; hi++; cnt++
        }

        // low battery / Battery Saver: skip the pages behind you, spend the work on what's ahead
        val behindNow = if (lean()) 0 else behind
        var lo = first
        cnt = 0
        while (lo - 1 >= 0 && cnt < behindNow) {
            val b = pageBytes(lo - 1)
            if (used + b > budget) break
            used += b; lo--; cnt++
        }

        wantFirst = lo
        wantLast = hi
        for (p in first..hi) request(p)
        for (p in first - 1 downTo lo) request(p)
    }

    private fun request(pos: Int) {
        if (pos < 0 || pos >= heights.size) return
        if (cache.get(pos) != null || !inFlight.add(pos)) return
        exec.execute {
            if (pos < wantFirst || pos > wantLast) {
                main.post { inFlight.remove(pos); prefetch() }
                return@execute
            }
            val bmp = renderPage(pos)
            main.post {
                inFlight.remove(pos)
                if (bmp != null) {
                    cache.put(pos, bmp)
                    (rv.findViewHolderForAdapterPosition(pos) as? PageVH)?.iv?.setImageBitmap(bmp)
                }
            }
        }
    }

    private fun renderPage(pos: Int): Bitmap? {
        return try {
            var w = screenW
            var h = heights[pos]
            if (w.toLong() * h > maxPixels) {
                val f = sqrt(maxPixels.toDouble() / (w.toLong() * h))
                w = max(1, (w * f).toInt()); h = max(1, (h * f).toInt())
            }
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            bmp.eraseColor(Color.WHITE)
            synchronized(lock) {
                val r = renderer ?: return null
                val page = r.openPage(pos)
                try { page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY) }
                finally { page.close() }
            }
            bmp
        } catch (e: OutOfMemoryError) {
            cache.evictAll(); null
        } catch (e: Exception) {
            null
        }
    }

    class PageVH(val iv: ImageView) : RecyclerView.ViewHolder(iv)

    inner class PageAdapter : RecyclerView.Adapter<PageVH>() {
        override fun getItemCount() = heights.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PageVH {
            val iv = ImageView(parent.context).apply {
                layoutParams = RecyclerView.LayoutParams(-1, 100)
                scaleType = ImageView.ScaleType.FIT_XY
                setBackgroundColor(0xFF0B0B0B.toInt())
            }
            return PageVH(iv)
        }

        override fun onBindViewHolder(h: PageVH, pos: Int) {
            val lp = h.iv.layoutParams
            lp.height = heights[pos]
            h.iv.layoutParams = lp
            wantFirst = min(wantFirst, pos); wantLast = max(wantLast, pos)
            val b = cache.get(pos)
            if (b != null) h.iv.setImageBitmap(b) else {
                h.iv.setImageDrawable(null)
                request(pos)
            }
        }

        override fun onViewRecycled(h: PageVH) { h.iv.setImageDrawable(null) }
    }

    // ---------- Brightness: a sub-meter of the system brightness ----------
    // The bar is a share (0..1) of the phone's own brightness slider.
    // 100% = exactly the system level (and auto-brightness keeps working).
    // Lower = dimmer than the system level, and it keeps following the system slider.
    // 0% = the dimmest the screen can go (never fully off), so you can always slide back up.

    private var sub = 1f

    private fun systemBrightness(): Float = try {
        (Settings.System.getInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS) / 255f)
            .coerceIn(0.02f, 1f)
    } catch (_: Exception) { 0.5f }

    private fun applyBrightness() {
        val a = window.attributes
        a.screenBrightness =
            if (sub >= 0.99f) WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
            else (systemBrightness() * sub).coerceIn(0.01f, 1f)
        window.attributes = a
    }

    private fun currentBrightness(): Float = sub

    private fun setBrightness(v: Float) {
        sub = v.coerceIn(0f, 1f)
        brightBar.level = sub
        applyBrightness()
    }

    // follow the system slider live
    private val brightObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) { applyBrightness() }
    }

    override fun onResume() {
        super.onResume()
        contentResolver.registerContentObserver(
            Settings.System.getUriFor(Settings.System.SCREEN_BRIGHTNESS), false, brightObserver
        )
        applyBrightness()
    }

    private val hideBarRunnable = Runnable {
        brightBar.animate().cancel()
        brightBar.animate().alpha(0f).scaleX(0.92f).scaleY(0.92f).setDuration(220)
            .withEndAction { brightBar.visibility = View.GONE }.start()
    }

    private fun showBrightBar(level: Float) {
        main.removeCallbacks(hideBarRunnable)
        brightBar.animate().cancel()
        brightBar.level = level
        if (brightBar.visibility != View.VISIBLE) {
            brightBar.alpha = 0f; brightBar.scaleX = 0.92f; brightBar.scaleY = 0.92f
            brightBar.visibility = View.VISIBLE
        }
        brightBar.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(180).start()
    }

    private fun scheduleHideBar() {
        prefs.edit().putFloat("sub_brightness", sub).apply()
        main.removeCallbacks(hideBarRunnable)
        main.postDelayed(hideBarRunnable, 1600)
    }

    // ---------- Zoom: pinch, double-tap + drag (one hand), double-tap ----------

    private var zoom = 1f
    private val maxZoom = 4f
    private var scrollRem = 0f
    private var zoomAnim: ValueAnimator? = null
    private lateinit var scaleDetector: ScaleGestureDetector
    private lateinit var tapDetector: GestureDetector
    private var scaledThisGesture = false
    private var lastFx = 0f
    private var lastFy = 0f

    private fun scrollRange(): Long = max(1L, total + rv.paddingBottom - rv.height)

    private fun clampTx(tx: Float, s: Float): Float {
        val w = rv.width.toFloat()
        return tx.coerceIn(w * (1f - s), 0f)
    }

    /** While zoomed the screen shows only the top 1/zoom of the list, so add bottom room to reach the end. */
    private fun updateRvPadding() {
        val pb = (rv.height * (1f - 1f / zoom)).toInt()
        if (rv.paddingBottom != pb) rv.setPadding(0, 0, 0, pb)
    }

    private fun scrollRvBy(dy: Float) {
        val t = dy + scrollRem
        val i = t.toInt()
        scrollRem = t - i
        if (i != 0) rv.scrollBy(0, i)
    }

    private fun applyZoom(target: Float, fx: Float, fy: Float) {
        val s0 = zoom
        val s1 = target.coerceIn(1f, maxZoom)
        if (s1 == s0) return
        val tx = fx - (fx - rv.translationX) * s1 / s0
        zoom = s1
        rv.scaleX = s1
        rv.scaleY = s1
        rv.translationX = clampTx(tx, s1)
        updateRvPadding()
        scrollRvBy(fy / s0 - fy / s1)   // keep the content under your fingers in place
    }

    private fun resetZoom() {
        zoomAnim?.cancel()
        zoom = 1f
        rv.scaleX = 1f
        rv.scaleY = 1f
        rv.translationX = 0f
        rv.setPadding(0, 0, 0, 0)
    }

    private fun toggleZoomAt(fx: Float, fy: Float) {
        val to = if (zoom > 1.05f) 1f else 2f
        zoomAnim?.cancel()
        zoomAnim = ValueAnimator.ofFloat(zoom, to).apply {
            duration = 220
            addUpdateListener { applyZoom(it.animatedValue as Float, fx, fy) }
            start()
        }
    }

    private fun setupZoom() {
        scaleDetector = ScaleGestureDetector(this,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScaleBegin(d: ScaleGestureDetector): Boolean {
                    zoomAnim?.cancel()
                    scaledThisGesture = true
                    lastFx = d.focusX; lastFy = d.focusY
                    return true
                }
                override fun onScale(d: ScaleGestureDetector): Boolean {
                    val fx = d.focusX; val fy = d.focusY
                    applyZoom(zoom * d.scaleFactor, fx, fy)
                    // moving two fingers also pans
                    rv.translationX = clampTx(rv.translationX + (fx - lastFx), zoom)
                    scrollRvBy(-(fy - lastFy) / zoom)
                    lastFx = fx; lastFy = fy
                    return true
                }
            })
        // double tap, then drag: down = zoom in, up = zoom out
        scaleDetector.isQuickScaleEnabled = true

        tapDetector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDoubleTap(e: MotionEvent): Boolean {
                doubleTapGesture = true
                return false
            }
            override fun onDoubleTapEvent(e: MotionEvent): Boolean {
                if (e.actionMasked == MotionEvent.ACTION_UP && !scaledThisGesture) {
                    toggleZoomAt(e.x, e.y)   // plain double tap: 1x <-> 2x
                }
                return false
            }
        })
    }

    // ---------- Touch: one tap = UI, hold in upper-left = brightness ----------

    private val holdMs = 1000L
    private val holdZoneX = 0.5f   // left 50% of the screen width
    private val holdZoneY = 0.4f   // top 40% of the screen height

    private var curX = 0f
    private var curY = 0f
    private var rawDownX = 0f
    private var rawDownY = 0f
    private var downTime = 0L
    private var moved = false
    private var ignoreTap = false
    private var holdFired = false
    private var brightDrag = false
    private var dragStartLevel = 0f
    private var doubleTapGesture = false
    private var overlayGesture = false
    private var swallow = false
    private var detReset = false
    private var lastPanX = 0f
    private var pendingToggle = false
    private var tapRawX = 0f
    private var tapRawY = 0f

    private val toggleRunnable = Runnable {
        pendingToggle = false
        toggleUi()
    }

    private val holdRunnable = Runnable {
        holdFired = true
        brightDrag = true
        dragStartLevel = currentBrightness()
        showBrightBar(dragStartLevel)
        rv.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
    }

    private fun onOverlay(x: Float, y: Float): Boolean {
        if (menuPanel.visibility == View.VISIBLE &&
            x >= menuPanel.left && x <= menuPanel.right &&
            y >= menuPanel.top && y <= menuPanel.bottom
        ) return true
        if (banner.visibility == View.VISIBLE && y <= banner.bottom) return true
        if (scroller.visibility == View.VISIBLE && x >= scroller.right - dp(52) &&
            y >= scroller.top && y <= scroller.bottom
        ) return true
        if (brightBar.visibility == View.VISIBLE &&
            x >= brightBar.left && x <= brightBar.right &&
            y >= brightBar.top && y <= brightBar.bottom
        ) return true
        return false
    }

    private fun cancelCopy(ev: MotionEvent): MotionEvent {
        val c = MotionEvent.obtain(ev)
        c.action = MotionEvent.ACTION_CANCEL
        return c
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (heights.isEmpty()) return super.dispatchTouchEvent(ev)
        curX = ev.x; curY = ev.y

        // a tap outside the open menu only closes it
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            menuDismissGesture = menuOpen && !inMenuArea(ev.x, ev.y)
            if (menuDismissGesture) closeMenu()
        }
        if (menuDismissGesture) {
            if (ev.actionMasked == MotionEvent.ACTION_UP ||
                ev.actionMasked == MotionEvent.ACTION_CANCEL
            ) menuDismissGesture = false
            return true
        }

        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            zoomAnim?.cancel()
            rawDownX = ev.x; rawDownY = ev.y
            overlayGesture = onOverlay(ev.x, ev.y)
            swallow = false; detReset = false
            scaledThisGesture = false; doubleTapGesture = false
            lastPanX = ev.x
            // a second tap close to the first one is a double tap, not a UI toggle
            if (pendingToggle &&
                abs(ev.x - tapRawX) < dp(100) && abs(ev.y - tapRawY) < dp(100)
            ) {
                main.removeCallbacks(toggleRunnable)
                pendingToggle = false
            }
        }
        // pin, banner and brightness bar keep their own touches
        if (overlayGesture) {
            if (banner.visibility == View.VISIBLE) {
                when (ev.actionMasked) {
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> scheduleUiHide()
                    else -> main.removeCallbacks(hideUiRunnable)
                }
            }
            return super.dispatchTouchEvent(ev)
        }

        if (brightDrag) {
            if (!detReset) {
                val c = cancelCopy(ev)
                scaleDetector.onTouchEvent(c); tapDetector.onTouchEvent(c)
                c.recycle()
                detReset = true
            }
        } else {
            scaleDetector.onTouchEvent(ev)
            tapDetector.onTouchEvent(ev)
        }

        if (scaleDetector.isInProgress && !swallow) {
            swallow = true
            val c = cancelCopy(ev)
            super.dispatchTouchEvent(c)
            c.recycle()
        }
        if (swallow) return true

        // one finger, zoomed in: drag sideways to pan (up/down still scrolls the pages)
        if (zoom > 1f && !brightDrag && ev.pointerCount == 1) {
            if (ev.actionMasked == MotionEvent.ACTION_MOVE) {
                rv.translationX = clampTx(rv.translationX + (ev.x - lastPanX), zoom)
            }
            lastPanX = ev.x
        }
        return super.dispatchTouchEvent(ev)
    }

    private fun setupTouch() {
        val slop = ViewConfiguration.get(this).scaledTouchSlop
        val tapMs = ViewConfiguration.getLongPressTimeout()
        fun handle(e: MotionEvent) {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downTime = e.eventTime
                    moved = false; holdFired = false; brightDrag = false
                    ignoreTap = rv.scrollState != RecyclerView.SCROLL_STATE_IDLE
                    main.removeCallbacks(holdRunnable)
                    if (!ignoreTap && heights.isNotEmpty() &&
                        rawDownX < rv.width * holdZoneX && rawDownY < rv.height * holdZoneY
                    ) {
                        main.postDelayed(holdRunnable, holdMs)
                    }
                }
                MotionEvent.ACTION_MOVE -> {
                    if (brightDrag) {
                        // slide up = brighter, over the height of the bar
                        setBrightness(dragStartLevel + (rawDownY - curY) / dp(230).toFloat())
                    } else if (abs(curX - rawDownX) > slop || abs(curY - rawDownY) > slop) {
                        moved = true
                        main.removeCallbacks(holdRunnable)
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    main.removeCallbacks(holdRunnable)
                    if (brightDrag) {
                        brightDrag = false
                        scheduleHideBar()
                    } else if (e.actionMasked == MotionEvent.ACTION_UP &&
                        !moved && !holdFired && !ignoreTap && !doubleTapGesture &&
                        e.eventTime - downTime < tapMs
                    ) {
                        // wait a moment: a second tap would make this a double tap (zoom)
                        pendingToggle = true
                        tapRawX = rawDownX; tapRawY = rawDownY
                        main.postDelayed(toggleRunnable, ViewConfiguration.getDoubleTapTimeout().toLong())
                    }
                }
            }
        }
        rv.addOnItemTouchListener(object : RecyclerView.SimpleOnItemTouchListener() {
            override fun onInterceptTouchEvent(rv: RecyclerView, e: MotionEvent): Boolean {
                handle(e)
                return brightDrag && e.actionMasked == MotionEvent.ACTION_MOVE
            }
            override fun onTouchEvent(rv: RecyclerView, e: MotionEvent) { handle(e) }
        })
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (menuOpen) closeMenu() else super.onBackPressed()
    }

    override fun onDestroy() {
        super.onDestroy()
        exec.shutdownNow()
        synchronized(lock) {
            try { renderer?.close(); pfd?.close() } catch (_: Exception) {}
        }
    }
}
