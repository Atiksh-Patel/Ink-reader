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
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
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

    // Pages kept ready: a few behind, several ahead
    private val behind = 2
    private val ahead = 6
    private val holdMs = 1000L
    private val maxPixels = 14_000_000L

    private lateinit var rv: RecyclerView
    private lateinit var lm: LinearLayoutManager
    private lateinit var bar: LinearLayout
    private lateinit var label: TextView
    private lateinit var seek: SeekBar
    private lateinit var status: TextView

    private var renderer: PdfRenderer? = null
    private var pfd: ParcelFileDescriptor? = null
    private val lock = Any() // PdfRenderer is not thread-safe
    private val exec = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    private var heights = IntArray(0)
    private var screenW = 0
    private val inFlight = HashSet<Int>()
    @Volatile private var wantFirst = 0
    @Volatile private var wantLast = 0

    private val cache = object : LruCache<Int, Bitmap>(
        (Runtime.getRuntime().maxMemory() / 3).toInt()
    ) {
        override fun sizeOf(key: Int, value: Bitmap) = value.byteCount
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

        // Overlay: shown only after holding the screen
        label = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 16f; gravity = Gravity.CENTER
        }
        seek = SeekBar(this)
        bar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(40), dp(20), dp(40))
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0x00000000, 0xEE000000.toInt())
            )
            isClickable = true
            visibility = View.GONE
            addView(label, LinearLayout.LayoutParams(-1, -2))
            addView(seek, LinearLayout.LayoutParams(-1, -2))
        }
        root.addView(bar, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        setContentView(root)

        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) {
                if (fromUser) {
                    lm.scrollToPositionWithOffset(p, 0)
                    label.text = "${p + 1} / ${heights.size}"
                    prefetch()
                }
            }
            override fun onStartTrackingTouch(s: SeekBar) {}
            override fun onStopTrackingTouch(s: SeekBar) {}
        })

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
            // Non-seekable source: copy to cache and retry
            val file = File(cacheDir, "current.pdf")
            contentResolver.openInputStream(uri)!!.use { input ->
                file.outputStream().use { input.copyTo(it) }
            }
            val f = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            return PdfRenderer(f) to f
        }
    }

    private fun load(uri: Uri) {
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
                main.post { status.text = "Couldn't open this PDF" }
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
        wantFirst = 0; wantLast = min(h.size - 1, ahead)
        seek.max = max(0, h.size - 1)
        status.visibility = View.GONE
        rv.adapter = PageAdapter()
        rv.clearOnScrollListeners()
        rv.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                prefetch()
                if (bar.visibility == View.VISIBLE) updateIndicator()
            }
            override fun onScrollStateChanged(rv: RecyclerView, state: Int) {
                if (state == RecyclerView.SCROLL_STATE_DRAGGING) main.removeCallbacks(holdRunnable)
            }
        })
        rv.post { prefetch() }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    // ---------- Rendering / preloading ----------

    private fun prefetch() {
        val n = heights.size
        if (n == 0) return
        val first = max(0, lm.findFirstVisibleItemPosition())
        val last = max(first, lm.findLastVisibleItemPosition())
        wantFirst = max(0, first - behind)
        wantLast = min(n - 1, last + ahead)
        for (p in first..wantLast) request(p)        // visible + upcoming first
        for (p in first - 1 downTo wantFirst) request(p) // then pages behind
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
                scaleType = ImageView.ScaleType.FIT_XY // bitmap already matches page ratio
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

    // ---------- Hold-to-show overlay ----------

    private var downX = 0f
    private var downY = 0f
    private var moved = false
    private var holdFired = false
    private val holdRunnable = Runnable {
        holdFired = true
        updateIndicator()
        bar.visibility = View.VISIBLE
        rv.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
    }

    private fun setupTouch() {
        val slop = ViewConfiguration.get(this).scaledTouchSlop
        fun handle(e: MotionEvent) {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.x; downY = e.y; moved = false; holdFired = false
                    main.postDelayed(holdRunnable, holdMs)
                }
                MotionEvent.ACTION_MOVE -> if (abs(e.x - downX) > slop || abs(e.y - downY) > slop) {
                    moved = true; main.removeCallbacks(holdRunnable)
                }
                MotionEvent.ACTION_UP -> {
                    main.removeCallbacks(holdRunnable)
                    if (!moved && !holdFired && bar.visibility == View.VISIBLE) bar.visibility = View.GONE
                }
                MotionEvent.ACTION_CANCEL -> main.removeCallbacks(holdRunnable)
            }
        }
        rv.addOnItemTouchListener(object : RecyclerView.SimpleOnItemTouchListener() {
            override fun onInterceptTouchEvent(rv: RecyclerView, e: MotionEvent): Boolean {
                handle(e); return false
            }
            override fun onTouchEvent(rv: RecyclerView, e: MotionEvent) { handle(e) }
        })
    }

    private fun updateIndicator() {
        val p = max(0, lm.findFirstVisibleItemPosition())
        label.text = "${p + 1} / ${heights.size}"
        seek.progress = p
    }

    override fun onDestroy() {
        super.onDestroy()
        exec.shutdownNow()
        synchronized(lock) {
            try { renderer?.close(); pfd?.close() } catch (_: Exception) {}
        }
    }
}
