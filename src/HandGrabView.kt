package com.grab

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Build
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.animation.LinearInterpolator
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin

enum class GrabAnimState {
    IDLE,
    FINDING,      // Link pasted — hand reaches open with radar rings scanning the media orb
    GRABBING,     // Active download / muxing — hand clenches around orb with orbital progress ring
    CAUGHT        // Completed — hand opens in celebration with sparkle burst revealing checkmark orb
}

/**
 * Zero-Allocation 60fps Procedural Material 3 Expressive Hand-Grabbing Canvas View.
 * All RectF, Path, and FloatArray buffers are pre-allocated once to eliminate per-frame GC churn.
 */
class HandGrabCanvasView(context: Context) : View(context) {
    private val d = resources.displayMetrics.density
    private fun dp(v: Float) = v * d

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val handPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val handShadePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val orbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val sparklePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val glyphPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    // Pre-allocated geometry buffers (0 B/frame allocation in onDraw)
    private val bgRect = RectF()
    private val arcRect = RectF()
    private val fingerRect = RectF()
    private val palmRect = RectF()
    private val thumbRect = RectF()
    private val knuckleRect = RectF()
    private val glyphPath = Path()

    private val fingerHeights = floatArrayOf(17f, 20f, 18.5f, 14.5f)
    private val spreadAngles = floatArrayOf(-16f, -5f, 6f, 18f)
    private val curlAngles = floatArrayOf(18f, 6f, -6f, -18f)
    private val sparkleAngles = floatArrayOf(-145f, -105f, -65f, -25f, 20f, 160f)

    private var state: GrabAnimState = GrabAnimState.IDLE
    private var platform: Platform? = null
    private var targetProgress: Float = 0f
    private var smoothProgress: Float = 0f

    // Animated physics channels
    private var phase: Float = 0f       // continuous 0..1 loop
    private var clench: Float = 0f      // 0 = open reaching hand, 1 = closed grabbing fist
    private var burst: Float = 0f       // 0..1 celebration sparkle burst
    private var clenchAnim: ValueAnimator? = null
    private var burstAnim: ValueAnimator? = null

