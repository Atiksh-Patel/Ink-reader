package com.manhwa.reader

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.util.LruCache
import android.view.Gravity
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
    private val maxPixels = 14_000_000L

    private lateinit var rv: RecyclerView
    private lateinit var lm: LinearLayoutManager
    private lateinit var scroller: ScrollerView
    private lateinit var banner: LinearLayout
    private lateinit var titleView: TextView
    private lateinit var status: TextView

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

    private val cache = object : LruCache<Int, Bitmap>(
        (Runtime.getRuntime().maxMemory() / 3).toInt()
    ) {
        override fun sizeOf(key: Int, value: Bitmap) = value.byteCount
    }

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
        WindowCompat.getInsetsController(window, window.decorView).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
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
        }
        root.addView(rv, FrameLayout.LayoutParams(-1, -1))

        status = TextView(this).apply {
            setTextColor(0xFF888888.toInt()); textSize = 15f; gravity = Gravity.CENTER
        }
        root.addView(status, FrameLayout.LayoutParams(-1, -1))

        // Pin + page label (right edge)
        scroller = ScrollerView(this).apply { visibility = View.GONE }
        root.addView(
            scroller,
            FrameLayout.LayoutParams(dp(120), -1, Gravity.END).apply {
                topMargin = dp(76); bottomMargin = dp(40)
            }
        )
        scroller.onDrag = { f ->
            val maxOff = max(1L, total - rv.height)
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
        }
        banner = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0xEE000000.toInt(), 0x00000000)
            )
            setPadding(dp(4), dp(32), dp(16), dp(24))
            isClickable = true
            visibility = View.GONE
            addView(back, LinearLayout.LayoutParams(dp(44), dp(44)))
            addView(titleView, LinearLayout.LayoutParams(0, -2, 1f))
        }
        root.addView(banner, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))

        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val top = max(
                insets.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.statusBars()).top,
                insets.getInsets(WindowInsetsCompat.Type.displayCutout()).top
            )
            banner.setPadding(dp(4), top + dp(8), dp(16), dp(24))
            insets
        }

        setContentView(root)

        setupTouch()
        handleIntent(intent)
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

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
                if (scroller.visibility == View.VISIBLE && !scroller.dragging) updateScroller()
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

    override fun onPause() { super.onPause(); savePosition() }
    override fun onStop() { super.onStop(); savePosition() }

    // ---------- Pin ----------

    /** "x/y" label. Blends from the top of the screen (start) to the bottom (end) so the last page shows at the end. */
    private fun pageLabelAt(off: Long): String {
        val n = heights.size
        if (n == 0) return ""
        val maxOff = max(1L, total - rv.height)
        val f = (off.toFloat() / maxOff).coerceIn(0f, 1f)
        val probe = off + (f * rv.height).toLong()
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
        val maxOff = max(1L, total - rv.height)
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

    private fun toggleUi() {
        if (banner.visibility == View.VISIBLE) {
            banner.visibility = View.GONE
            scroller.visibility = View.GONE
        } else {
            banner.visibility = View.VISIBLE
            scroller.visibility = View.VISIBLE
            updateScroller(snap = true)
        }
    }

    // ---------- Rendering / preloading ----------

    private fun prefetch() {
        val n = heights.size
        if (n == 0) return
        val first = max(0, lm.findFirstVisibleItemPosition())
        val last = max(first, lm.findLastVisibleItemPosition())
        wantFirst = max(0, first - behind)
        wantLast = min(n - 1, last + ahead)
        for (p in first..wantLast) request(p)
        for (p in first - 1 downTo wantFirst) request(p)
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

    // ---------- One-tap UI ----------

    private var downX = 0f
    private var downY = 0f
    private var downTime = 0L
    private var moved = false
    private var ignoreTap = false

    private fun setupTouch() {
        val slop = ViewConfiguration.get(this).scaledTouchSlop
        val tapMs = ViewConfiguration.getLongPressTimeout()
        fun handle(e: MotionEvent) {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.x; downY = e.y; downTime = e.eventTime
                    moved = false
                    ignoreTap = rv.scrollState != RecyclerView.SCROLL_STATE_IDLE
                }
                MotionEvent.ACTION_MOVE ->
                    if (abs(e.x - downX) > slop || abs(e.y - downY) > slop) moved = true
                MotionEvent.ACTION_UP ->
                    if (!moved && !ignoreTap && e.eventTime - downTime < tapMs) toggleUi()
            }
        }
        rv.addOnItemTouchListener(object : RecyclerView.SimpleOnItemTouchListener() {
            override fun onInterceptTouchEvent(rv: RecyclerView, e: MotionEvent): Boolean {
                handle(e); return false
            }
        })
    }

    override fun onDestroy() {
        super.onDestroy()
        exec.shutdownNow()
        synchronized(lock) {
            try { renderer?.close(); pfd?.close() } catch (_: Exception) {}
        }
    }
}
