package com.grab

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.LayoutTransition
import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.view.animation.Interpolator
import android.view.animation.PathInterpolator
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt

enum class ThemeMode(val key: String, val label: String, val icon: String) {
    SYSTEM("system", "Auto", "◐"),
    LIGHT("light", "Light", "☀"),
    DARK("dark", "Dark", "☾");

    fun next(): ThemeMode = when (this) {
        SYSTEM -> LIGHT
        LIGHT -> DARK
        DARK -> SYSTEM
    }

    companion object {
        fun fromKey(key: String?): ThemeMode = values().firstOrNull { it.key == key } ?: SYSTEM
    }
}

/**
 * Material 3 Expressive Light & Dark Tokens.
 * Light theme strictly follows the verified M3 Light tonal ramp (#F8F9FA surface, #FFFFFF cards, #0B57D0 primary).
 * Dark theme pairs a deep calm slate-charcoal ramp (#0E1217 surface, #171C24 cards, #A8C7FA primary).
 */
object Palette {
    private const val PREFS = "grab_theme_prefs"
    private const val KEY_MODE = "theme_mode"

    var isDark: Boolean = false
        private set

    var mode: ThemeMode = ThemeMode.SYSTEM
        private set

    fun init(ctx: Context) {
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        mode = ThemeMode.fromKey(prefs.getString(KEY_MODE, ThemeMode.SYSTEM.key))
        val sysNight = (ctx.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        isDark = when (mode) {
            ThemeMode.SYSTEM -> sysNight
            ThemeMode.LIGHT -> false
            ThemeMode.DARK -> true
        }
    }

    fun setMode(ctx: Context, newMode: ThemeMode) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_MODE, newMode.key)
            .apply()
        init(ctx)
    }

    fun applyWindowTheme(activity: Activity) {
        try {
        val w = activity.window ?: return
        if (Build.VERSION.SDK_INT >= 29) {
            w.isNavigationBarContrastEnforced = false
        }
        if (Build.VERSION.SDK_INT >= 30) {
            w.setDecorFitsSystemWindows(false)
            w.attributes = w.attributes.apply {
                layoutInDisplayCutoutMode = android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            }
            @Suppress("DEPRECATION")
            w.statusBarColor = Color.TRANSPARENT
            @Suppress("DEPRECATION")
            w.navigationBarColor = Color.TRANSPARENT
            val ctrl = w.insetsController
            val lightFlags = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            ctrl?.setSystemBarsAppearance(if (isDark) 0 else lightFlags, lightFlags)
        } else {
            @Suppress("DEPRECATION")
            w.statusBarColor = SURFACE
            @Suppress("DEPRECATION")
            w.navigationBarColor = SURFACE
            @Suppress("DEPRECATION")
            var flags = w.decorView.systemUiVisibility
            @Suppress("DEPRECATION")
            val lightBits = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
            flags = if (isDark) (flags and lightBits.inv()) else (flags or lightBits)
            @Suppress("DEPRECATION")
            w.decorView.systemUiVisibility = flags
        }
        } catch (_: Throwable) {}
    }

    private fun c(light: Long, night: Long) = (if (isDark) night else light).toInt()

    // Core M3 Surface Ramp
    val SURFACE get() = c(0xFFF8F9FA, 0xFF0E1217)
    val SURFACE_BRIGHT get() = c(0xFFFFFFFF, 0xFF1D232B)
    val SURFACE_LOWEST get() = c(0xFFFFFFFF, 0xFF161B22)
    val SURFACE_LOW get() = c(0xFFF3F6FC, 0xFF1B212A)
    val SURFACE_CONTAINER get() = c(0xFFEDF2FA, 0xFF212833)
    val SURFACE_HIGH get() = c(0xFFE7EEF8, 0xFF28303D)
    val SURFACE_HIGHEST get() = c(0xFFDFE7F4, 0xFF313A49)

    // Foreground & Outlines
    val ON_SURFACE get() = c(0xFF1F1F1F, 0xFFE6EAF0)
    val ON_SURFACE_VARIANT get() = c(0xFF444746, 0xFFB8C0CC)
    val OUTLINE get() = c(0xFF747775, 0xFF8C96A6)
    val OUTLINE_VARIANT get() = c(0xFFE0E3E7, 0xFF2E3745)

    // Brand & Semantic Roles
    val PRIMARY get() = c(0xFF0B57D0, 0xFFA8C7FA)
    val ON_PRIMARY get() = c(0xFFFFFFFF, 0xFF062E6F)
    val PRIMARY_CONTAINER get() = c(0xFFD3E3FD, 0xFF0E3A7A)
    val ON_PRIMARY_CONTAINER get() = c(0xFF041E49, 0xFFD3E3FD)
    val SECONDARY get() = c(0xFF00639B, 0xFF7FCFFF)
    val SECONDARY_CONTAINER get() = c(0xFFC2E7FF, 0xFF004A77)
    val ON_SECONDARY_CONTAINER get() = c(0xFF001D35, 0xFFC2E7FF)
    val TERTIARY get() = c(0xFF146C2E, 0xFF6DD58C)
    val ON_TERTIARY get() = c(0xFFFFFFFF, 0xFF003915)
    val TERTIARY_CONTAINER get() = c(0xFFC4EED0, 0xFF0F5223)
    val ON_TERTIARY_CONTAINER get() = c(0xFF072711, 0xFFC4EED0)
    val ERROR get() = c(0xFFB3261E, 0xFFF2B8B5)
    val ON_ERROR get() = c(0xFFFFFFFF, 0xFF601410)
    val ERROR_CONTAINER get() = c(0xFFF9DEDC, 0xFF6B1A16)
    val ON_ERROR_CONTAINER get() = c(0xFF410E0B, 0xFFF9DEDC)
    val WARN_CONTAINER get() = c(0xFFFEF3C7, 0xFF4A3506)
    val ON_WARN_CONTAINER get() = c(0xFF5F370E, 0xFFFDE68A)
    val RIPPLE get() = c(0x1A0B57D0, 0x26A8C7FA)

    // Platform Expressive Tonal Pairs (container, onContainer)
    fun platformBg(p: Platform): Int = when (p) {
        Platform.INSTAGRAM -> c(0xFFFCE4EC, 0xFF4A162B)
        Platform.FACEBOOK -> c(0xFFD3E3FD, 0xFF0E3A7A)
        Platform.X -> c(0xFFE5E7EB, 0xFF2B313B)
        Platform.YOUTUBE -> c(0xFFFEE2E2, 0xFF5A1616)
    }

    fun platformFg(p: Platform): Int = when (p) {
        Platform.INSTAGRAM -> c(0xFF9C1647, 0xFFFFB2C8)
        Platform.FACEBOOK -> c(0xFF0B57D0, 0xFFA8C7FA)
        Platform.X -> c(0xFF111827, 0xFFF3F4F6)
        Platform.YOUTUBE -> c(0xFFB91C1C, 0xFFFCA5A5)
    }
}

