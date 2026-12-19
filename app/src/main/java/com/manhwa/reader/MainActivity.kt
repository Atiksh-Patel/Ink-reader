package com.manhwa.reader

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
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
import android.view.HapticFeedbackConstants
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

/**
 * Sideways pin on a thin track, behaving like a spring-loaded lever:
 * springy follow, swing/wobble around the tip, pop on grab, haptic ticks.
 */
class ScrollerView(ctx: Context) : View(ctx) {
    private val d = resources.displayMetrics.density

    /** Where the finger / scroll position wants the pin (0..1). */
    var target = 0f
        private set
    var dragging = false
        private set
    var onDrag: ((Float) -> Unit)? = null

    // Animated state
    private var pos = 0f;   private var vel = 0f
    private var angle = 0f; private var angVel = 0f
    private var sc = 1f;    private var scVel = 0f

    private var running = false
    private var lastNs = 0L
    private var lastNotch = -1
    private var grabOff = 0f
    private var lastExclCy = -9999

    private val trackP = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x40FFFFFF; strokeWidth = 2 * d; strokeCap = Paint.Cap.ROUND
    }
    private val pinP = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFE5484D.toInt() }
    private val holeP = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF1A1A1A.toInt() }
    private val haloP = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; alpha = 0 }

    private val r = 13 * d
    private val tipX = 4 * d
    private val cx = tipX + 2 * r
    private val pad = 10 * d
    private val path = Path()
    private val oval = RectF()

    private val tick = Runnable { step() }

    private fun travel() = max(1f, height - 2 * pad - 2 * r)
    private fun centerY(p: Float) = pad + r + p * travel()
    private fun scTarget() = if (dragging) 1.3f else 1f

    fun setFrac(f: Float, snap: Boolean = false) {
        target = f.coerceIn(0f, 1f)
        if (snap) {
            pos = target; vel = 0f; angle = 0f; angVel = 0f
            sc = scTarget(); scVel = 0f
            invalidate()
        }
        kick()
    }

    private fun kick() {
        if (!running) {
            running = true
            lastNs = System.nanoTime()
            postOnAnimation(tick)
        }
    }

    private fun step() {
        val now = System.nanoTime()
        var rem = ((now - lastNs) / 1e9f).coerceIn(0f, 0.05f)
        lastNs = now
        while (rem > 0f) {
            val h = min(rem, 0.004f)
            rem -= h
            integrate(h)
        }
        invalidate()
        refreshExclusion()
        val settled = abs(target - pos) < 0.0002f && abs(vel) < 0.01f &&
                abs(angle) < 0.1f && abs(angVel) < 1f &&
                abs(sc - scTarget()) < 0.002f && abs(scVel) < 0.02f
        if (settled && !dragging) {
            pos = target; vel = 0f; angle = 0f; angVel = 0f; sc = scTarget(); scVel = 0f
            running = false
            invalidate()
        } else {
            postOnAnimation(tick)
        }
    }

    private fun integrate(h: Float) {
        // Position: slightly bouncy spring toward target
        val a = 350f * (target - pos) - 2f * 0.55f * sqrt(350f) * vel
        vel += a * h; pos += vel * h
        // Swing: lags behind motion, then wobbles back
        val angT = (-vel * 14f).coerceIn(-30f, 30f)
        val aa = 260f * (angT - angle) - 2f * 0.3f * sqrt(260f) * angVel
        angVel += aa * h; angle += angVel * h
        // Pop when grabbed
        val sa = 500f * (scTarget() - sc) - 2f * 0.4f * sqrt(500f) * scVel
        scVel += sa * h; sc += scVel * h
    }

    override fun onDraw(c: Canvas) {
        c.drawLine(tipX, pad, tipX, height - pad, trackP)
        val cy = centerY(pos)

        c.save()
        c.rotate(angle, tipX, cy)
        c.scale(sc, sc, cx, cy)

        val glow = ((sc - 1f) / 0.3f * 70f).toInt().coerceIn(0, 90)
        if (glow > 0) {
            haloP.alpha = glow
            c.drawCircle(cx, cy, r * 1.4f, haloP)
        }

        val px = cx - r * 0.5f
        val py = cy + r * 0.8660254f
        path.reset()
        path.moveTo(tipX, cy)
        path.lineTo(px, py)
        oval.set(cx - r, cy - r, cx + r, cy + r)
        path.arcTo(oval, 120f, -240f, false)
        path.close()
        c.drawPath(path, pinP)
        c.drawCircle(cx, cy, r * 0.38f, holeP)
        c.restore()
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent.requestDisallowInterceptTouchEvent(true)
                dragging = true
                val cy = centerY(target)
                grabOff = if (abs(e.y - cy) < r * 2f) e.y - cy else 0f
                lastNotch = (target * NOTCHES).toInt()
                kick()
                update(e.y)
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            }
            MotionEvent.ACTION_MOVE -> update(e.y)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                dragging = false
                kick()
            }
        }
        return true
    }

    private fun update(y: Float) {
        target = ((y - grabOff - pad - r) / travel()).coerceIn(0f, 1f)
        val notch = (target * NOTCHES).toInt()
        if (notch != lastNotch) {
            lastNotch = notch
            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        }
        kick()
        onDrag?.invoke(target)
    }

    private fun refreshExclusion() {
        if (Build.VERSION.SDK_INT >= 29 && height > 0) {
            val cy = centerY(pos).toInt()
            if (abs(cy - lastExclCy) < 2 * d) return
            lastExclCy = cy
            val h = (95 * d).toInt()
            setSystemGestureExclusionRects(
                listOf(Rect(0, max(0, cy - h), width, min(height, cy + h)))
            )
        }
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        lastExclCy = -9999
        refreshExclusion()
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        removeCallbacks(tick)
        running = false
    }

    companion object { private const val NOTCHES = 40 }
}

