package com.manhwa.reader

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Build
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.widget.LinearLayout
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Liquid-glass pin on a glass groove at the right edge. Round head on the left,
 * point touching the track on the right, "x/y" glass capsule floating above.
 * Behaves like a spring-loaded lever.
 */
class ScrollerView(ctx: Context) : View(ctx) {
    private val d = resources.displayMetrics.density

    var target = 0f
        private set
    var dragging = false
        private set
    var onDrag: ((Float) -> Unit)? = null
    var label: String = ""
        set(v) {
            if (field != v) {
                field = v
                invalidate()
            }
        }

    private var pos = 0f
    private var vel = 0f
    private var angle = 0f
    private var angVel = 0f
    private var sc = 1f
    private var scVel = 0f

    private var running = false
    private var lastNs = 0L
    private var lastNotch = -1
    private var grabOff = 0f
    private var lastExclCy = -9999

    // ---- geometry ----
    private val r = 13 * d
    private val padTop = 56 * d
    private val padBottom = 10 * d
    private val trackInset = 6 * d
    private val touchZone = 52 * d
    private val pillH = 30 * d
    private val pillGap = 14 * d

    private val path = Path()
    private val oval = RectF()
    private val pill = RectF()
    private val groove = RectF()
    private val spec = RectF()

    // ---- glass paints (all gradients are local & vertical, built once) ----
    private val grooveFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x26FFFFFF }
    private val grooveRim = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x55FFFFFF; style = Paint.Style.STROKE; strokeWidth = 0.8f * d
    }

    private val shadowP = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x45000000 }
    private val pinTint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        shader = LinearGradient(
            0f, -r, 0f, r,
            0xB8FF6F7C.toInt(), 0x96C4182A.toInt(), Shader.TileMode.CLAMP
        )
    }
    private val pinSheen = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        shader = LinearGradient(
            0f, -r, 0f, 0.2f * r,
            0x88FFFFFF.toInt(), 0x00FFFFFF, Shader.TileMode.CLAMP
        )
    }
    private val pinRim = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 1.3f * d
        shader = LinearGradient(
            0f, -r, 0f, r,
            0xF0FFFFFF.toInt(), 0x33FFFFFF, Shader.TileMode.CLAMP
        )
    }
    private val specP = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xB4FFFFFF.toInt() }
    private val lensFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x55FFFFFF }
    private val lensRim = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xA0FFFFFF.toInt(); style = Paint.Style.STROKE; strokeWidth = 0.9f * d
    }
    private val haloP = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; alpha = 0 }

    // Clear glass capsule: faint tint, top sheen, gloss line, bright rim
    private val pillShadowP = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x30000000 }
    private val pillBase = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x2E101018 }
    private val pillSheen = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        shader = LinearGradient(
            0f, 0f, 0f, pillH,
            0x70FFFFFF, 0x0CFFFFFF, Shader.TileMode.CLAMP
        )
    }
    private val pillGloss = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x80FFFFFF.toInt() }
    private val pillRim = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 1.2f * d
        shader = LinearGradient(
            0f, 0f, 0f, pillH,
            intArrayOf(0xE8FFFFFF.toInt(), 0x22FFFFFF, 0x70FFFFFF),
            floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP
        )
    }
    private val glossRect = RectF()
    private val textP = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; textSize = 14f * d; textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        setShadowLayer(3f * d, 0f, 1f * d, 0xB0000000.toInt())
    }

    private val tick = Runnable { step() }

    private fun travel() = max(1f, height - padTop - padBottom - 2 * r)
    private fun centerY(p: Float) = padTop + r + p * travel()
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
        val a = 350f * (target - pos) - 2f * 0.55f * sqrt(350f) * vel
        vel += a * h; pos += vel * h
        val angT = (vel * 14f).coerceIn(-30f, 30f)
        val aa = 260f * (angT - angle) - 2f * 0.3f * sqrt(260f) * angVel
        angVel += aa * h; angle += angVel * h
        val sa = 500f * (scTarget() - sc) - 2f * 0.4f * sqrt(500f) * scVel
        scVel += sa * h; sc += scVel * h
    }

    override fun onDraw(c: Canvas) {
        val tx = width - trackInset          // track + pin tip
        val cx = tx - 2 * r                  // head centre
        val cy = centerY(pos)

        // Glass groove
        groove.set(tx - 2.5f * d, padTop, tx + 2.5f * d, height - padBottom)
        c.drawRoundRect(groove, 2.5f * d, 2.5f * d, grooveFill)
        c.drawRoundRect(groove, 2.5f * d, 2.5f * d, grooveRim)

        // ---- Pin (local coords: head centre = 0,0 ; tip = 2r,0) ----
        c.save()
        c.translate(cx, cy)
        c.rotate(angle, 2 * r, 0f)
        c.scale(sc, sc, 0f, 0f)

        val glow = ((sc - 1f) / 0.3f * 70f).toInt().coerceIn(0, 90)
        if (glow > 0) {
            haloP.alpha = glow
            c.drawCircle(0f, 0f, r * 1.45f, haloP)
        }

        path.reset()
        path.moveTo(2 * r, 0f)
        path.lineTo(0.5f * r, 0.8660254f * r)
        oval.set(-r, -r, r, r)
        path.arcTo(oval, 60f, 240f, false)
        path.close()

        c.save()
        c.translate(0f, 2.2f * d)            // soft drop shadow
        c.drawPath(path, shadowP)
        c.restore()

        c.drawPath(path, pinTint)            // tinted glass body
        c.drawPath(path, pinSheen)           // top sheen
        c.drawPath(path, pinRim)             // bright rim
        spec.set(-0.72f * r, -0.80f * r, -0.08f * r, -0.36f * r)
        c.drawOval(spec, specP)              // specular glint
        c.drawCircle(0f, 0f, r * 0.36f, lensFill)   // glass lens in the middle
        c.drawCircle(0f, 0f, r * 0.36f, lensRim)
        c.restore()

        // ---- Page capsule ----
        if (label.isNotEmpty()) {
            val pw = textP.measureText(label) + 26 * d
            val bottom = cy - r * sc - pillGap
            val top = bottom - pillH
            val maxL = max(2 * d, width - 2 * d - pw)
            val left = min(max(cx - pw / 2, 2 * d), maxL)
            val rad = pillH / 2

            c.save()
            c.translate(left, top)
            pill.set(0f, 0f, pw, pillH)
            // soft shadow
            c.save()
            c.translate(0f, 2.5f * d)
            c.drawRoundRect(pill, rad, rad, pillShadowP)
            c.restore()
            c.drawRoundRect(pill, rad, rad, pillBase)
            c.drawRoundRect(pill, rad, rad, pillSheen)
            glossRect.set(rad * 0.8f, 3f * d, pw - rad * 0.8f, 5.5f * d)
            c.drawRoundRect(glossRect, 1.5f * d, 1.5f * d, pillGloss)
            pill.inset(0.6f * d, 0.6f * d)
            c.drawRoundRect(pill, rad, rad, pillRim)
            val fm = textP.fontMetrics
            c.drawText(label, pw / 2, pillH / 2 - (fm.ascent + fm.descent) / 2, textP)
            c.restore()
        }
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                // Only the right-hand strip belongs to the pin; the rest scrolls the pages
                if (e.x < width - touchZone) return false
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
        target = ((y - grabOff - padTop - r) / travel()).coerceIn(0f, 1f)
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
                listOf(Rect((width - touchZone).toInt(), max(0, cy - h), width, min(height, cy + h)))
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


/**
 * Volume-style glass bar for screen brightness. Fills from the bottom.
 * Can also be dragged directly when visible.
 */
class BrightnessBar(ctx: Context) : View(ctx) {
    private val d = resources.displayMetrics.density

    var level = 0.5f
        set(v) {
            field = v.coerceIn(0f, 1f)
            invalidate()
        }
    var onLevel: ((Float) -> Unit)? = null
    var onTouchStart: (() -> Unit)? = null
    var onTouchEnd: (() -> Unit)? = null

    private val body = RectF()
    private val clip = Path()
    private val inset = 3f * d

    private val shadowP = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x38000000 }
    private val baseP = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x34101018 }
    private val fillP = Paint(Paint.ANTI_ALIAS_FLAG)
    private val sheenP = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rimP = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 1.3f * d
    }
    private val edgeP = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xC0FFFFFF.toInt(); strokeWidth = 1.6f * d; strokeCap = Paint.Cap.ROUND
    }
    private val glossP = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x70FFFFFF }
    private val iconP = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; strokeWidth = 1.7f * d; strokeCap = Paint.Cap.ROUND
        style = Paint.Style.FILL_AND_STROKE
    }
    private val iconHalo = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x66000000; strokeWidth = 3.8f * d; strokeCap = Paint.Cap.ROUND
        style = Paint.Style.FILL_AND_STROKE
    }
    private val gloss = RectF()

    private var startY = 0f
    private var startLevel = 0f

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        super.onSizeChanged(w, h, ow, oh)
        fillP.shader = LinearGradient(
            0f, 0f, 0f, h.toFloat(),
            0xD8FFFFFF.toInt(), 0x90FFFFFF.toInt(), Shader.TileMode.CLAMP
        )
        sheenP.shader = LinearGradient(
            0f, 0f, 0f, h.toFloat(),
            0x55FFFFFF, 0x08FFFFFF, Shader.TileMode.CLAMP
        )
        rimP.shader = LinearGradient(
            0f, 0f, 0f, h.toFloat(),
            intArrayOf(0xF0FFFFFF.toInt(), 0x28FFFFFF, 0x80FFFFFF.toInt()),
            floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP
        )
    }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        body.set(inset, inset, w - inset, h - 2 * inset)
        val rad = body.width() / 2

        // soft drop shadow
        c.save()
        c.translate(0f, 2.5f * d)
        c.drawRoundRect(body, rad, rad, shadowP)
        c.restore()

        // glass body
        c.drawRoundRect(body, rad, rad, baseP)

        c.save()
        clip.reset()
        clip.addRoundRect(body, rad, rad, Path.Direction.CW)
        c.clipPath(clip)

        // level fill
        val fillTop = body.bottom - level * body.height()
        c.drawRect(body.left, fillTop, body.right, body.bottom, fillP)
        if (level in 0.03f..0.97f) {
            c.drawLine(body.left + rad * 0.5f, fillTop, body.right - rad * 0.5f, fillTop, edgeP)
        }
        // overall sheen
        c.drawRect(body, sheenP)
        c.restore()

        // gloss line on the left side + rim
        gloss.set(body.left + 4f * d, body.top + rad, body.left + 6.5f * d, body.bottom - rad * 1.6f)
        c.drawRoundRect(gloss, 1.5f * d, 1.5f * d, glossP)
        c.drawRoundRect(body, rad, rad, rimP)

        // sun icon at the bottom
        drawSun(c, w / 2, body.bottom - 22f * d, iconHalo)
        drawSun(c, w / 2, body.bottom - 22f * d, iconP)
    }

    private fun drawSun(c: Canvas, cx: Float, cy: Float, p: Paint) {
        c.drawCircle(cx, cy, 4.2f * d, p)
        for (i in 0 until 8) {
            val a = Math.toRadians(i * 45.0)
            val ca = Math.cos(a).toFloat(); val sa = Math.sin(a).toFloat()
            c.drawLine(
                cx + ca * 7f * d, cy + sa * 7f * d,
                cx + ca * 9.5f * d, cy + sa * 9.5f * d, p
            )
        }
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent.requestDisallowInterceptTouchEvent(true)
                startY = e.y; startLevel = level
                onTouchStart?.invoke()
            }
            MotionEvent.ACTION_MOVE -> {
                level = startLevel + (startY - e.y) / max(1f, height - 3 * inset)
                onLevel?.invoke(level)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> onTouchEnd?.invoke()
        }
        return true
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        if (Build.VERSION.SDK_INT >= 29) {
            setSystemGestureExclusionRects(
                listOf(Rect(0, 0, r - l, min(b - t, (200 * d).toInt())))
            )
        }
    }
}


