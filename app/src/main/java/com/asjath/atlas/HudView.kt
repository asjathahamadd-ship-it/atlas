package com.asjath.atlas

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.SweepGradient
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.min
import kotlin.math.sin

/**
 * Clean ring gauge: battery (outer), storage, memory + big centre readout.
 * Battery-friendly: it is completely static while idle; it only animates
 * while listening / working / speaking.
 */
class HudView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    enum class Mode { IDLE, LISTENING, WORKING, SPEAKING, STANDBY }

    var battery = 0f; set(v) { field = v.coerceIn(0f, 1f); invalidate() }
    var storage = 0f; set(v) { field = v.coerceIn(0f, 1f); invalidate() }
    var ram = 0f; set(v) { field = v.coerceIn(0f, 1f); invalidate() }
    var charging = false; set(v) { field = v; invalidate() }

    var mode = Mode.IDLE
        set(v) {
            field = v
            val animate = v == Mode.LISTENING || v == Mode.WORKING || v == Mode.SPEAKING
            if (animate && isAttachedToWindow) { if (!animator.isStarted) animator.start() }
            else animator.cancel()
            invalidate()
        }

    private var phase = 0f

    private val cBattery = Color.parseColor("#22D3EE")
    private val cBattery2 = Color.parseColor("#3B82F6")
    private val cStorage = Color.parseColor("#F59E0B")
    private val cStorage2 = Color.parseColor("#F97316")
    private val cRam = Color.parseColor("#A78BFA")
    private val cRam2 = Color.parseColor("#EC4899")
    private val cLow = Color.parseColor("#F43F5E")

    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; color = Color.parseColor("#14FFFFFF")
    }
    private val arc = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val spinner = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val core = Paint(Paint.ANTI_ALIAS_FLAG)
    private val big = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
    }
    private val small = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#94A3B8"); textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL); letterSpacing = 0.15f
    }
    private val rect = RectF()

    private val animator = ValueAnimator.ofFloat(0f, 360f).apply {
        duration = 1400; repeatCount = ValueAnimator.INFINITE; interpolator = LinearInterpolator()
        addUpdateListener { phase = it.animatedValue as Float; invalidate() }
    }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); mode = mode }
    override fun onDetachedFromWindow() { animator.cancel(); super.onDetachedFromWindow() }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        if (!isVisible) animator.cancel() else mode = mode
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val r = min(width, height) / 2f - 4f
        if (r <= 10f) return
        val sw = r * 0.075f

        val dim = mode == Mode.STANDBY
        ring(canvas, cx, cy, r - sw, sw, battery, if (battery < 0.2f) cLow else cBattery, if (battery < 0.2f) cLow else cBattery2, dim)
        ring(canvas, cx, cy, r - sw * 2.6f, sw, storage, cStorage, cStorage2, dim)
        ring(canvas, cx, cy, r - sw * 4.2f, sw, ram, cRam, cRam2, dim)

        // Activity indicator: soft glow + rotating sweep arc (only when active)
        if (mode == Mode.LISTENING || mode == Mode.WORKING || mode == Mode.SPEAKING) {
            val accent = when (mode) {
                Mode.LISTENING -> cLow; Mode.WORKING -> cStorage; else -> cBattery
            }
            val p = (sin(Math.toRadians(phase.toDouble() * 2)).toFloat() + 1f) / 2f
            val gr = r * (0.42f + 0.05f * p)
            core.shader = RadialGradient(cx, cy, gr,
                intArrayOf(Color.argb(90, Color.red(accent), Color.green(accent), Color.blue(accent)), Color.TRANSPARENT),
                null, Shader.TileMode.CLAMP)
            canvas.drawCircle(cx, cy, gr, core)
            val sr = r - sw * 5.8f
            rect.set(cx - sr, cy - sr, cx + sr, cy + sr)
            spinner.strokeWidth = sw * 0.5f
            spinner.color = accent
            canvas.drawArc(rect, phase - 90f, 70f, false, spinner)
        }

        // Centre readout
        val label: String
        val value: String
        when (mode) {
            Mode.LISTENING -> { value = "●"; label = "LISTENING" }
            Mode.WORKING -> { value = "···"; label = "WORKING" }
            Mode.SPEAKING -> { value = "${(battery * 100).toInt()}%"; label = "SPEAKING" }
            Mode.STANDBY -> { value = "${(battery * 100).toInt()}%"; label = "STANDBY" }
            Mode.IDLE -> { value = "${(battery * 100).toInt()}%"; label = if (charging) "CHARGING" else "BATTERY" }
        }
        big.textSize = r * 0.30f
        big.alpha = if (dim) 140 else 255
        canvas.drawText(value, cx, cy + big.textSize * 0.30f, big)
        small.textSize = r * 0.085f
        canvas.drawText(label, cx, cy + big.textSize * 0.30f + small.textSize * 1.9f, small)
    }

    private fun ring(c: Canvas, cx: Float, cy: Float, rr: Float, sw: Float, v: Float, a: Int, b: Int, dim: Boolean) {
        rect.set(cx - rr, cy - rr, cx + rr, cy + rr)
        track.strokeWidth = sw
        c.drawArc(rect, 0f, 360f, false, track)
        val sweep = 360f * v
        if (sweep < 1f) return
        arc.strokeWidth = sw
        val g = SweepGradient(cx, cy, intArrayOf(a, b, a), floatArrayOf(0f, 0.5f, 1f))
        val m = android.graphics.Matrix(); m.setRotate(-90f, cx, cy); g.setLocalMatrix(m)
        arc.shader = g
        arc.alpha = if (dim) 110 else 255
        c.drawArc(rect, -90f, sweep.coerceAtMost(359.5f), false, arc)
    }
}