/** Minimal back chevron. */
class BackView(ctx: Context) : View(ctx) {
    private val d = resources.displayMetrics.density
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; style = Paint.Style.STROKE
        strokeWidth = 2.2f * d; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
    }
    private val path = Path()

    override fun onDraw(c: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        path.reset()
        path.moveTo(w * 0.58f, h * 0.30f)
        path.lineTo(w * 0.40f, h * 0.50f)
        path.lineTo(w * 0.58f, h * 0.70f)
        c.drawPath(path, p)
    }
}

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

        // Lever pin (right edge)
        scroller = ScrollerView(this).apply { visibility = View.GONE }
        root.addView(
            scroller,
            FrameLayout.LayoutParams(dp(64), -1, Gravity.END).apply {
                topMargin = dp(100); bottomMargin = dp(48)
            }
        )
        scroller.onDrag = { f ->
            val maxOff = max(1L, total - rv.height)
            scrollToOffset((f * maxOff).toLong())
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

    // ---------- Lever pin ----------

    private fun updateScroller(snap: Boolean = false) {
        if (heights.isEmpty()) return
        val first = lm.findFirstVisibleItemPosition()
        if (first < 0) return
        val top = lm.findViewByPosition(first)?.top ?: 0
        val cur = prefix[first] - top
        val maxOff = max(1L, total - rv.height)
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
            banner.visibility = View.Gpackage com.manhwa.reader

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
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
import android.view.HapticFeedbackConstants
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

/**
 * Sideways pin on a thin track, behaving like a spring-loaded lever:
 * springy follow, swing/wobble around the tip, pop on grab, haptic ticks.
 */
class ScrollerView(ctx: Context) : View(ctx) {
    private val d = resources.displayMetrics.density

    /** Where the finger / scroll position wants the pin (0..1). */
    var target = 0f
        private set
    var dragging = false
        private set
    var onDrag: ((Float) -> Unit)? = null

    // Animated state
    private var pos = 0f;   private var vel = 0f
    private var angle = 0f; private var angVel = 0f
    private var sc = 1f;    private var scVel = 0f

    private var running = false
    private var lastNs = 0L
    private var lastNotch = -1
    private var grabOff = 0f
    private var lastExclCy = -9999

    private val trackP = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x40FFFFFF; strokeWidth = 2 * d; strokeCap = Paint.Cap.ROUND
    }
    private val pinP = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFE5484D.toInt() }
    private val holeP = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF1A1A1A.toInt() }
    private val haloP = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; alpha = 0 }

    private val r = 13 * d
    private val tipX = 4 * d
    private val cx = tipX + 2 * r
    private val pad = 10 * d
    private val path = Path()
    private val oval = RectF()

    private val tick = Runnable { step() }

    private fun travel() = max(1f, height - 2 * pad - 2 * r)
    private fun centerY(p: Float) = pad + r + p * travel()
    private fun scTarget() = if (dragging) 1.3f else 1f

    fun setFrac(f: Float, snap: Boolean = false) {
        target = f.coerceIn(0f, 1f)
        if (snap) {
            pos = target; vel = 0f; angle = 0f; angVel = 0f
            sc = scTarget(); scVel = 0f
            invalidate()
        }
        kick()
    }

    private fun kick() {
        if (!running) {
            running = true
            lastNs = System.nanoTime()
            postOnAnimation(tick)
        }
    }

    private fun step() {
        val now = System.nanoTime()
        var rem = ((now - lastNs) / 1e9f).coerceIn(0f, 0.05f)
        lastNs = now
        while (rem > 0f) {
            val h = min(rem, 0.004f)
            rem -= h
            integrate(h)
        }
        invalidate()
        refreshExclusion()
        val settled = abs(target - pos) < 0.0002f && abs(vel) < 0.01f &&
                abs(angle) < 0.1f && abs(angVel) < 1f &&
                abs(sc - scTarget()) < 0.002f && abs(scVel) < 0.02f
        if (settled && !dragging) {
            pos = target; vel = 0f; angle = 0f; angVel = 0f; sc = scTarget(); scVel = 0f
            running = false
            invalidate()
        } else {
            postOnAnimation(tick)
        }
    }

    private fun integrate(h: Float) {
        // Position: slightly bouncy spring toward target
        val a = 350f * (target - pos) - 2f * 0.55f * sqrt(350f) * vel
        vel += a * h; pos += vel * h
        // Swing: lags behind motion, then wobbles back
        val angT = (-vel * 14f).coerceIn(-30f, 30f)
        val aa = 260f * (angT - angle) - 2f * 0.3f * sqrt(260f) * angVel
        angVel += aa * h; angle += angVel * h
        // Pop when grabbed
        val sa = 500f * (scTarget() - sc) - 2f * 0.4f * sqrt(500f) * scVel
        scVel += sa * h; sc += scVel * h
    }

    override fun onDraw(c: Canvas) {
        c.drawLine(tipX, pad, tipX, height - pad, trackP)
        val cy = centerY(pos)

        c.save()
        c.rotate(angle, tipX, cy)
        c.scale(sc, sc, cx, cy)

        val glow = ((sc - 1f) / 0.3f * 70f).toInt().coerceIn(0, 90)
        if (glow > 0) {
            haloP.alpha = glow
            c.drawCircle(cx, cy, r * 1.4f, haloP)
        }

        val px = cx - r * 0.5f
        val py = cy + r * 0.8660254f
        path.reset()
        path.moveTo(tipX, cy)
        path.lineTo(px, py)
        oval.set(cx - r, cy - r, cx + r, cy + r)
        path.arcTo(oval, 120f, -240f, false)
        path.close()
        c.drawPath(path, pinP)
        c.drawCircle(cx, cy, r * 0.38f, holeP)
        c.restore()
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent.requestDisallowInterceptTouchEvent(true)
                dragging = true
                val cy = centerY(target)
                grabOff = if (abs(e.y - cy) < r * 2f) e.y - cy else 0f
                lastNotch = (target * NOTCHES).toInt()
                kick()
                update(e.y)
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            }
            MotionEvent.ACTION_MOVE -> update(e.y)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                dragging = false
                kick()
            }
        }
        return true
    }

    private fun update(y: Float) {
        target = ((y - grabOff - pad - r) / travel()).coerceIn(0f, 1f)
        val notch = (target * NOTCHES).toInt()
        if (notch != lastNotch) {
            lastNotch = notch
            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        }
        kick()
        onDrag?.invoke(target)
    }

    private fun refreshExclusion() {
        if (Build.VERSION.SDK_INT >= 29 && height > 0) {
            val cy = centerY(pos).toInt()
            if (abs(cy - lastExclCy) < 2 * d) return
            lastExclCy = cy
            val h = (95 * d).toInt()
            setSystemGestureExclusionRects(
                listOf(Rect(0, max(0, cy - h), width, min(height, cy + h)))
            )
        }
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        lastExclCy = -9999
        refreshExclusion()
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        removeCallbacks(tick)
        running = false
    }

    companion object { private const val NOTCHES = 40 }
}