    private var lastFrameNs: Long = 0L
    private val loop = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 1700L
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener {
            val now = System.nanoTime()
            val dt = if (lastFrameNs == 0L) 0.016f else ((now - lastFrameNs) / 1e9f).coerceIn(0.001f, 0.05f)
            lastFrameNs = now
            phase = it.animatedValue as Float
            // Frame-rate-independent smoothing (identical physics at 60Hz, 90Hz, and 120Hz LTPO)
            val diff = targetProgress - smoothProgress
            if (kotlin.math.abs(diff) > 0.002f) {
                smoothProgress += diff * (1f - exp(-11.5f * dt))
            } else {
                smoothProgress = targetProgress
            }
            invalidate()
        }
    }

    fun setStage(newState: GrabAnimState, p: Platform? = platform, progress: Int = 0) {
        val stateChanged = state != newState
        state = newState
        platform = p
        targetProgress = (progress / 100f).coerceIn(0f, 1f)
        if (newState != GrabAnimState.GRABBING) smoothProgress = targetProgress

        val targetClench = when (newState) {
            GrabAnimState.IDLE -> 0f
            GrabAnimState.FINDING -> 0.14f
            GrabAnimState.GRABBING -> 0.92f
            GrabAnimState.CAUGHT -> 0.0f
        }
        if (stateChanged) {
            clenchAnim?.cancel()
            clenchAnim = ValueAnimator.ofFloat(clench, targetClench).apply {
                duration = if (newState == GrabAnimState.GRABBING) 380L else 460L
                interpolator = if (newState == GrabAnimState.GRABBING) Motion.popSpring else Motion.spatialSpring
                addUpdateListener {
                    clench = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
            if (newState == GrabAnimState.CAUGHT) {
                burstAnim?.cancel()
                burstAnim = ValueAnimator.ofFloat(0f, 1f).apply {
                    duration = 680L
                    interpolator = Motion.spatialSpring
                    addUpdateListener {
                        burst = it.animatedValue as Float
                        invalidate()
                    }
                    start()
                }
            } else {
                burst = 0f
            }
        }
        if (newState == GrabAnimState.IDLE) {
            if (loop.isRunning) loop.cancel()
        } else {
            if (!loop.isRunning) loop.start()
        }
        invalidate()
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        loop.cancel()
        clenchAnim?.cancel()
        burstAnim?.cancel()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val cx = w * 0.5f
        val cy = h * 0.5f
        val wave = sin(phase * 2.0 * PI).toFloat()
        val accent = platform?.let { Palette.platformFg(it) } ?: Palette.PRIMARY
        val accentContainer = platform?.let { Palette.platformBg(it) } ?: Palette.PRIMARY_CONTAINER

        // Soft M3 Expressive squircle backdrop
        bgPaint.color = if (state == GrabAnimState.CAUGHT) Palette.TERTIARY_CONTAINER else accentContainer
        bgPaint.alpha = if (Palette.isDark) 195 else 215
        bgRect.set(0f, 0f, w, h)
        canvas.drawRoundRect(bgRect, dp(22f), dp(22f), bgPaint)

        val orbFloat = when (state) {
            GrabAnimState.FINDING -> wave * dp(3.5f)
            GrabAnimState.GRABBING -> sin(phase * 4.0 * PI).toFloat() * dp(1.4f)
            GrabAnimState.CAUGHT -> -dp(4f) + wave * dp(2f)
            GrabAnimState.IDLE -> 0f
        }
        val orbY = cy - dp(15f) + clench * dp(14f) + orbFloat
        val orbR = dp(11.5f) * (1f - clench * 0.14f)

        // Concentric radar rings during FINDING, or Orbital Progress Arc during GRABBING
        if (state == GrabAnimState.FINDING) {
            ringPaint.color = accent
            ringPaint.strokeWidth = dp(1.8f)
            for (i in 0..1) {
                val p = (phase + i * 0.5f) % 1f
                val r = dp(13f) + p * dp(25f)
                ringPaint.alpha = ((1f - p) * 120f).toInt().coerceIn(0, 255)
                canvas.drawCircle(cx, orbY, r, ringPaint)
            }
        } else if (state == GrabAnimState.GRABBING) {
            val arcR = orbR + dp(5.5f)
            arcRect.set(cx - arcR, orbY - arcR, cx + arcR, orbY + arcR)
            ringPaint.color = accent
            ringPaint.strokeWidth = dp(2.4f)
            ringPaint.alpha = 55
            canvas.drawCircle(cx, orbY, arcR, ringPaint)
            ringPaint.alpha = 235
            val sweep = (smoothProgress * 360f).coerceIn(14f, 360f)
            canvas.drawArc(arcRect, -90f + phase * 90f * (if (smoothProgress < 0.03f) 4f else 0f), sweep, false, ringPaint)
        } else if (state == GrabAnimState.CAUGHT && burst in 0.01f..0.99f) {
            sparklePaint.color = Palette.TERTIARY
            val alpha = ((1f - burst) * 230f).toInt().coerceIn(0, 255)
            sparklePaint.alpha = alpha
            val dist = dp(12f) + burst * dp(17f)
            val dotR = dp(2.6f) * (1f - burst * 0.55f)
            for (ang in sparkleAngles) {
                val rad = ang * (PI / 180.0)
                val sx = cx + (cos(rad) * dist).toFloat()
                val sy = orbY + (sin(rad) * dist).toFloat()
                canvas.drawCircle(sx, sy, dotR, sparklePaint)
            }
        }

        // Draw Media Orb
        orbPaint.color = if (state == GrabAnimState.CAUGHT) Palette.TERTIARY else accent
        canvas.drawCircle(cx, orbY, orbR, orbPaint)

        // Glyph inside Media Orb (Play triangle or Checkmark, zero-allocation reused Path)
        glyphPaint.color = Palette.ON_PRIMARY
        glyphPath.rewind()
        if (state == GrabAnimState.CAUGHT) {
            glyphPaint.style = Paint.Style.STROKE
            glyphPaint.strokeWidth = dp(2.4f)
            glyphPath.moveTo(cx - dp(4.5f), orbY + dp(0.5f))
            glyphPath.lineTo(cx - dp(1.2f), orbY + dp(3.8f))
            glyphPath.lineTo(cx + dp(5.0f), orbY - dp(3.5f))
            canvas.drawPath(glyphPath, glyphPaint)
            glyphPaint.style = Paint.Style.FILL
        } else {
            glyphPath.moveTo(cx - dp(3.2f), orbY - dp(4.2f))
            glyphPath.lineTo(cx + dp(4.8f), orbY)
            glyphPath.lineTo(cx - dp(3.2f), orbY + dp(4.2f))
            glyphPath.close()
            canvas.drawPath(glyphPath, glyphPaint)
        }

        // Articulated Grab Hand
        val handBob = when (state) {
            GrabAnimState.FINDING -> -wave * dp(2.5f)
            GrabAnimState.GRABBING -> sin(phase * 4.0 * PI).toFloat() * dp(1.8f)
            else -> 0f
        }
        val palmCx = cx
        val palmCy = cy + dp(13f) - clench * dp(5f) + handBob
        val fingerW = dp(6.0f)
        val fingerGap = dp(7.4f)

        handPaint.color = if (state == GrabAnimState.CAUGHT) Palette.ON_TERTIARY_CONTAINER else Palette.PRIMARY

        for (i in 0..3) {
            val offsetX = (i - 1.5f) * fingerGap
            val baseX = palmCx + offsetX
            val baseY = palmCy - dp(6f)
            val fingerFlex = if (state == GrabAnimState.FINDING) {
                sin((phase * 2.0 * PI) + i * 0.7).toFloat() * 4.5f
            } else 0f

            val angle = spreadAngles[i] * (1f - clench) + curlAngles[i] * clench + fingerFlex
            val len = dp(fingerHeights[i]) * (1f - clench * 0.42f)

            canvas.save()
            canvas.translate(baseX, baseY)
            canvas.rotate(angle)
            fingerRect.set(-fingerW * 0.5f, -len, fingerW * 0.5f, dp(3f))
            canvas.drawRoundRect(fingerRect, fingerW * 0.5f, fingerW * 0.5f, handPaint)
            canvas.restore()
        }

        // Palm body (smooth rounded M3 capsule)
        palmRect.set(
            palmCx - dp(15.5f),
            palmCy - dp(8.5f),
            palmCx + dp(15.5f),
            palmCy + dp(12.5f)
        )
        canvas.drawRoundRect(palmRect, dp(11f), dp(11f), handPaint)

        // Thumb wrapping inward when grabbing
        canvas.save()
        canvas.translate(palmCx - dp(13.5f), palmCy + dp(2f))
        val thumbAngle = -42f * (1f - clench) + 28f * clench
        canvas.rotate(thumbAngle)
        thumbRect.set(-dp(3.3f), -dp(13.5f), dp(3.3f), dp(3f))
        canvas.drawRoundRect(thumbRect, dp(3.3f), dp(3.3f), handPaint)
        canvas.restore()

        // Knuckle curl highlight when clenched around the orb
        if (clench > 0.45f) {
            val alpha = ((clench - 0.45f) / 0.55f * 185f).toInt().coerceIn(0, 185)
            handShadePaint.color = Palette.ON_PRIMARY
            handShadePaint.alpha = alpha
            knuckleRect.set(palmCx - dp(9f), palmCy - dp(4f), palmCx + dp(9f), palmCy - dp(1.5f))
            canvas.drawRoundRect(knuckleRect, dp(2f), dp(2f), handShadePaint)
        }
    }
}

/**
 * Zero-layout-pass Material 3 Expressive Progress Track:
 * - Determinate mode: smooth spring-lerped rounded fill bar (zero requestLayout() calls)
 * - Indeterminate mode: M3 Expressive undulating wave track during FINDING / Muxing
 */
class ExpressiveProgressView(context: Context) : View(context) {
    private val d = resources.displayMetrics.density
    private fun dp(v: Float) = v * d

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val rect = RectF()
    private val wavePath = Path()

    private var indeterminate = false
    private var targetFraction = 0f
    private var currentFraction = 0f
    private var accentColor = Palette.PRIMARY
    private var wavePhase = 0f

    private var lastWaveNs: Long = 0L
    private val waveAnim = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 1100L
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener {
            val now = System.nanoTime()
            val dt = if (lastWaveNs == 0L) 0.016f else ((now - lastWaveNs) / 1e9f).coerceIn(0.001f, 0.05f)
            lastWaveNs = now
            wavePhase = it.animatedValue as Float
            val diff = targetFraction - currentFraction
            if (kotlin.math.abs(diff) > 0.002f) {
                currentFraction += diff * (1f - exp(-13.5f * dt))
            } else {
                currentFraction = targetFraction
            }
            invalidate()
        }
    }

    fun update(percent: Int, accent: Int, isIndeterminate: Boolean) {
        indeterminate = isIndeterminate
        accentColor = accent
        targetFraction = (percent / 100f).coerceIn(0.02f, 1f)
        if (!waveAnim.isRunning) waveAnim.start()
        invalidate()
    }

    fun stop() {
        if (waveAnim.isRunning) waveAnim.cancel()
        currentFraction = 0f
        targetFraction = 0f
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        waveAnim.cancel()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val cy = h * 0.5f
        val r = dp(3.5f)
        trackPaint.color = Palette.SURFACE_CONTAINER

        if (indeterminate) {
            // M3 Expressive sinusoidal wave indicator
            fillPaint.style = Paint.Style.STROKE
            fillPaint.strokeWidth = dp(3.2f)
            fillPaint.color = accentColor
            wavePath.rewind()
            val amp = dp(2.3f)
            val step = dp(4f)
            var x = dp(2f)
            var first = true
            while (x <= w - dp(2f)) {
                val y = cy + sin((x / dp(14f)) * PI - wavePhase * 2.0 * PI).toFloat() * amp
                if (first) {
                    wavePath.moveTo(x, y)
                    first = false
                } else {
                    wavePath.lineTo(x, y)
                }
                x += step
            }
            canvas.drawPath(wavePath, fillPaint)
            fillPaint.style = Paint.Style.FILL
        } else {
            rect.set(0f, cy - r, w, cy + r)
            canvas.drawRoundRect(rect, r, r, trackPaint)
            val fillW = (w * currentFraction).coerceAtLeast(r * 2f)
            fillPaint.color = accentColor
            rect.set(0f, cy - r, fillW, cy + r)
            canvas.drawRoundRect(rect, r, r, fillPaint)
        }
    }
}

