package com.asjath.atlas

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/** The "arc reactor" display: three live rings (power, storage, memory) and a pulsing core. */
class HudView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    enum class Mode { IDLE, LISTENING, WORKING, SPEAKING }

    var battery = 0f; set(v) { field = v.coerceIn(0f, 1f); invalidate() }
    var storage = 0f; set(v) { field = v.coerceIn(0f, 1f); invalidate() }
    var ram = 0f; set(v) { field = v.coerceIn(0f, 1f); invalidate() }
    var mode = Mode.IDLE; set(v) { field = v; invalidate() }

    private var spin = 0f
    private var pulse = 0f

    private val cyan = Color.parseColor("#00E5FF")
    private val amber = Color.parseColor("#FFB300")
    private val violet = Color.parseColor("#B388FF")
    private val red = Color.parseColor("#FF3D57")

    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; color = Color.parseColor("#14273A"); strokeCap = Paint.Cap.ROUND
    }
    private val arc = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND
    }
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val tick = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = cyan; strokeWidth = 2f }
    private val core = Paint(Paint.ANTI_ALIAS_FLAG)
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#DDF6FF"); textAlign = Paint.Align.CENTER
        typeface = android.graphics.Typeface.MONOSPACE; isFakeBoldText = true
    }
    private val rect = RectF()

    private val animator = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 4000; repeatCount = ValueAnimator.INFINITE; interpolator = LinearInterpolator()
        addUpdateListener {
            val speed = when (mode) { Mode.WORKING -> 3.5f; Mode.LISTENING -> 2f; else -> 0.6f }
            spin = (spin + speed) % 360f
            pulse = (pulse + if (mode == Mode.IDLE) 0.02f else 0.08f) % (2f * Math.PI.toFloat())
            invalidate()
        }
    }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); animator.start() }
    override fun onDetachedFromWindow() { animator.cancel(); super.onDetachedFromWindow() }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val r = min(width, height) / 2f - 6f
        if (r <= 10f) return
        val accent = when (mode) {
            Mode.LISTENING -> red
            Mode.WORKING -> amber
            else -> cyan
        }

        // Rotating tick ring
        tick.color = accent
        for (i in 0 until 60) {
            val a = Math.toRadians((i * 6 + spin).toDouble())
            val inner = if (i % 5 == 0) r * 0.9f else r * 0.94f
            tick.alpha = if (i % 5 == 0) 230 else 110
            canvas.drawLine(
                cx + (inner * cos(a)).toFloat(), cy + (inner * sin(a)).toFloat(),
                cx + (r * cos(a)).toFloat(), cy + (r * sin(a)).toFloat(), tick
            )
        }

        val sw = r * 0.085f
        drawRing(canvas, cx, cy, r * 0.78f, sw, battery, if (battery < 0.2f) red else cyan, -spin * 0.3f)
        drawRing(canvas, cx, cy, r * 0.63f, sw, storage, if (storage > 0.9f) red else amber, spin * 0.2f)
        drawRing(canvas, cx, cy, r * 0.48f, sw, ram, violet, -spin * 0.15f)

        // Pulsing core
        val p = (sin(pulse.toDouble()).toFloat() + 1f) / 2f
        val coreR = r * (0.30f + 0.04f * p)
        core.shader = RadialGradient(
            cx, cy, coreR,
            intArrayOf(Color.WHITE, accent, Color.TRANSPARENT),
            floatArrayOf(0f, 0.35f, 1f), Shader.TileMode.CLAMP
        )
        core.alpha = (170 + 85 * p).toInt()
        canvas.drawCircle(cx, cy, coreR, core)

        val label = when (mode) {
            Mode.IDLE -> "ONLINE"
            Mode.LISTENING -> "LISTEN"
            Mode.WORKING -> "WORKING"
            Mode.SPEAKING -> "SPEAK"
        }
        text.textSize = r * 0.11f
        text.color = Color.parseColor("#05080D")
        canvas.drawText(label, cx, cy + text.textSize / 3f, text)
    }

    private fun drawRing(c: Canvas, cx: Float, cy: Float, rr: Float, sw: Float, v: Float, color: Int, offset: Float) {
        rect.set(cx - rr, cy - rr, cx + rr, cy + rr)
        track.strokeWidth = sw
        c.drawArc(rect, 0f, 360f, false, track)
        val sweep = 360f * v
        if (sweep <= 0f) return
        glow.color = color; glow.alpha = 60; glow.strokeWidth = sw * 2.2f
        c.drawArc(rect, -90f + offset * 0f, sweep, false, glow)
        arc.color = color; arc.strokeWidth = sw
        c.drawArc(rect, -90f, sweep, false, arc)
        // small orbiting marker
        val a = Math.toRadians((offset).toDouble())
        tick.color = color; tick.alpha = 255
        c.drawCircle(cx + (rr * cos(a)).toFloat(), cy + (rr * sin(a)).toFloat(), sw * 0.28f, tick)
    }
}