/**
 * Damped harmonic oscillator spring interpolator for organic, interruption-friendly M3 Expressive physics.
 */
class SpringInterpolator(
    private val damping: Float = 0.78f,
    private val omega: Float = 17.0f
) : Interpolator {
    override fun getInterpolation(t: Float): Float {
        if (t <= 0f) return 0f
        if (t >= 1f) return 1f
        return if (damping >= 1f) {
            (1.0 - exp((-omega * t).toDouble()) * (1.0 + omega * t)).toFloat().coerceIn(0f, 1f)
        } else {
            val wd = omega * sqrt(1.0 - damping * damping)
            val decay = exp((-damping * omega * t).toDouble())
            val osc = cos(wd * t) + (damping / sqrt(1.0 - damping * damping)) * sin(wd * t)
            (1.0 - decay * osc).toFloat()
        }
    }
}

/**
 * Motion Choreography Engine: Material 3 Expressive spatial springs + emphasized deceleration.
 */
object Motion {
    val smoothOut: Interpolator = PathInterpolator(0.22f, 1f, 0.36f, 1f)
    val emphasizedDecel: Interpolator = PathInterpolator(0.05f, 0.7f, 0.1f, 1f)
    val spatialSpring: Interpolator = SpringInterpolator(0.74f, 17.5f)
    val popSpring: Interpolator = SpringInterpolator(0.62f, 16.5f)
    val crispEffects: Interpolator = SpringInterpolator(1.0f, 24.0f)

