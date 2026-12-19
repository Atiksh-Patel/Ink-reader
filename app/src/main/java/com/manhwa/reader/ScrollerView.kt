package com.manhwa.reader

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Pin on a thin track at the right edge. The round head is on the left and
 * the point touches the track on the right. A small "x/y" label floats above
 * the head. Behaves like a spring-loaded lever.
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

    private val trackP = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x40FFFFFF; strokeWidth = 2 * d; strokeCap = Paint.Cap.ROUND
    }
    private val pinP = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFD7192A.toInt() }
    private val holeP = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF1A1A1A.toInt() }
    private val haloP = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; alpha = 0 }
    private val pillP = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xE61A1A1A.toInt() }
    private val textP = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; textSize = 11f * d; textAlign = Paint.Align.CENTER
    }

    private val r = 13 * d
    private val padTop = 42 * d
    private val padBottom = 10 * d
    private val trackInset = 6 * d
    private val touchZone = 52 * d
    private val path = Path()
    private val oval = RectF()
    private val pill = RectF()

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
        val cx = tx - 2 * r                  // head centre (left of the tip)
        c.drawLine(tx, padTop, tx, height - padBottom, trackP)
        val cy = centerY(pos)

        c.save()
        c.rotate(angle, tx, cy)
        c.scale(sc, sc, cx, cy)

        val glow = ((sc - 1f) / 0.3f * 70f).toInt().coerceIn(0, 90)
        if (glow > 0) {
            haloP.alpha = glow
            c.drawCircle(cx, cy, r * 1.4f, haloP)
        }

        // Tip on the right, round head on the left
        path.reset()
        path.moveTo(tx, cy)
        path.lineTo(cx + r * 0.5f, cy + r * 0.8660254f)
        oval.set(cx - r, cy - r, cx + r, cy + r)
        path.arcTo(oval, 60f, 240f, false)
        path.close()
        c.drawPath(path, pinP)
        c.drawCircle(cx, cy, r * 0.38f, holeP)
        c.restore()

        // Page label above the head
        if (label.isNotEmpty()) {
            val pw = textP.measureText(label) + 16 * d
            val ph = 22 * d
            val bottom = cy - r * sc - 6 * d
            val top = bottom - ph
            val maxL = max(2 * d, width - 2 * d - pw)
            val left = min(max(cx - pw / 2, 2 * d), maxL)
            pill.set(left, top, left + pw, bottom)
            c.drawRoundRect(pill, ph / 2, ph / 2, pillP)
            val fm = textP.fontMetrics
            c.drawText(label, pill.centerX(), pill.centerY() - (fm.ascent + fm.descent) / 2, textP)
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