/** Minimal back chevron. */
class BackView(ctx: Context) : View(ctx) {
    private val d = resources.displayMetrics.density
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; style = Paint.Style.STROKE
        strokeWidth = 2.2f * d; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
    }
    private val path = Path()

    override fun onDraw(c: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        path.reset()
        path.moveTo(w * 0.58f, h * 0.30f)
        path.lineTo(w * 0.40f, h * 0.50f)
        path.lineTo(w * 0.58f, h * 0.70f)
        c.drawPath(path, p)
    }
}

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

        // Lever pin (right edge)
        scroller = ScrollerView(this).apply { visibility = View.GONE }
        root.addView(
            scroller,
            FrameLayout.LayoutParams(dp(64), -1, Gravity.END).apply {
                topMargin = dp(100); bottomMargin = dp(48)
            }
        )
        scroller.onDrag = { f ->
            val maxOff = max(1L, total - rv.height)
            scrollToOffset((f * maxOff).toLong())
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

    // ---------- Lever pin ----------

    private fun updateScroller(snap: Boolean = false) {
        if (heights.isEmpty()) return
        val first = lm.findFirstVisibleItemPosition()
        if (first < 0) return
        val top = lm.findViewByPosition(first)?.top ?: 0
        val cur = prefix[first] - top
        val maxOff = max(1L, total - rv.height)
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
            banner.visibility = View.G