    fun smoothLayoutTransition(): LayoutTransition = LayoutTransition().apply {
        disableTransitionType(LayoutTransition.CHANGING)
        enableTransitionType(LayoutTransition.APPEARING)
        enableTransitionType(LayoutTransition.DISAPPEARING)
        enableTransitionType(LayoutTransition.CHANGE_APPEARING)
        enableTransitionType(LayoutTransition.CHANGE_DISAPPEARING)
        setDuration(LayoutTransition.CHANGING, 300L)
        setDuration(LayoutTransition.CHANGE_APPEARING, 300L)
        setDuration(LayoutTransition.CHANGE_DISAPPEARING, 260L)
        setDuration(LayoutTransition.APPEARING, 280L)
        setDuration(LayoutTransition.DISAPPEARING, 180L)
        setInterpolator(LayoutTransition.CHANGING, emphasizedDecel)
        setInterpolator(LayoutTransition.CHANGE_APPEARING, emphasizedDecel)
        setInterpolator(LayoutTransition.CHANGE_DISAPPEARING, emphasizedDecel)
        setInterpolator(LayoutTransition.APPEARING, smoothOut)
        setInterpolator(LayoutTransition.DISAPPEARING, crispEffects)
    }

    fun attachPressSpring(view: View, pressScale: Float = 0.965f) {
        view.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.animate()
                        .scaleX(pressScale)
                        .scaleY(pressScale)
                        .setDuration(90L)
                        .setInterpolator(crispEffects)
                        .start()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.animate()
                        .scaleX(1f)
                        .scaleY(1f)
                        .setDuration(320L)
                        .setInterpolator(spatialSpring)
                        .start()
                }
            }
            false
        }
    }

    fun glideIn(view: View, delayMs: Long = 0L, offsetDp: Float = 14f, durationMs: Long = 400L) {
        val px = offsetDp * view.resources.displayMetrics.density
        view.animate().cancel()
        view.alpha = 0f
        view.translationY = px
        view.scaleX = 0.985f
        view.scaleY = 0.985f
        view.animate()
            .alpha(1f)
            .translationY(0f)
            .scaleX(1f)
            .scaleY(1f)
            .setStartDelay(delayMs)
            .setDuration(durationMs)
            .setInterpolator(smoothOut)
            .start()
    }

    fun revealImage(view: View) {
        view.animate().cancel()
        view.alpha = 0f
        view.scaleX = 0.94f
        view.scaleY = 0.94f
        view.animate()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(320L)
            .setInterpolator(smoothOut)
            .start()
    }

    fun microPop(view: View) {
        view.animate().cancel()
        view.scaleX = 0.92f
        view.scaleY = 0.92f
        view.animate()
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(300L)
            .setInterpolator(popSpring)
            .start()
    }
}

/**
 * Pure Material 3 Expressive Component & Animated Sheet Factory (Light + Dark).
 */
object SurfaceKit {
    fun dp(c: Context, v: Int): Int = (v * c.resources.displayMetrics.density).toInt()
    fun dpf(c: Context, v: Float): Float = v * c.resources.displayMetrics.density