/** Three vertical dots (menu button). */
class DotsView(ctx: Context) : View(ctx) {
    private val d = resources.displayMetrics.density
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val halo = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x55000000 }

    override fun onDraw(c: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        for (i in -1..1) {
            val y = cy + i * 7f * d
            c.drawCircle(cx, y + 0.8f * d, 2.6f * d, halo)
            c.drawCircle(cx, y, 2.2f * d, p)
        }
    }
}

/** Glass card used for the three-dots menu. */
class GlassPanel(ctx: Context) : LinearLayout(ctx) {
    private val d = resources.displayMetrics.density
    private val rad = 20f * d
    private val shadowP = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x40000000 }
    private val baseP = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x99141620.toInt() }
    private val sheenP = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rimP = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 1.2f * d
    }
    private val rect = RectF()

    init { setWillNotDraw(false) }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        super.onSizeChanged(w, h, ow, oh)
        sheenP.shader = LinearGradient(
            0f, 0f, 0f, h.toFloat(), 0x55FFFFFF, 0x05FFFFFF, Shader.TileMode.CLAMP
        )
        rimP.shader = LinearGradient(
            0f, 0f, 0f, h.toFloat(),
            intArrayOf(0xE0FFFFFF.toInt(), 0x22FFFFFF, 0x60FFFFFF),
            floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP
        )
    }

    override fun onDraw(c: Canvas) {
        rect.set(2f * d, 2f * d, width - 2f * d, height - 4f * d)
        c.save()
        c.translate(0f, 3f * d)
        c.drawRoundRect(rect, rad, rad, shadowP)
        c.restore()
        c.drawRoundRect(rect, rad, rad, baseP)
        c.drawRoundRect(rect, rad, rad, sheenP)
        rect.inset(0.6f * d, 0.6f * d)
        c.drawRoundRect(rect, rad, rad, rimP)
    }
}