/**
 * Expressive Material 3 Grab Window: hosts the zero-allocation HandGrabCanvasView alongside
 * live stage title, speed/ETA subtitle, tabular percentage pill, and ExpressiveProgressView.
 */
class HandGrabWindow(context: Context) : LinearLayout(context) {
    private fun dp(v: Int) = SurfaceKit.dp(context, v)

    private val handView: HandGrabCanvasView
    private val titleView: TextView
    private val subtitleView: TextView
    private val pctView: TextView
    private val progressView: ExpressiveProgressView

    private var currentState = GrabAnimState.IDLE
    private var lastPctPillTone: Int = 0

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(14), dp(14), dp(16), dp(14))
        background = SurfaceKit.card(context, radiusDp = 24)
        SurfaceKit.applySoftElevation(this, context, 2)
        visibility = GONE

        handView = HandGrabCanvasView(context)
        addView(handView, LayoutParams(dp(74), dp(74)))

        val textCol = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(dp(14), 0, 0, 0)
        }

        val topRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleView = TextView(context).apply {
            textSize = 15.5f
            letterSpacing = -0.01f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(Palette.ON_SURFACE)
            setSingleLine()
        }
        pctView = TextView(context).apply {
            textSize = 12.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            fontFeatureSettings = "tnum"
            setTextColor(Palette.ON_PRIMARY_CONTAINER)
            setPadding(dp(9), dp(2), dp(9), dp(2))
            background = SurfaceKit.roundRect(context, Palette.PRIMARY_CONTAINER, 999)
            visibility = GONE
        }
        topRow.addView(titleView, LayoutParams(0, -2, 1f))
        topRow.addView(pctView, LayoutParams(-2, -2).apply { leftMargin = dp(8) })
        textCol.addView(topRow, LayoutParams(-1, -2))

        subtitleView = TextView(context).apply {
            textSize = 12.5f
            fontFeatureSettings = "tnum"
            setTextColor(Palette.ON_SURFACE_VARIANT)
            setSingleLine()
        }
        textCol.addView(subtitleView, LayoutParams(-1, -2).apply { topMargin = dp(3) })

        progressView = ExpressiveProgressView(context).apply { visibility = GONE }
        textCol.addView(progressView, LayoutParams(-1, dp(11)).apply { topMargin = dp(9) })

        addView(textCol, LayoutParams(0, -2, 1f))
    }

    fun show(
        state: GrabAnimState,
        title: String,
        subtitle: String,
        platform: Platform? = null,
        percent: Int = -1
    ) {
        if (state == GrabAnimState.IDLE) {
            currentState = GrabAnimState.IDLE
            handView.setStage(GrabAnimState.IDLE, null, 0)
            progressView.stop()
            progressView.visibility = GONE
            visibility = GONE
            return
        }
        val wasHidden = visibility != VISIBLE
        val stateChanged = currentState != state
        visibility = VISIBLE
        if (wasHidden) {
            Motion.glideIn(this, offsetDp = 12f, durationMs = 340L)
            performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
        } else if (stateChanged) {
            Motion.microPop(handView)
            if (state == GrabAnimState.CAUGHT && Build.VERSION.SDK_INT >= 30) {
                performHapticFeedback(HapticFeedbackConstants.CONFIRM)
            } else {
                performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            }
        }
        currentState = state

        titleView.text = title
        subtitleView.text = subtitle
        handView.setStage(state, platform, percent.coerceAtLeast(0))
        val accent = platform?.let { Palette.platformFg(it) } ?: Palette.PRIMARY

        when (state) {
            GrabAnimState.GRABBING -> {
                if (percent in 0..100) {
                    pctView.visibility = VISIBLE
                    pctView.text = "$percent%"
                    if (lastPctPillTone != 1) {
                        lastPctPillTone = 1
                        pctView.setTextColor(Palette.ON_PRIMARY_CONTAINER)
                        pctView.background = SurfaceKit.roundRect(context, Palette.PRIMARY_CONTAINER, 999)
                    }
                    progressView.visibility = VISIBLE
                    progressView.update(percent, accent, isIndeterminate = percent <= 1 || title.contains("Mux", true))
                } else {
                    pctView.visibility = GONE
                    progressView.visibility = VISIBLE
                    progressView.update(0, accent, isIndeterminate = true)
                }
            }
            GrabAnimState.FINDING -> {
                pctView.visibility = GONE
                progressView.visibility = VISIBLE
                progressView.update(0, accent, isIndeterminate = true)
            }
            GrabAnimState.CAUGHT -> {
                pctView.visibility = VISIBLE
                pctView.text = "Done ✓"
                if (lastPctPillTone != 2) {
                    lastPctPillTone = 2
                    pctView.setTextColor(Palette.ON_TERTIARY_CONTAINER)
                    pctView.background = SurfaceKit.roundRect(context, Palette.TERTIARY_CONTAINER, 999)
                }
                progressView.stop()
                progressView.visibility = GONE
            }
            GrabAnimState.IDLE -> {}
        }
    }
}