    fun roundRect(c: Context, color: Int, radiusDp: Int, strokeColor: Int = 0, strokeDp: Int = 1): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = dpf(c, radiusDp.toFloat())
            if (strokeColor != 0) setStroke(dp(c, strokeDp), strokeColor)
        }

    fun ripple(c: Context, color: Int, radiusDp: Int, strokeColor: Int = 0): Drawable =
        RippleDrawable(ColorStateList.valueOf(Palette.RIPPLE), roundRect(c, color, radiusDp, strokeColor), null)

    fun card(c: Context, radiusDp: Int = 24): Drawable =
        roundRect(c, Palette.SURFACE_LOWEST, radiusDp, Palette.OUTLINE_VARIANT, 1)

    fun listRow(c: Context): Drawable =
        roundRect(c, Palette.SURFACE_LOWEST, 18, Palette.OUTLINE_VARIANT, 1)

    fun primaryCta(c: Context, radiusDp: Int = 999): Drawable =
        ripple(c, Palette.PRIMARY, radiusDp)

    fun applySoftElevation(v: View, c: Context, dpVal: Int) {
        v.elevation = dpf(c, dpVal.toFloat())
        if (Build.VERSION.SDK_INT >= 28) {
            val shadow = if (Palette.isDark) 0x44000000 else 0x180F172A
            v.outlineAmbientShadowColor = shadow
            v.outlineSpotShadowColor = shadow
        }
    }

    fun showActionSheet(
        activity: Activity,
        title: String,
        subtitle: String? = null,
        items: List<String>,
        onPick: (Int) -> Unit
    ) {
        val dialog = Dialog(activity)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)

        val shell = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(activity, 20), dp(activity, 12), dp(activity, 20), dp(activity, 20))
            background = roundRect(activity, Palette.SURFACE_LOWEST, 28, Palette.OUTLINE_VARIANT, 1)
            applySoftElevation(this, activity, 6)
        }

        fun dismissAnimated(after: (() -> Unit)? = null) {
            shell.animate()
                .translationY(dpf(activity, 56f))
                .alpha(0f)
                .setDuration(180L)
                .setInterpolator(Motion.crispEffects)
                .setListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        try { dialog.dismiss() } catch (_: Exception) {}
                        after?.invoke()
                    }
                })
                .start()
        }

        shell.addView(View(activity).apply {
            background = roundRect(activity, Palette.OUTLINE_VARIANT, 999)
        }, LinearLayout.LayoutParams(dp(activity, 36), dp(activity, 4)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            bottomMargin = dp(activity, 16)
        })

        shell.addView(TextView(activity).apply {
            text = title
            textSize = 18.5f
            letterSpacing = -0.015f
            setTextColor(Palette.ON_SURFACE)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding(dp(activity, 4), 0, dp(activity, 4), dp(activity, if (subtitle != null) 4 else 12))
        })

        if (!subtitle.isNullOrBlank()) {
            shell.addView(TextView(activity).apply {
                text = subtitle
                textSize = 13f
                setTextColor(Palette.ON_SURFACE_VARIANT)
                setPadding(dp(activity, 4), 0, dp(activity, 4), dp(activity, 14))
            })
        }

        val listCol = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        items.forEachIndexed { idx, label ->
            val isDestructive = label.startsWith("Delete", ignoreCase = true) || label.startsWith("Clear", ignoreCase = true)
            val row = TextView(activity).apply {
                text = label
                textSize = 15f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(if (isDestructive) Palette.ON_ERROR_CONTAINER else Palette.ON_SURFACE)
                setPadding(dp(activity, 16), dp(activity, 14), dp(activity, 16), dp(activity, 14))
                minHeight = dp(activity, 48)
                gravity = Gravity.CENTER_VERTICAL
                background = ripple(
                    activity,
                    if (isDestructive) Palette.ERROR_CONTAINER else Palette.SURFACE_LOW,
                    16
                )
                Motion.attachPressSpring(this, 0.975f)
                setOnClickListener { dismissAnimated { onPick(idx) } }
            }
            listCol.addView(row, LinearLayout.LayoutParams(-1, -2).apply {
                bottomMargin = dp(activity, 8)
            })
            if (idx < 6) {
                Motion.glideIn(row, delayMs = 35L + idx * 22L, offsetDp = 10f, durationMs = 300L)
            }
        }

        val scroll = ScrollView(activity).apply {
            isVerticalScrollBarEnabled = false
            addView(listCol)
        }
        shell.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))

        val outer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(activity, 14), dp(activity, 12), dp(activity, 14), dp(activity, 14))
            addView(shell, LinearLayout.LayoutParams(-1, -2))
        }
        applyModalInsets(outer, activity)

        dialog.setContentView(outer)
        configureModalWindow(dialog)
        dialog.show()

        shell.translationY = dpf(activity, 72f)
        shell.alpha = 0f
        shell.scaleX = 0.97f
        shell.scaleY = 0.97f
        shell.animate()
            .translationY(0f)
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(360L)
            .setInterpolator(Motion.smoothOut)
            .start()
    }

    fun showCustomModal(
        activity: Activity,
        title: String,
        content: View,
        positiveLabel: String,
        onPositive: () -> Unit
    ) {
        val dialog = Dialog(activity)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)

        val shell = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(activity, 22), dp(activity, 16), dp(activity, 22), dp(activity, 20))
            background = roundRect(activity, Palette.SURFACE_LOWEST, 28, Palette.OUTLINE_VARIANT, 1)
            applySoftElevation(this, activity, 6)
        }

        fun dismissAnimated(after: (() -> Unit)? = null) {
            shell.animate()
                .translationY(dpf(activity, 52f))
                .alpha(0f)
                .setDuration(180L)
                .setInterpolator(Motion.crispEffects)
                .setListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        try { dialog.dismiss() } catch (_: Exception) {}
                        after?.invoke()
                    }
                })
                .start()
        }

        shell.addView(View(activity).apply {
            background = roundRect(activity, Palette.OUTLINE_VARIANT, 999)
        }, LinearLayout.LayoutParams(dp(activity, 36), dp(activity, 4)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            bottomMargin = dp(activity, 14)
        })

        shell.addView(TextView(activity).apply {
            text = title
            textSize = 20f
            letterSpacing = -0.015f
            setTextColor(Palette.ON_SURFACE)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding(0, 0, 0, dp(activity, 10))
        })

        val scroll = ScrollView(activity).apply {
            isVerticalScrollBarEnabled = false
            addView(content)
        }
        shell.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))

        val btnRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            setPadding(0, dp(activity, 16), 0, 0)
        }
        val cancelBtn = TextView(activity).apply {
            text = "Cancel"
            textSize = 14f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(Palette.ON_SURFACE_VARIANT)
            gravity = Gravity.CENTER
            setPadding(dp(activity, 20), dp(activity, 12), dp(activity, 20), dp(activity, 12))
            minHeight = dp(activity, 48)
            background = ripple(activity, Palette.SURFACE_CONTAINER, 999)
            Motion.attachPressSpring(this)
            setOnClickListener { dismissAnimated() }
        }
        val okBtn = TextView(activity).apply {
            text = positiveLabel
            textSize = 14f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(Palette.ON_PRIMARY)
            gravity = Gravity.CENTER
            setPadding(dp(activity, 24), dp(activity, 12), dp(activity, 24), dp(activity, 12))
            minHeight = dp(activity, 48)
            background = primaryCta(activity)
            Motion.attachPressSpring(this)
            setOnClickListener { dismissAnimated { onPositive() } }
        }
        btnRow.addView(cancelBtn, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(activity, 10) })
        btnRow.addView(okBtn, LinearLayout.LayoutParams(-2, -2))
        shell.addView(btnRow)

        val outer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(activity, 14), dp(activity, 24), dp(activity, 14), dp(activity, 14))
            addView(shell, LinearLayout.LayoutParams(-1, -2))
        }
        applyModalInsets(outer, activity)

        dialog.setContentView(outer)
        configureModalWindow(dialog)
        dialog.show()

        shell.translationY = dpf(activity, 68f)
        shell.alpha = 0f
        shell.scaleX = 0.97f
        shell.scaleY = 0.97f
        shell.animate()
            .translationY(0f)
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(360L)
            .setInterpolator(Motion.smoothOut)
            .start()
    }

    fun showConfirmSheet(
        activity: Activity,
        title: String,
        body: String,
        confirmLabel: String,
        isDestructive: Boolean = false,
        onConfirm: () -> Unit
    ) {
        val dialog = Dialog(activity)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)

        val shell = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(activity, 22), dp(activity, 14), dp(activity, 22), dp(activity, 20))
            background = roundRect(activity, Palette.SURFACE_LOWEST, 28, Palette.OUTLINE_VARIANT, 1)
            applySoftElevation(this, activity, 6)
        }

        fun dismissAnimated(after: (() -> Unit)? = null) {
            shell.animate()
                .translationY(dpf(activity, 52f))
                .alpha(0f)
                .setDuration(180L)
                .setInterpolator(Motion.crispEffects)
                .setListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        try { dialog.dismiss() } catch (_: Exception) {}
                        after?.invoke()
                    }
                })
                .start()
        }

        shell.addView(View(activity).apply {
            background = roundRect(activity, Palette.OUTLINE_VARIANT, 999)
        }, LinearLayout.LayoutParams(dp(activity, 36), dp(activity, 4)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            bottomMargin = dp(activity, 14)
        })

        shell.addView(TextView(activity).apply {
            text = title
            textSize = 19f
            letterSpacing = -0.015f
            setTextColor(Palette.ON_SURFACE)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding(0, 0, 0, dp(activity, 8))
        })

        shell.addView(TextView(activity).apply {
            text = body
            textSize = 14f
            setLineSpacing(dpf(activity, 3f), 1f)
            setTextColor(Palette.ON_SURFACE_VARIANT)
            setPadding(0, 0, 0, dp(activity, 18))
        })

        val btnRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
        }
        val cancelBtn = TextView(activity).apply {
            text = "Cancel"
            textSize = 14f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(Palette.ON_SURFACE_VARIANT)
            gravity = Gravity.CENTER
            setPadding(dp(activity, 20), dp(activity, 12), dp(activity, 20), dp(activity, 12))
            minHeight = dp(activity, 48)
            background = ripple(activity, Palette.SURFACE_CONTAINER, 999)
            Motion.attachPressSpring(this)
            setOnClickListener { dismissAnimated() }
        }
        val confirmBtn = TextView(activity).apply {
            text = confirmLabel
            textSize = 14f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(if (isDestructive) Palette.ON_ERROR else Palette.ON_PRIMARY)
            gravity = Gravity.CENTER
            setPadding(dp(activity, 24), dp(activity, 12), dp(activity, 24), dp(activity, 12))
            minHeight = dp(activity, 48)
            background = ripple(activity, if (isDestructive) Palette.ERROR else Palette.PRIMARY, 999)
            Motion.attachPressSpring(this)
            setOnClickListener { dismissAnimated { onConfirm() } }
        }
        btnRow.addView(cancelBtn, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(activity, 10) })
        btnRow.addView(confirmBtn, LinearLayout.LayoutParams(-2, -2))
        shell.addView(btnRow)

        val outer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(activity, 14), dp(activity, 16), dp(activity, 14), dp(activity, 14))
            addView(shell, LinearLayout.LayoutParams(-1, -2))
        }
        applyModalInsets(outer, activity)

        dialog.setContentView(outer)
        configureModalWindow(dialog)
        dialog.show()

        shell.translationY = dpf(activity, 64f)
        shell.alpha = 0f
        shell.scaleX = 0.97f
        shell.scaleY = 0.97f
        shell.animate()
            .translationY(0f)
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(320L)
            .setInterpolator(Motion.smoothOut)
            .start()
    }

    private fun applyModalInsets(outer: View, activity: Activity) {
        val maxH = (activity.resources.displayMetrics.heightPixels * 0.84f).toInt()
        outer.setOnApplyWindowInsetsListener { v, insets ->
            val bottomInset = if (Build.VERSION.SDK_INT >= 30) {
                val sys = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime())
                sys.bottom
            } else {
                @Suppress("DEPRECATION") insets.systemWindowInsetBottom
            }
            val sideL = if (Build.VERSION.SDK_INT >= 30) insets.getInsets(WindowInsets.Type.systemBars()).left else 0
            val sideR = if (Build.VERSION.SDK_INT >= 30) insets.getInsets(WindowInsets.Type.systemBars()).right else 0
            v.setPadding(dp(activity, 14) + sideL, dp(activity, 16), dp(activity, 14) + sideR, dp(activity, 14) + bottomInset)
            (v as? ViewGroup)?.getChildAt(0)?.let { shellView ->
                if (shellView.layoutParams.height == ViewGroup.LayoutParams.WRAP_CONTENT && shellView.measuredHeight > maxH) {
                    shellView.layoutParams.height = maxH
                }
            }
            insets
        }
    }

    private fun configureModalWindow(dialog: Dialog) {
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            setGravity(Gravity.BOTTOM)
            setDimAmount(if (Palette.isDark) 0.52f else 0.32f)
            @Suppress("DEPRECATION")
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
    }
}