/** Glass toggle switch. Red glass when on, clear glass when off. */
class GlassSwitch(ctx: Context) : View(ctx) {
    private val d = resources.displayMetrics.density

    var checked = false
        private set
    var onChange: ((Boolean) -> Unit)? = null

    private var t = 0f
    private var anim: ValueAnimator? = null

    private val offP = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x38FFFFFF }
    private val onP = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xE0E5484D.toInt() }
    private val rimP = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 1.1f * d; color = 0x99FFFFFF.toInt()
    }
    private val thumbP = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFF6F6F8.toInt() }
    private val shadowP = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x4D000000 }
    private val glossP = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xCCFFFFFF.toInt() }
    private val rect = RectF()

    init {
        isClickable = true
        setOnClickListener { toggle() }
    }

    fun setState(v: Boolean, withAnim: Boolean) {
        checked = v
        anim?.cancel()
        val to = if (v) 1f else 0f
        if (!withAnim) {
            t = to
            invalidate()
            return
        }
        anim = ValueAnimator.ofFloat(t, to).apply {
            duration = 180
            addUpdateListener {
                t = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    fun toggle() {
        setState(!checked, true)
        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        onChange?.invoke(checked)
    }

    override fun onMeasure(w: Int, h: Int) {
        setMeasuredDimension((52 * d).toInt(), (30 * d).toInt())
    }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        rect.set(1f * d, 1f * d, w - 1f * d, h - 1f * d)
        val rad = rect.height() / 2
        c.drawRoundRect(rect, rad, rad, offP)
        onP.alpha = (t * 0xE0).toInt()
        c.drawRoundRect(rect, rad, rad, onP)
        c.drawRoundRect(rect, rad, rad, rimP)

        val r = 11f * d
        val cx = 4f * d + r + t * (w - 8f * d - 2 * r)
        val cy = h / 2
        c.drawCircle(cx, cy + 1.4f * d, r, shadowP)
        c.drawCircle(cx, cy, r, thumbP)
        c.drawCircle(cx - 2.5f * d, cy - 4f * d, 3f * d, glossP)
    }
}
