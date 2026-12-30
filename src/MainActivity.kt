package com.grab

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.app.Activity
import android.app.AlertDialog
import android.app.DownloadManager
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ClipDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.LayerDrawable
import android.media.MediaMetadataRetriever
import android.media.ThumbnailUtils
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.text.format.DateUtils
import android.text.format.Formatter
import android.util.LruCache
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.math.abs

data class Item(
    val id: Long,
    val name: String,
    val size: Long,
    val time: Long,
    val uri: String? = null
) {
    val kind: String get() = when {
        name.endsWith(".m4a", ignoreCase = true) -> "audio"
        name.endsWith(".jpg", ignoreCase = true) || name.endsWith(".jpeg", ignoreCase = true) -> "photo"
        else -> "video"
    }
}

private fun mime(name: String) = when {
    name.endsWith(".m4a", ignoreCase = true) -> "audio/mp4"
    name.endsWith(".jpg", ignoreCase = true) || name.endsWith(".jpeg", ignoreCase = true) -> "image/jpeg"
    else -> "video/mp4"
}

private fun displayTitle(name: String): String {
    val clean = name.removePrefix("Grab_").removePrefix("ReelGrab_").substringBeforeLast('.')
    val parts = clean.split("_")
    return if (parts.size >= 3 && parts[0] in listOf("ig", "fb", "x", "yt")) {
        val plat = parts[0].uppercase()
        val user = parts[1]
        "$plat · @$user"
    } else {
        clean.replace("_", " · ").take(42)
    }
}

class MainActivity : Activity() {
    companion object {
        private const val REQ_PICK_COMPRESS = 401
        private const val REQ_PICK_SPLIT = 402
        private const val REQ_PICK_AUDIO = 403
    }

    private val ui = Handler(Looper.getMainLooper())
    private val allItems = ArrayList<Item>()
    private val visibleItems = ArrayList<Item>()
    private val found = HashMap<String, Post>()
    private val thumbLoading = Collections.synchronizedSet(HashSet<Long>())
    private val thumbCache = object : LruCache<Long, Bitmap>(8 * 1024 * 1024) {
        override fun sizeOf(key: Long, value: Bitmap): Int = value.byteCount
    }
    private val netPool = Executors.newFixedThreadPool(2)
    private val thumbPool = Executors.newFixedThreadPool(2)
    private val hevcSupported: Boolean by lazy { isHevcEncoderSupported() }

    private var manager: DownloadManager? = null
    private var activeExtractor: Extractor? = null

    private lateinit var contentRoot: LinearLayout
    private lateinit var input: EditText
    private lateinit var searchInput: EditText
    private lateinit var searchWrap: LinearLayout
    private lateinit var button: Button
    private lateinit var paste: TextView
    private lateinit var message: TextView
    private lateinit var statsChip: TextView
    private lateinit var grabWindow: HandGrabWindow
    private lateinit var ytLongNotice: LinearLayout
    private lateinit var ytLongIcon: TextView
    private var ytLongShownKey: String? = null
    private var ytLongDismissedKey: String? = null
    private lateinit var recentHeader: LinearLayout
    private lateinit var filterRow: LinearLayout
    private lateinit var filterScroll: HorizontalScrollView
    private lateinit var aboutTitle: TextView
    private lateinit var aboutBadge: TextView
    private lateinit var aboutCaption: TextView
    private lateinit var quickActions: LinearLayout
    private lateinit var cover: ImageView
    private lateinit var playOverlay: TextView
    private lateinit var card: LinearLayout
    private lateinit var empty: LinearLayout
    private lateinit var emptyTitle: TextView
    private lateinit var emptySubtitle: TextView
    private lateinit var searchClear: TextView
    private lateinit var list: ListView
    private lateinit var pulse: ObjectAnimator
    private var fillAnim: ObjectAnimator? = null
    private lateinit var solidPrimary: Drawable
    private lateinit var solidSuccess: Drawable
    private lateinit var filling: Drawable
    private lateinit var fill: ClipDrawable
    private var qualityPillView: TextView? = null

    private val platformPills = HashMap<Platform, TextView>()
    private val filterChips = HashMap<String, TextView>()
    private var activeFilter = "all"
    private var searchQuery = ""
    private var loading = false
    private var wantedKey: String? = null
    private var savedKey = ""
    private var watching = -1L
    private var activePlatform: Platform? = null
    private var percent = 0
    private var celebrating = false
    private var waiting = false
    private var receiverRegistered = false
    private var lastPasteIsClear = false
    private var animateListBatch = true
    private var listLoaded = false
    private var uiReady = false

    private var downloadConfig = CompressConfig(preset = QualityPreset.ORIGINAL)

    private var jobStage: String? = null
    private var jobDetail: String = ""
    private var jobPercent = 0
    private var jobCancel: AtomicBoolean? = null

    private val debounceLookup = Runnable { lookup() }

    private val poll = object : Runnable {
        override fun run() {
            refresh()
            if (watching != -1L) ui.postDelayed(this, 350)
        }
    }

    private val downloadReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == DownloadManager.ACTION_DOWNLOAD_COMPLETE) {
                ui.post { if (!isFinishing && !isDestroyed && uiReady) refresh() }
            }
        }
    }

    private val adapter = object : BaseAdapter() {
        override fun getCount() = visibleItems.size
        override fun getItem(i: Int): Any = visibleItems[i]
        override fun getItemId(i: Int) = visibleItems[i].id
        override fun getView(i: Int, old: View?, parent: ViewGroup?) = row(visibleItems[i], old, i)
    }

    private fun installCrashRecorder() {
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        if (prev != null && prev.javaClass.name.startsWith("com.grab.")) return
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                val info = "Grab v5.4 | ${Build.MANUFACTURER} ${Build.MODEL} | Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT}) | ${Build.DISPLAY}\nThread: ${thread.name}\n\n" +
                    android.util.Log.getStackTraceString(throwable)
                getSharedPreferences("grab_crash", MODE_PRIVATE).edit()
                    .putString("last_trace", info)
                    .commit()
            } catch (_: Throwable) {}
            prev?.uncaughtException(thread, throwable)
        }
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        if (android.os.Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf("android.permission.POST_NOTIFICATIONS"), 1)
        installCrashRecorder()
        try {
            initUi(state)
            uiReady = true
            val crashPrefs = getSharedPreferences("grab_crash", MODE_PRIVATE)
            val prevCrash = crashPrefs.getString("last_trace", null)
            if (!prevCrash.isNullOrBlank()) {
                crashPrefs.edit().remove("last_trace").apply()
                ui.post {
                    try {
                        AlertDialog.Builder(this)
                            .setTitle("Previous Crash Captured")
                            .setMessage(prevCrash.take(1500))
                            .setPositiveButton("Copy Crash Log") { _, _ ->
                                try {
                                    val cm = getSystemService(CLIPBOARD_SERVICE) as? ClipboardManager
                                    cm?.setPrimaryClip(ClipData.newPlainText("GrabCrash", prevCrash))
                                    Toast.makeText(this, "Copied crash log", Toast.LENGTH_SHORT).show()
                                } catch (_: Exception) {}
                            }
                            .setNegativeButton("Dismiss", null)
                            .show()
                    } catch (_: Throwable) {}
                }
            }
        } catch (t: Throwable) {
            val trace = android.util.Log.getStackTraceString(t)
            val errBox = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(Color.WHITE)
                setPadding(48, 120, 48, 48)
                addView(TextView(this@MainActivity).apply {
                    text = "Grab Startup Error"
                    textSize = 20f
                    setTextColor(Color.BLACK)
                })
                addView(Button(this@MainActivity).apply {
                    text = "Copy Crash Log"
                    setOnClickListener {
                        try {
                            val cm = getSystemService(CLIPBOARD_SERVICE) as? ClipboardManager
                            cm?.setPrimaryClip(ClipData.newPlainText("GrabCrash", trace))
                            Toast.makeText(this@MainActivity, "Copied crash log", Toast.LENGTH_SHORT).show()
                        } catch (_: Exception) {}
                    }
                })
                addView(android.widget.ScrollView(this@MainActivity).apply {
                    addView(TextView(this@MainActivity).apply {
                        text = trace
                        textSize = 11f
                        setTextColor(Color.DKGRAY)
                    })
                })
            }
            setContentView(errBox)
        }
    }

    private fun initUi(state: Bundle?) {
        Palette.init(this)
        thread(name = "Grab-CachePrune") { StreamDownloader.pruneStaleCache(cacheDir) }
        manager = getSystemService(DOWNLOAD_SERVICE) as? DownloadManager
        watching = state?.getLong("watching", -1L) ?: -1L
        activeFilter = state?.getString("filter") ?: "all"
        val restoredInput = state?.getString("input_text").orEmpty()

        contentRoot = column().apply {
            setBackgroundColor(Palette.SURFACE)
            setPadding(dp(20), dp(14), dp(20), 0)
            layoutTransition = Motion.smoothLayoutTransition()
        }

        // Top App Bar — Grab branding + Theme Switcher (Auto/Light/Dark) + Tools + History
        val topBar = line().apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(column().apply {
                addView(text("Grab", 30f, Palette.ON_SURFACE).apply {
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    letterSpacing = -0.03f
                })
                statsChip = text("IG · FB · X · YT · Video Studio", 12f, Palette.ON_SURFACE_VARIANT).apply {
                    fontFeatureSettings = "tnum"
                }
                addView(statsChip)
            }, LinearLayout.LayoutParams(0, -2, 1f))

            addView(tonalPill(Palette.mode.icon, Palette.SURFACE_CONTAINER, Palette.ON_SURFACE) {
                val next = Palette.mode.next()
                Palette.setMode(this@MainActivity, next)
                Toast.makeText(this@MainActivity, "Theme: ${next.label}", Toast.LENGTH_SHORT).show()
                recreate()
            }.apply {
                contentDescription = "Theme: ${Palette.mode.label}"
                minWidth = dp(42)
                setPadding(dp(10), dp(8), dp(10), dp(8))
            }, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(6) })

            addView(tonalPill("Tools", Palette.PRIMARY_CONTAINER, Palette.ON_PRIMARY_CONTAINER) {
                openToolsMenu()
            }, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(6) })

            addView(tonalPill("History", Palette.SURFACE_CONTAINER, Palette.PRIMARY) { history() })
        }
        contentRoot.addView(topBar, LinearLayout.LayoutParams(-1, -2))

        // URL Input Card (M3 Expressive elevated surface with active focus ring)
        input = EditText(this).apply {
            hint = "Paste IG, Facebook, X, or YouTube link"
            setHintTextColor(Palette.ON_SURFACE_VARIANT)
            setTextColor(Palette.ON_SURFACE)
            textSize = 14.5f
            setSingleLine()
            background = null
            setPadding(dp(16), 0, dp(8), 0)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            imeOptions = EditorInfo.IME_ACTION_GO
            setOnEditorActionListener { v, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_DONE) {
                    hideKeyboard(v)
                    currentTarget()?.let { t ->
                        wantedKey = t.cacheKey
                        setBanner("")
                        render()
                        lookup()
                    }
                    true
                } else false
            }
        }
        paste = tonalPill("Paste", Palette.PRIMARY_CONTAINER, Palette.ON_PRIMARY_CONTAINER) {
            if (input.length() > 0) {
                activeExtractor?.cancel()
                loading = false
                wantedKey = null
                input.setText("")
                hideKeyboard(input)
            } else {
                fromClipboard(true)
            }
        }.apply { minWidth = dp(66) }
        val inputCard = line().apply {
            background = SurfaceKit.card(this@MainActivity, radiusDp = 22)
            SurfaceKit.applySoftElevation(this, this@MainActivity, 1)
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(4), dp(8), dp(4))
            addView(input, LinearLayout.LayoutParams(0, dp(52), 1f))
            addView(paste, LinearLayout.LayoutParams(-2, dp(44)))
        }
        input.setOnFocusChangeListener { _, hasFocus ->
            inputCard.background = if (hasFocus) {
                SurfaceKit.roundRect(this@MainActivity, Palette.SURFACE_LOWEST, 22, Palette.PRIMARY, 2)
            } else {
                SurfaceKit.card(this@MainActivity, radiusDp = 22)
            }
        }
        contentRoot.addView(inputCard, margin(-2, 16))

        // Live Platform Indicator Pills (auto-highlight detected platform)
        val platRow = line().apply { gravity = Gravity.CENTER_VERTICAL }
        Platform.values().forEach { p ->
            val pill = text(p.label, 11.5f, Palette.ON_SURFACE_VARIANT).apply {
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setPadding(dp(11), dp(5), dp(11), dp(5))
                background = SurfaceKit.roundRect(this@MainActivity, Palette.SURFACE_LOW, 999, Palette.OUTLINE_VARIANT)
            }
            platformPills[p] = pill
            platRow.addView(pill, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(6) })
        }
        contentRoot.addView(HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(platRow)
        }, margin(-2, 10))

        // Pleasant M3 Expressive Notice (shown ONLY when a YouTube long-form link is detected)
        val warnStroke = if (Palette.isDark) 0x55F59E0B else 0x44D97706
        val warnBadgeBg = if (Palette.isDark) 0x33FDE68A else 0x26B45309
        ytLongIcon = text("!", 14f, Palette.ON_WARN_CONTAINER).apply {
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            gravity = Gravity.CENTER
            background = SurfaceKit.roundRect(this@MainActivity, warnBadgeBg, 999)
        }
        val ytDismiss = text("✕", 12.5f, Palette.ON_WARN_CONTAINER).apply {
            contentDescription = "Dismiss notice"
            gravity = Gravity.CENTER
            alpha = 0.72f
            minWidth = dp(36)
            minHeight = dp(36)
            background = SurfaceKit.ripple(this@MainActivity, Color.TRANSPARENT, 999)
            setOnClickListener {
                ytLongDismissedKey = currentTarget()?.cacheKey
                hideYtLongNotice()
            }
        }
        ytLongNotice = line().apply {
            background = SurfaceKit.roundRect(this@MainActivity, Palette.WARN_CONTAINER, 18, warnStroke, 1)
            SurfaceKit.applySoftElevation(this, this@MainActivity, 1)
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(11), dp(8), dp(11))
            visibility = View.GONE

            addView(ytLongIcon, LinearLayout.LayoutParams(dp(30), dp(30)).apply { rightMargin = dp(11) })
            addView(column().apply {
                addView(text("YouTube Long-Form Restriction", 13f, Palette.ON_WARN_CONTAINER).apply {
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    letterSpacing = -0.01f
                })
                addView(text(
                    "YouTube enforces strict server protection on long-form videos (~90% chance a download may fail). Shorts, Instagram Reels, X, and Facebook (even long videos) work freely.",
                    12f,
                    Palette.ON_WARN_CONTAINER
                ).apply {
                    alpha = 0.90f
                    setLineSpacing(dp(2).toFloat(), 1f)
                }, margin(-2, 2))
            }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(ytDismiss, LinearLayout.LayoutParams(dp(36), dp(36)).apply { leftMargin = dp(4) })
        }
        contentRoot.addView(ytLongNotice, margin(-2, 10))

        // Signature Hand-Grabbing Animation Window (Finding / Downloading / Caught)
        grabWindow = HandGrabWindow(this)
        contentRoot.addView(grabWindow, margin(-2, 12))

        // Preview Card (concentric 24dp outer / 14dp inner cover, animated reveal)
        cover = ImageView(this).apply {
            background = SurfaceKit.roundRect(this@MainActivity, Palette.SURFACE_CONTAINER, 14)
            clipToOutline = true
            scaleType = ImageView.ScaleType.CENTER_CROP
            contentDescription = "Preview media"
        }
        playOverlay = text("▶", 18f, Color.WHITE).apply {
            gravity = Gravity.CENTER
            background = SurfaceKit.roundRect(this@MainActivity, 0x88000000.toInt(), 999)
            visibility = View.GONE
        }
        val coverFrame = FrameLayout(this).apply {
            addView(cover, FrameLayout.LayoutParams(dp(84), dp(116)))
            addView(playOverlay, FrameLayout.LayoutParams(dp(38), dp(38), Gravity.CENTER))
        }
        aboutTitle = text("", 15.5f, Palette.ON_SURFACE).apply {
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            letterSpacing = -0.01f
            setSingleLine()
            ellipsize = TextUtils.TruncateAt.END
        }
        aboutBadge = text("", 10.5f, Palette.ON_PRIMARY_CONTAINER).apply {
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            background = SurfaceKit.roundRect(this@MainActivity, Palette.PRIMARY_CONTAINER, 999)
            setPadding(dp(9), dp(3), dp(9), dp(3))
            fontFeatureSettings = "tnum"
        }
        aboutCaption = text("", 13f, Palette.ON_SURFACE_VARIANT).apply {
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
            setLineSpacing(dp(2).toFloat(), 1f)
        }
        quickActions = line().apply { gravity = Gravity.CENTER_VERTICAL }
        val quickScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(quickActions)
        }
        card = column().apply {
            background = SurfaceKit.card(this@MainActivity, radiusDp = 24)
            SurfaceKit.applySoftElevation(this, this@MainActivity, 1)
            setPadding(dp(14), dp(14), dp(14), dp(12))
            visibility = View.GONE

            val topRow = line().apply {
                addView(coverFrame, LinearLayout.LayoutParams(dp(84), dp(116)))
                addView(column().apply {
                    setPadding(dp(14), 0, 0, 0)
                    addView(aboutBadge, LinearLayout.LayoutParams(-2, -2))
                    addView(aboutTitle, margin(-2, 6))
                    addView(aboutCaption, margin(-2, 4))
                }, LinearLayout.LayoutParams(0, -2, 1f))
            }
            addView(topRow)
            addView(quickScroll, margin(-2, 12))
        }
        contentRoot.addView(card, margin(-2, 12))

        // Primary Full-Pill CTA Button (morphs to 16dp squircle while active)
        solidPrimary = SurfaceKit.primaryCta(this, 999)
        solidSuccess = SurfaceKit.roundRect(this, Palette.TERTIARY, 999)
        fill = ClipDrawable(SurfaceKit.roundRect(this, Palette.PRIMARY_CONTAINER, 16), Gravity.LEFT, ClipDrawable.HORIZONTAL)
        filling = LayerDrawable(arrayOf<Drawable>(SurfaceKit.roundRect(this, Palette.SURFACE_CONTAINER, 16), fill))
        button = Button(this).apply {
            isAllCaps = false
            textSize = 15.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            fontFeatureSettings = "tnum"
            stateListAnimator = null
            minHeight = dp(52)
            Motion.attachPressSpring(this, 0.965f)
        }
        pulse = ObjectAnimator.ofFloat(button, "alpha", 1f, 0.58f).setDuration(550).apply {
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
        }
        contentRoot.addView(button, margin(dp(52), 12))

        // Status / Error Banner
        message = text("", 13f, Palette.ON_ERROR_CONTAINER).apply {
            background = SurfaceKit.roundRect(this@MainActivity, Palette.ERROR_CONTAINER, 14)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            visibility = View.GONE
        }
        contentRoot.addView(message, margin(-2, 10))

        // Saved Library Header + Animated Search toggle
        recentHeader = line().apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(text("Saved Library", 16f, Palette.ON_SURFACE).apply {
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                letterSpacing = -0.01f
            }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(tonalPill("Search", Palette.SURFACE_CONTAINER, Palette.ON_SURFACE_VARIANT) {
                val show = searchWrap.visibility != View.VISIBLE
                searchWrap.visibility = if (show) View.VISIBLE else View.GONE
                if (show) {
                    Motion.glideIn(searchWrap, offsetDp = 8f, durationMs = 260L)
                    searchInput.requestFocus()
                    showKeyboard(searchInput)
                } else {
                    searchInput.setText("")
                    hideKeyboard(searchInput)
                }
            })
        }
        contentRoot.addView(recentHeader, margin(-2, 18))

        searchInput = EditText(this).apply {
            hint = "Filter by @creator, platform, or filename…"
            setHintTextColor(Palette.ON_SURFACE_VARIANT)
            setTextColor(Palette.ON_SURFACE)
            textSize = 14f
            setSingleLine()
            background = null
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            setPadding(dp(14), dp(8), dp(8), dp(8))
            setOnEditorActionListener { v, _, _ -> hideKeyboard(v); true }
        }
        searchClear = text("✕", 14f, Palette.ON_SURFACE_VARIANT).apply {
            contentDescription = "Clear search"
            gravity = Gravity.CENTER
            minWidth = dp(40)
            minHeight = dp(40)
            visibility = View.GONE
            background = SurfaceKit.ripple(this@MainActivity, Color.TRANSPARENT, 999)
            setOnClickListener { searchInput.setText("") }
        }
        searchWrap = line().apply {
            background = SurfaceKit.card(this@MainActivity, radiusDp = 16)
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(0, 0, dp(4), 0)
            addView(searchInput, LinearLayout.LayoutParams(0, dp(46), 1f))
            addView(searchClear, LinearLayout.LayoutParams(dp(40), dp(40)))
        }
        contentRoot.addView(searchWrap, margin(-2, 8))

        // Expressive Shape-Morphing Filter Chips Row
        filterRow = line().apply { gravity = Gravity.CENTER_VERTICAL }
        listOf("all" to "All", "video" to "Videos", "audio" to "Audio", "photo" to "Photos").forEach { (key, label) ->
            val chip = text(label, 12.5f, Palette.ON_SURFACE_VARIANT).apply {
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                fontFeatureSettings = "tnum"
                gravity = Gravity.CENTER
                minHeight = dp(40)
                setPadding(dp(14), dp(8), dp(14), dp(8))
                Motion.attachPressSpring(this, 0.95f)
                setOnClickListener {
                    if (activeFilter != key) {
                        activeFilter = key
                        animateListBatch = true
                        Motion.microPop(this)
                        applyFilters()
                    }
                }
            }
            filterChips[key] = chip
            filterRow.addView(chip, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(8) })
        }
        filterScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(filterRow)
        }
        contentRoot.addView(filterScroll, margin(-2, 10))

        // Empty State
        empty = column().apply {
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(22), dp(24), dp(22))
            val iconRes = resources.getIdentifier("icon_fg", "drawable", packageName)
            if (iconRes != 0) {
                addView(ImageView(context).apply {
                    setImageResource(iconRes)
                    imageTintList = ColorStateList.valueOf(Palette.PRIMARY)
                    background = SurfaceKit.roundRect(context, Palette.PRIMARY_CONTAINER, 28)
                    setPadding(dp(12), dp(12), dp(12), dp(12))
                }, LinearLayout.LayoutParams(dp(76), dp(76)))
            }
            emptyTitle = text("Ready to Grab", 18.5f, Palette.ON_SURFACE).apply {
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                letterSpacing = -0.015f
            }
            addView(emptyTitle, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(16) })
            emptySubtitle = text(
                "Paste any public Instagram, Facebook, X, or YouTube (Shorts & Long) link above, or open Tools to compress & split device videos.",
                13.5f,
                Palette.ON_SURFACE_VARIANT
            ).apply {
                gravity = Gravity.CENTER
                setLineSpacing(dp(3).toFloat(), 1f)
            }
            addView(emptySubtitle, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(8) })
        }
        contentRoot.addView(empty, LinearLayout.LayoutParams(-1, 0, 1f))

        list = ListView(this).apply {
            divider = null
            dividerHeight = dp(10)
            isVerticalScrollBarEnabled = false
            clipToPadding = false
            setPadding(0, dp(8), 0, dp(24))
            adapter = this@MainActivity.adapter
        }
        contentRoot.addView(list, LinearLayout.LayoutParams(-1, 0, 1f))

        val devCredit = text("Dev by Yatharth-2006 · GitHub ↗", 12f, Palette.ON_SURFACE_VARIANT).apply {
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            gravity = Gravity.CENTER
            minHeight = dp(36)
            setPadding(dp(14), dp(6), dp(14), dp(6))
            background = SurfaceKit.ripple(this@MainActivity, Color.TRANSPARENT, 999)
            Motion.attachPressSpring(this, 0.96f)
            setOnClickListener { openDevGithub() }
        }
        contentRoot.addView(devCredit, LinearLayout.LayoutParams(-2, -2).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            topMargin = dp(4)
            bottomMargin = dp(6)
        })

        contentRoot.setOnApplyWindowInsetsListener { v, insets ->
            if (Build.VERSION.SDK_INT >= 30) {
                val bars = insets.getInsets(
                    WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime()
                )
                v.setPadding(dp(20) + bars.left, bars.top + dp(14), dp(20) + bars.right, bars.bottom)
            } else {
                @Suppress("DEPRECATION")
                v.setPadding(dp(20), insets.systemWindowInsetTop + dp(14), dp(20), insets.systemWindowInsetBottom)
            }
            insets
        }
        setContentView(contentRoot)
        Palette.applyWindowTheme(this)

        if (state == null) {
            Motion.glideIn(topBar, delayMs = 0L, offsetDp = 10f, durationMs = 360L)
            Motion.glideIn(inputCard, delayMs = 45L, offsetDp = 12f, durationMs = 400L)
            Motion.glideIn(button, delayMs = 90L, offsetDp = 12f, durationMs = 400L)
            Motion.glideIn(empty, delayMs = 135L, offsetDp = 14f, durationMs = 420L)
        }

        button.setOnClickListener {
            when {
                jobStage != null -> {
                    jobCancel?.set(true)
                    Toast.makeText(this, "Cancelling…", Toast.LENGTH_SHORT).show()
                }
                watching != -1L -> {
                    try { manager?.remove(watching) } catch (_: Exception) {}
                    watching = -1L
                    render()
                }
                else -> {
                    hideKeyboard(input)
                    val t = currentTarget() ?: return@setOnClickListener
                    wantedKey = t.cacheKey
                    setBanner("")
                    render()
                    lookup()
                }
            }
        }
        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(e: Editable?) {
                setBanner("")
                wantedKey = null
                val t = currentTarget()
                updatePlatformPills(t?.platform)
                updateYtLongNotice(t)
                preview()
                render()
                ui.removeCallbacks(debounceLookup)
                if (t != null) ui.postDelayed(debounceLookup, 220)
            }
        })
        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(e: Editable?) {
                searchQuery = e?.toString().orEmpty().trim().lowercase()
                searchClear.visibility = if (searchQuery.isNotEmpty()) View.VISIBLE else View.GONE
                applyFilters()
            }
        })

        try {
            val filter = IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE)
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(downloadReceiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                registerReceiver(downloadReceiver, filter)
            }
            receiverRegistered = true
        } catch (_: Exception) {}

        if (restoredInput.isNotEmpty()) input.setText(restoredInput)
        render()
        if (state == null) shared(intent)
    }

    private fun currentTarget(): MediaTarget? = parseMediaTarget(input.text?.toString())

    private fun updatePlatformPills(detected: Platform?) {
        platformPills.forEach { (p, tv) ->
            val active = p == detected
            tv.setTextColor(if (active) Palette.platformFg(p) else Palette.ON_SURFACE_VARIANT)
            tv.background = if (active) {
                SurfaceKit.roundRect(this, Palette.platformBg(p), 12)
            } else {
                SurfaceKit.roundRect(this, Palette.SURFACE_LOW, 999, Palette.OUTLINE_VARIANT)
            }
            if (active) Motion.microPop(tv)
        }
    }

    private fun updateYtLongNotice(target: MediaTarget?) {
        val isYtLong = target != null && target.platform == Platform.YOUTUBE && !target.isShort
        if (!isYtLong) {
            ytLongShownKey = null
            ytLongDismissedKey = null
            hideYtLongNotice()
            return
        }
        val key = target!!.cacheKey
        if (key == ytLongDismissedKey) return
        if (ytLongNotice.visibility == View.VISIBLE && ytLongShownKey == key) return
        ytLongShownKey = key
        ytLongNotice.animate().cancel()
        ytLongNotice.visibility = View.VISIBLE
        ytLongNotice.alpha = 0f
        ytLongNotice.translationY = -dp(10).toFloat()
        ytLongNotice.scaleX = 0.96f
        ytLongNotice.scaleY = 0.96f
        ytLongNotice.animate()
            .alpha(1f)
            .translationY(0f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(380L)
            .setInterpolator(Motion.spatialSpring)
            .withEndAction {
                Motion.microPop(ytLongIcon)
            }
            .start()
        ytLongNotice.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
    }

    private fun hideYtLongNotice() {
        if (ytLongNotice.visibility != View.VISIBLE) return
        ytLongNotice.animate().cancel()
        ytLongNotice.animate()
            .alpha(0f)
            .translationY(-dp(8).toFloat())
            .scaleX(0.97f)
            .scaleY(0.97f)
            .setDuration(190L)
            .setInterpolator(Motion.crispEffects)
            .withEndAction {
                if (ytLongShownKey == null || ytLongShownKey == ytLongDismissedKey) {
                    ytLongNotice.visibility = View.GONE
                }
            }
            .start()
    }

    private fun setBanner(msg: String, isError: Boolean = true) {
        if (msg.isBlank()) {
            message.visibility = View.GONE
            message.text = ""
        } else {
            val wasHidden = message.visibility != View.VISIBLE
            message.text = msg
            message.setTextColor(if (isError) Palette.ON_ERROR_CONTAINER else Palette.ON_SURFACE_VARIANT)
            message.background = SurfaceKit.roundRect(
                this,
                if (isError) Palette.ERROR_CONTAINER else Palette.SURFACE_CONTAINER,
                14
            )
            message.visibility = View.VISIBLE
            if (wasHidden) Motion.glideIn(message, offsetDp = 8f, durationMs = 260L)
        }
    }

    private fun openToolsMenu() {
        if (jobStage != null) {
            Toast.makeText(this, "Finish or cancel the active job first.", Toast.LENGTH_SHORT).show()
            return
        }
        val labels = listOf(
            "Compress any device video (Hardware GPU)",
            "Split / Trim any device video (Lossless)",
            "Extract lossless audio (M4A) from video",
            "Default download quality · ${downloadConfig.pillLabel()}",
            "Dev by Yatharth-2006 · GitHub ↗"
        )
        sheet("Video Studio", labels, subtitle = "Hardware-accelerated compression & lossless splitting") { i ->
            when (i) {
                0 -> pickDeviceVideo(REQ_PICK_COMPRESS)
                1 -> pickDeviceVideo(REQ_PICK_SPLIT)
                2 -> pickDeviceVideo(REQ_PICK_AUDIO)
                3 -> showCompressDialog(
                    title = "Download Quality",
                    subtitle = "Default is Original (Best quality). Pick a compressed preset to shrink progressive videos while downloading.",
                    initial = downloadConfig,
                    allowOriginal = true,
                    actionLabel = "Apply"
                ) { cfg ->
                    downloadConfig = cfg
                    updateQualityPill()
                    render()
                    Toast.makeText(this, "Download quality: ${cfg.pillLabel()}", Toast.LENGTH_SHORT).show()
                }
                4 -> openDevGithub()
            }
        }
    }

    private fun openDevGithub() {
        launch(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/Yatharth-2006")))
    }

    private fun pickDeviceVideo(reqCode: Int) {
        try {
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "video/*"
            }
            @Suppress("DEPRECATION")
            startActivityForResult(intent, reqCode)
        } catch (_: Exception) {
            setBanner("Could not open video picker on this device.")
        }
    }

    @Deprecated("Legacy Activity result")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        when (requestCode) {
            REQ_PICK_COMPRESS -> openLocalCompressFlow(uri, null)
            REQ_PICK_SPLIT -> openLocalSplitFlow(uri, null)
            REQ_PICK_AUDIO -> runLocalAudioExtract(uri, null)
        }
    }

    private fun lookup() {
        val target = currentTarget() ?: return
        val key = target.cacheKey
        activePlatform = target.platform
        if (found.containsKey(key)) {
            preview()
            if (key == wantedKey) choose(target)
            return
        }
        activeExtractor?.cancel()
        loading = true
        render()
        activeExtractor = Extractor(this, target) { item, error ->
            loading = false
            activeExtractor = null
            if (item != null) {
                val post = Post(item, target.platform)
                found[key] = post
                Library.add(
                    this,
                    "links",
                    JSONObject()
                        .put("id", key)
                        .put("platform", target.platform.id)
                        .put("url", target.canonicalUrl())
                        .put("user", post.user)
                        .put("time", System.currentTimeMillis())
                )
                if (key == currentTarget()?.cacheKey) {
                    preview()
                    if (key == wantedKey) choose(target) else render()
                }
            } else if (key == currentTarget()?.cacheKey) {
                wantedKey = null
                setBanner(error.ifBlank { "Could not load this ${target.platform.label} link." })
                render()
            }
        }
    }

    private fun updateQualityPill() {
        qualityPillView?.let {
            it.text = "Quality: ${downloadConfig.pillLabel()} ▾"
            Motion.microPop(it)
        }
    }

    private fun preview() {
        val target = currentTarget()
        val key = target?.cacheKey
        val post = key?.let { found[it] }
        val wasHidden = card.visibility != View.VISIBLE
        card.visibility = if (post == null) View.GONE else View.VISIBLE
        if (post == null || target == null || key == card.tag) return
        card.tag = key
        if (wasHidden) Motion.glideIn(card, offsetDp = 14f, durationMs = 360L)

        aboutTitle.text = if (post.platform == Platform.YOUTUBE) post.user else "@${post.user}"
        aboutBadge.text = post.typeBadge
        aboutBadge.setTextColor(Palette.platformFg(post.platform))
        aboutBadge.background = SurfaceKit.roundRect(this, Palette.platformBg(post.platform), 999)
        aboutCaption.text = post.caption.ifBlank { "No caption" }
        playOverlay.visibility = if (post.variants.any { it.kind == StreamKind.PROGRESSIVE }) View.VISIBLE else View.GONE

        cover.setImageBitmap(null)
        cover.setOnClickListener {
            post.variants.firstOrNull { it.kind == StreamKind.PROGRESSIVE }?.let {
                launch(
                    Intent(this, PlayerActivity::class.java)
                        .setData(Uri.parse(it.url))
                        .putExtra("title", aboutTitle.text.toString())
                )
            }
        }

        quickActions.removeAllViews()
        qualityPillView = null
        var pillIdx = 0
        fun addAnimatedPill(v: View, rightSpace: Boolean = true) {
            quickActions.addView(v, LinearLayout.LayoutParams(-2, -2).apply {
                if (rightSpace) rightMargin = dp(8)
            })
            Motion.glideIn(v, delayMs = 40L + pillIdx * 32L, offsetDp = 8f, durationMs = 280L)
            pillIdx++
        }

        val baseName = "Grab_${post.platform.id}_${post.safeUserSlug}_${target.id.take(16)}"

        if (post.variants.isNotEmpty()) {
            val qPill = tonalPill("Quality: ${downloadConfig.pillLabel()} ▾", Palette.PRIMARY_CONTAINER, Palette.ON_PRIMARY_CONTAINER) {
                showCompressDialog(
                    title = "Download Quality",
                    subtitle = "Original (Best) is default. Choose a preset or Target MB to compress progressive videos.",
                    initial = downloadConfig,
                    allowOriginal = true,
                    actionLabel = "Use Quality"
                ) { cfg ->
                    downloadConfig = cfg
                    updateQualityPill()
                    render()
                }
            }
            qualityPillView = qPill
            addAnimatedPill(qPill)
        }

        if (post.directAudioUrl.isNotEmpty() || post.variants.any { it.kind == StreamKind.PROGRESSIVE }) {
            addAnimatedPill(tonalPill("Audio M4A", Palette.SECONDARY_CONTAINER, Palette.ON_SECONDARY_CONTAINER) {
                savedKey = key!!
                activePlatform = post.platform
                if (post.directAudioUrl.isNotEmpty()) {
                    directAudio(post.directAudioUrl, "$baseName.m4a", post.streamUserAgent, post.streamReferer)
                } else {
                    val prog = post.variants.last { it.kind == StreamKind.PROGRESSIVE }
                    audio(prog.url, "$baseName.m4a")
                }
            })
        }

        if (post.caption.isNotEmpty()) {
            addAnimatedPill(tonalPill("Copy caption", Palette.SURFACE_CONTAINER, Palette.ON_SURFACE) {
                copyText(post.caption, "Caption copied")
            })
        }
        if (post.cover.isNotEmpty()) {
            addAnimatedPill(tonalPill("Cover JPG", Palette.SURFACE_CONTAINER, Palette.ON_SURFACE) {
                savedKey = key!!
                activePlatform = post.platform
                startProgressiveJob(post.cover, "$baseName.jpg", "image/jpeg", post.streamUserAgent, post.streamReferer)
            }, rightSpace = false)
        }

        if (post.cover.isNotEmpty() && !netPool.isShutdown) {
            netPool.execute {
                try {
                    val opts = BitmapFactory.Options().apply { inSampleSize = 2 }
                    val image = connect(post.cover, UA, 6000, 10000).inputStream.use {
                        BitmapFactory.decodeStream(it, null, opts)
                    }
                    ui.post {
                        if (key == card.tag && image != null) {
                            cover.setImageBitmap(image)
                            Motion.revealImage(cover)
                        }
                    }
                } catch (_: Exception) {}
            }
        }
    }

    private fun choose(target: MediaTarget) {
        wantedKey = null
        render()
        val post = found[target.cacheKey] ?: return
        activePlatform = post.platform
        val base = "Grab_${post.platform.id}_${post.safeUserSlug}_${target.id.take(16)}"

        if (post.isCarousel) {
            val labels = ArrayList<String>()
            labels.add("Grab all ${post.slides.size} items (Best quality)")
            post.slides.forEachIndexed { idx, slide ->
                val kind = if (slide.isVideo) "Video (${slide.bestLabel})" else "Photo (JPG)"
                labels.add("Slide ${idx + 1} · $kind")
            }
            sheet("Choose media to grab", labels) { i ->
                savedKey = target.cacheKey
                if (i == 0) {
                    var count = 0
                    post.slides.forEachIndexed { idx, slide ->
                        val v = slide.variants.firstOrNull()
                        if (v != null && v.kind == StreamKind.PROGRESSIVE) {
                            enqueue(v.url, "${base}_${idx + 1}.mp4")
                            count++
                        } else if (slide.cover.isNotEmpty()) {
                            enqueue(slide.cover, "${base}_${idx + 1}.jpg")
                            count++
                        }
                    }
                    if (count > 0) Toast.makeText(this, "Queued $count items", Toast.LENGTH_SHORT).show()
                } else {
                    val slide = post.slides[i - 1]
                    val v = slide.variants.firstOrNull()
                    if (v != null) {
                        downloadVariant(v, "${base}_$i.mp4", post.isLongForm)
                    } else if (slide.cover.isNotEmpty()) {
                        enqueue(slide.cover, "${base}_$i.jpg")
                    }
                }
            }
            return
        }

        val options = ArrayList<String>()
        val actions = ArrayList<() -> Unit>()

        post.variants.forEachIndexed { idx, v ->
            val sizeTag = if (v.estimatedBytes > 0) " · ~${Formatter.formatShortFileSize(this, v.estimatedBytes)}" else ""
            val kindTag = when (v.kind) {
                StreamKind.SPLIT_DASH -> " (Lossless Mux)"
                StreamKind.HLS -> " (HLS Stream)"
                StreamKind.PROGRESSIVE -> if (idx == 0) " · Best" else ""
            }
            options.add("Video · ${v.label}$kindTag$sizeTag")
            actions.add {
                savedKey = target.cacheKey
                downloadVariant(v, "${base}_${v.label}.mp4", post.isLongForm, post.variants.filter { it !== v })
            }
        }

        if (post.directAudioUrl.isNotEmpty() || post.variants.any { it.kind == StreamKind.PROGRESSIVE }) {
            options.add("Audio only (Lossless M4A)")
            actions.add {
                savedKey = target.cacheKey
                if (post.directAudioUrl.isNotEmpty()) {
                    directAudio(post.directAudioUrl, "$base.m4a", post.streamUserAgent, post.streamReferer)
                } else {
                    val av = post.variants.last { it.kind == StreamKind.PROGRESSIVE }
                    audio(av.url, "$base.m4a", av.userAgent, av.referer)
                }
            }
        }
        if (post.cover.isNotEmpty()) {
            options.add("Cover / Thumbnail (JPG)")
            actions.add {
                savedKey = target.cacheKey
                startProgressiveJob(post.cover, "$base.jpg", "image/jpeg", post.streamUserAgent, post.streamReferer)
            }
        }
        if (options.isEmpty()) {
            setBanner("Nothing downloadable found in this link.")
            return
        }
        sheet("Grab · ${post.platform.label}", options, subtitle = post.typeBadge) { i -> actions[i]() }
    }

    private fun downloadVariant(
        v: VideoVariant,
        fileName: String,
        isLongForm: Boolean,
        fallbacks: List<VideoVariant> = emptyList()
    ) {
        when (v.kind) {
            StreamKind.PROGRESSIVE -> {
                if (downloadConfig.preset == QualityPreset.ORIGINAL || isLongForm) {
                    startProgressiveJob(v.url, fileName, mime(fileName), v.userAgent, v.referer)
                } else {
                    startDownloadAndCompress(v.url, fileName, downloadConfig)
                }
            }
            StreamKind.SPLIT_DASH -> startSplitDashJob(v, fileName, fallbacks)
            StreamKind.HLS -> startHlsJob(v.url, fileName, v.userAgent, v.referer)
        }
    }

    private fun startProgressiveJob(
        url: String,
        fileName: String,
        mimeType: String,
        userAgent: String = UA,
        referer: String = ""
    ) {
        if (jobStage != null) return
        val cancel = AtomicBoolean(false)
        jobCancel = cancel
        jobStage = "Grabbing media"
        jobDetail = "Connecting to stream…"
        DownloadKeepService.start(applicationContext, "Downloading media…")
        jobPercent = 0
        fill.level = 0
        setBanner("")
        render()
        thread(name = "Grab-Prog") {
            try {
                StreamDownloader.downloadProgressive(
                    applicationContext,
                    url,
                    fileName,
                    mimeType,
                    userAgent,
                    referer,
                    cancel
                ) { p, stage, detail ->
                    ui.post {
                        jobStage = stage
                        jobDetail = detail
                        jobPercent = p
                        animateFill(p)
                        render()
                    }
                }
                ui.post {
                    finishJob()
                    animateListBatch = true
                    refresh()
                    celebrate("Saved to Downloads/Grab ✓")
                }
            } catch (_: InterruptedException) {
                ui.post { finishJob(); setBanner("Download cancelled.", isError = false); render() }
            } catch (e: Exception) {
                ui.post { finishJob(); setBanner("Download failed: ${e.message ?: "stream error"}"); render() }
            }
        }
    }

    private fun startSplitDashJob(v: VideoVariant, fileName: String, fallbacks: List<VideoVariant> = emptyList()) {
        if (jobStage != null) return
        val cancel = AtomicBoolean(false)
        jobCancel = cancel
        jobStage = "Downloading video"
        jobPercent = 0
        DownloadKeepService.start(applicationContext, "Downloading video…")
        fill.level = 0
        setBanner("")
        render()

        thread(name = "Grab-DASH") {
            val cb: (Int, String, String) -> Unit = { p, stage, detail ->
                ui.post {
                    jobStage = stage
                    jobDetail = detail
                    jobPercent = p
                    animateFill(p)
                    render()
                }
            }
            var finalLabel = v.label
            var lastErr: Exception? = null
            try {
                try {
                    StreamDownloader.downloadSplitDash(applicationContext, v, fileName, cancel, cb)
                    lastErr = null
                } catch (ie: InterruptedException) {
                    throw ie
                } catch (e: Exception) {
                    lastErr = e
                    // Automatically try HLS or Progressive fallback streams if primary DASH track fails
                    val altList = fallbacks.filter { it.kind != StreamKind.SPLIT_DASH } +
                        fallbacks.filter { it.kind == StreamKind.SPLIT_DASH && it.height < v.height }.take(1)
                    for (alt in altList) {
                        if (cancel.get()) throw InterruptedException("Cancelled")
                        ui.post {
                            jobStage = "Switching stream"
                            jobDetail = "Trying ${alt.label} fallback…"
                            jobPercent = 2
                            render()
                        }
                        try {
                            when (alt.kind) {
                                StreamKind.HLS -> StreamDownloader.downloadHls(applicationContext, alt.url, fileName, cancel, alt.userAgent, alt.referer, cb)
                                StreamKind.PROGRESSIVE -> StreamDownloader.downloadProgressive(applicationContext, alt.url, fileName, mime(fileName), alt.userAgent, alt.referer, cancel, cb)
                                StreamKind.SPLIT_DASH -> StreamDownloader.downloadSplitDash(applicationContext, alt, fileName, cancel, cb)
                            }
                            finalLabel = alt.label
                            lastErr = null
                            break
                        } catch (ie: InterruptedException) {
                            throw ie
                        } catch (altErr: Exception) {
                            lastErr = altErr
                        }
                    }
                }
                if (lastErr != null) throw lastErr
                ui.post {
                    finishJob()
                    animateListBatch = true
                    refresh()
                    celebrate("Grabbed $finalLabel MP4 ✓")
                }
            } catch (_: InterruptedException) {
                ui.post { finishJob(); setBanner("Download cancelled.", isError = false); render() }
            } catch (e: Exception) {
                ui.post { finishJob(); setBanner("Download failed: ${e.message ?: "stream error"}"); render() }
            }
        }
    }

    private fun startHlsJob(playlistUrl: String, fileName: String, userAgent: String = UA, referer: String = "") {
        if (jobStage != null) return
        val cancel = AtomicBoolean(false)
        jobCancel = cancel
        jobStage = "Downloading stream"
        jobPercent = 0
        DownloadKeepService.start(applicationContext, "Downloading stream…")
        fill.level = 0
        setBanner("")
        render()

        thread(name = "Grab-HLS") {
            try {
                StreamDownloader.downloadHls(applicationContext, playlistUrl, fileName, cancel, userAgent, referer) { p, stage, detail ->
                    ui.post {
                        jobStage = stage
                        jobDetail = detail
                        jobPercent = p
                        animateFill(p)
                        render()
                    }
                }
                ui.post {
                    finishJob()
                    animateListBatch = true
                    refresh()
                    celebrate("Grabbed HD stream ✓")
                }
            } catch (_: InterruptedException) {
                ui.post { finishJob(); setBanner("Download cancelled.", isError = false); render() }
            } catch (e: Exception) {
                ui.post { finishJob(); setBanner("Stream failed: ${e.message ?: "playlist error"}"); render() }
            }
        }
    }

    private fun directAudio(url: String, name: String, userAgent: String = UA, referer: String = "") {
        if (jobStage != null) return
        val cancel = AtomicBoolean(false)
        jobCancel = cancel
        jobStage = "Grabbing audio"
        jobPercent = 0
        fill.level = 0
        setBanner("")
        render()

        thread(name = "Grab-DirectAudio") {
            try {
                StreamDownloader.downloadDirectAudio(applicationContext, url, name, cancel, userAgent, referer) { p, detail ->
                    ui.post {
                        jobDetail = detail
                        jobPercent = p
                        animateFill(p)
                        render()
                    }
                }
                ui.post {
                    finishJob()
                    animateListBatch = true
                    refresh()
                    celebrate("Lossless audio saved ✓")
                }
            } catch (_: InterruptedException) {
                ui.post { finishJob(); setBanner("Cancelled.", isError = false); render() }
            } catch (e: Exception) {
                ui.post { finishJob(); setBanner("Audio failed: ${e.message ?: "stream error"}"); render() }
            }
        }
    }

    private fun showCompressDialog(
        title: String,
        subtitle: String,
        initial: CompressConfig,
        allowOriginal: Boolean,
        actionLabel: String,
        onConfirm: (CompressConfig) -> Unit
    ) {
        val presets = if (allowOriginal) QualityPreset.values().toList() else QualityPreset.values().filter { it != QualityPreset.ORIGINAL }
        var selectedPreset = if (!allowOriginal && initial.preset == QualityPreset.ORIGINAL) QualityPreset.BALANCED_720P else initial.preset
        var targetMb = initial.targetMb
        var useHevc = initial.useHevc && hevcSupported
        var keepAudio = initial.keepAudio

        val body = column().apply { layoutTransition = Motion.smoothLayoutTransition() }
        body.addView(text(subtitle, 13f, Palette.ON_SURFACE_VARIANT))

        val presetViews = HashMap<QualityPreset, LinearLayout>()
        val targetBox = column().apply {
            background = SurfaceKit.roundRect(this@MainActivity, Palette.SURFACE_LOW, 16)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            visibility = if (selectedPreset == QualityPreset.TARGET_MB) View.VISIBLE else View.GONE
        }
        val mbInput = EditText(this).apply {
            hint = "Target MB (e.g. 8.4)"
            setText(formatMbValue(targetMb))
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setTextColor(Palette.ON_SURFACE)
            setHintTextColor(Palette.ON_SURFACE_VARIANT)
            textSize = 14f
            background = SurfaceKit.roundRect(this@MainActivity, Palette.SURFACE_LOWEST, 12, Palette.OUTLINE_VARIANT)
            setPadding(dp(12), dp(9), dp(12), dp(9))
        }
        val quickMbRow = line().apply { gravity = Gravity.CENTER_VERTICAL }
        listOf("8.4 MB" to 8.4f, "9.5 MB Discord" to 9.5f, "15 MB WhatsApp" to 15f, "25 MB Email" to 25f).forEach { (lbl, v) ->
            quickMbRow.addView(
                tonalPill(lbl, Palette.PRIMARY_CONTAINER, Palette.ON_PRIMARY_CONTAINER) {
                    targetMb = v; mbInput.setText(formatMbValue(v))
                },
                LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(6) }
            )
        }
        targetBox.addView(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(quickMbRow) }, margin(-2, 4))
        targetBox.addView(mbInput, margin(-2, 8))

        fun refreshPresetCards() {
            presetViews.forEach { (preset, cardView) ->
                val isSel = preset == selectedPreset
                cardView.background = if (isSel) {
                    SurfaceKit.roundRect(this, Palette.PRIMARY_CONTAINER, 16, Palette.PRIMARY, 1)
                } else {
                    SurfaceKit.roundRect(this, Palette.SURFACE_LOW, 16, Palette.OUTLINE_VARIANT, 1)
                }
                (cardView.getChildAt(0) as? TextView)?.setTextColor(if (isSel) Palette.ON_PRIMARY_CONTAINER else Palette.ON_SURFACE)
            }
            targetBox.visibility = if (selectedPreset == QualityPreset.TARGET_MB) View.VISIBLE else View.GONE
        }

        presets.forEachIndexed { idx, preset ->
            val rowCard = column().apply {
                setPadding(dp(14), dp(11), dp(14), dp(11))
                addView(text(preset.title, 14f, Palette.ON_SURFACE).apply { typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL) })
                addView(text(preset.subtitle, 12f, Palette.ON_SURFACE_VARIANT))
                Motion.attachPressSpring(this, 0.975f)
                setOnClickListener { selectedPreset = preset; Motion.microPop(this); refreshPresetCards() }
            }
            presetViews[preset] = rowCard
            body.addView(rowCard, margin(-2, 8))
            Motion.glideIn(rowCard, delayMs = 35L + idx * 22L, offsetDp = 8f, durationMs = 280L)
        }
        body.addView(targetBox, margin(-2, 8))

        body.addView(CheckBox(this).apply {
            text = "Keep lossless original audio (0% audio loss)"
            isChecked = keepAudio
            setTextColor(Palette.ON_SURFACE)
            textSize = 13f
            setOnCheckedChangeListener { _, checked -> keepAudio = checked }
        }, margin(-2, 10))

        if (hevcSupported) {
            body.addView(CheckBox(this).apply {
                text = "Use H.265 / HEVC encoder (~30% smaller files)"
                isChecked = useHevc
                setTextColor(Palette.ON_SURFACE)
                textSize = 13f
                setOnCheckedChangeListener { _, checked -> useHevc = checked }
            }, margin(-2, 2))
        }
        refreshPresetCards()

        SurfaceKit.showCustomModal(this, title, body, actionLabel) {
            val parsedMb = mbInput.text?.toString()?.toFloatOrNull()
            if (parsedMb != null && parsedMb >= 0.5f) targetMb = parsedMb
            onConfirm(CompressConfig(selectedPreset, targetMb.coerceIn(0.5f, 4000f), useHevc, keepAudio))
        }
    }

    private fun showSplitDialog(info: VideoInfo, onConfirm: (SplitConfig) -> Unit) {
        var mode = SplitMode.BY_SIZE_MB
        val durSec = (info.durationMs / 1000f).coerceAtLeast(1f)
        val sizeStr = if (info.sizeBytes > 0) Formatter.formatShortFileSize(this, info.sizeBytes) else "Unknown size"

        val body = column().apply { layoutTransition = Motion.smoothLayoutTransition() }
        body.addView(
            text("${info.displayWidth}×${info.displayHeight} · ${formatDurationShort(info.durationMs)} · $sizeStr\nLossless keyframe stream copy (0% quality loss).", 12.5f, Palette.ON_SURFACE_VARIANT)
                .apply { fontFeatureSettings = "tnum" }
        )

        val modeRow = line().apply { gravity = Gravity.CENTER_VERTICAL }
        val modeChips = HashMap<SplitMode, TextView>()
        val paramLabel = text("", 13.5f, Palette.ON_SURFACE).apply { typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL) }
        val quickRow = line().apply { gravity = Gravity.CENTER_VERTICAL }
        val singleInput = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setTextColor(Palette.ON_SURFACE)
            setHintTextColor(Palette.ON_SURFACE_VARIANT)
            textSize = 14f
            background = SurfaceKit.roundRect(this@MainActivity, Palette.SURFACE_LOWEST, 12, Palette.OUTLINE_VARIANT)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        val trimRow = line().apply { gravity = Gravity.CENTER_VERTICAL; visibility = View.GONE }
        val startInput = EditText(this).apply {
            hint = "Start (sec)"; setText("0")
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setTextColor(Palette.ON_SURFACE); textSize = 14f
            background = SurfaceKit.roundRect(this@MainActivity, Palette.SURFACE_LOWEST, 12, Palette.OUTLINE_VARIANT)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        val endInput = EditText(this).apply {
            hint = "End (sec)"; setText(formatMbValue(durSec))
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setTextColor(Palette.ON_SURFACE); textSize = 14f
            background = SurfaceKit.roundRect(this@MainActivity, Palette.SURFACE_LOWEST, 12, Palette.OUTLINE_VARIANT)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        trimRow.addView(startInput, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(8) })
        trimRow.addView(endInput, LinearLayout.LayoutParams(0, -2, 1f))

        fun renderMode() {
            modeChips.forEach { (m, tv) ->
                val sel = m == mode
                tv.setTextColor(if (sel) Palette.ON_PRIMARY_CONTAINER else Palette.ON_SURFACE_VARIANT)
                tv.background = if (sel) SurfaceKit.roundRect(this, Palette.PRIMARY_CONTAINER, 12)
                else SurfaceKit.roundRect(this, Palette.SURFACE_LOW, 999, Palette.OUTLINE_VARIANT)
            }
            quickRow.removeAllViews()
            when (mode) {
                SplitMode.BY_SIZE_MB -> {
                    paramLabel.text = "Max size per part (MB)"; singleInput.visibility = View.VISIBLE; trimRow.visibility = View.GONE; singleInput.setText("15")
                    listOf("8.4 MB" to "8.4", "15 MB WhatsApp" to "15", "25 MB" to "25", "50 MB" to "50").forEach { (lbl, v) ->
                        quickRow.addView(tonalPill(lbl, Palette.SURFACE_CONTAINER, Palette.ON_SURFACE) { singleInput.setText(v) }, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(6) })
                    }
                }
                SplitMode.BY_DURATION_SEC -> {
                    paramLabel.text = "Segment duration (seconds)"; singleInput.visibility = View.VISIBLE; trimRow.visibility = View.GONE; singleInput.setText("30")
                    listOf("15s Story" to "15", "30s Status" to "30", "60s Reel" to "60").forEach { (lbl, v) ->
                        quickRow.addView(tonalPill(lbl, Palette.SURFACE_CONTAINER, Palette.ON_SURFACE) { singleInput.setText(v) }, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(6) })
                    }
                }
                SplitMode.BY_PARTS -> {
                    paramLabel.text = "Number of equal parts (2–20)"; singleInput.visibility = View.VISIBLE; trimRow.visibility = View.GONE; singleInput.setText("2")
                    listOf("2 parts" to "2", "3 parts" to "3", "4 parts" to "4", "6 parts" to "6").forEach { (lbl, v) ->
                        quickRow.addView(tonalPill(lbl, Palette.SURFACE_CONTAINER, Palette.ON_SURFACE) { singleInput.setText(v) }, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(6) })
                    }
                }
                SplitMode.TRIM_RANGE -> {
                    paramLabel.text = "Trim range in seconds (0 to ${formatMbValue(durSec)}s)"; singleInput.visibility = View.GONE; trimRow.visibility = View.VISIBLE
                }
            }
        }

        listOf(SplitMode.BY_SIZE_MB to "By Size (MB)", SplitMode.BY_DURATION_SEC to "By Duration", SplitMode.BY_PARTS to "Equal Parts", SplitMode.TRIM_RANGE to "Trim")
            .forEach { (m, lbl) ->
                val chip = text(lbl, 12f, Palette.ON_SURFACE_VARIANT).apply {
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    setPadding(dp(12), dp(8), dp(12), dp(8))
                    Motion.attachPressSpring(this, 0.95f)
                    setOnClickListener { mode = m; Motion.microPop(this); renderMode() }
                }
                modeChips[m] = chip
                modeRow.addView(chip, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(6) })
            }

        body.addView(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(modeRow) }, margin(-2, 12))
        body.addView(paramLabel, margin(-2, 12))
        body.addView(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(quickRow) }, margin(-2, 8))
        body.addView(singleInput, margin(-2, 8))
        body.addView(trimRow, margin(-2, 8))
        renderMode()

        SurfaceKit.showCustomModal(this, "Split / Trim Video", body, "Start") {
            val v = singleInput.text?.toString()?.toFloatOrNull() ?: 15f
            val cfg = when (mode) {
                SplitMode.BY_SIZE_MB -> SplitConfig(mode, maxSizeMb = v.coerceIn(1f, 2000f))
                SplitMode.BY_DURATION_SEC -> SplitConfig(mode, segmentDurationSec = v.coerceIn(2f, 3600f))
                SplitMode.BY_PARTS -> SplitConfig(mode, partCount = v.toInt().coerceIn(2, 20))
                SplitMode.TRIM_RANGE -> SplitConfig(
                    mode,
                    trimStartSec = (startInput.text?.toString()?.toFloatOrNull() ?: 0f).coerceAtLeast(0f),
                    trimEndSec = (endInput.text?.toString()?.toFloatOrNull() ?: durSec).coerceAtLeast(1f)
                )
            }
            onConfirm(cfg)
        }
    }

    private fun openLocalCompressFlow(uri: Uri, knownName: String?) {
        val info = probeVideoInfo(this, uri, knownName ?: "Grab_video.mp4")
        val sizeStr = if (info.sizeBytes > 0) Formatter.formatShortFileSize(this, info.sizeBytes) else ""
        val longWarn = if (info.durationMs > 600_000L) "\nNote: Long video (>10 min) — on-device re-encoding may take several minutes." else ""
        val subtitle = "${info.displayWidth}×${info.displayHeight} · ${formatDurationShort(info.durationMs)}" +
            (if (sizeStr.isNotEmpty()) " · $sizeStr" else "") + longWarn
        showCompressDialog("Compress Video", subtitle, CompressConfig(preset = QualityPreset.BALANCED_720P), false, "Compress") { cfg ->
            startLocalCompress(uri, info.displayName, cfg)
        }
    }

    private fun openLocalSplitFlow(uri: Uri, knownName: String?) {
        val info = probeVideoInfo(this, uri, knownName ?: "Grab_video.mp4")
        showSplitDialog(info) { cfg -> startLocalSplit(uri, info.displayName, cfg) }
    }

    private fun startDownloadAndCompress(url: String, baseName: String, config: CompressConfig) {
        if (jobStage != null) return
        val cancel = AtomicBoolean(false)
        jobCancel = cancel; jobStage = "Downloading"; jobPercent = 0; fill.level = 0; setBanner(""); render()
        thread(name = "Grab-DLCompress") {
            try {
                val res = downloadAndCompress(applicationContext, url, baseName, config, cancel) { p, stage ->
                    ui.post { jobStage = stage; jobPercent = p; animateFill(p); render() }
                }
                ui.post {
                    finishJob(); animateListBatch = true; refresh()
                    val orig = Formatter.formatShortFileSize(this, res.origBytes)
                    val out = Formatter.formatShortFileSize(this, res.outBytes)
                    celebrate(if (res.savedPct > 0) "Saved ${res.savedPct}% · $orig → $out" else "Compressed · $out")
                }
            } catch (_: InterruptedException) {
                ui.post { finishJob(); setBanner("Cancelled.", isError = false); render() }
            } catch (e: Exception) {
                ui.post { finishJob(); setBanner("Compression failed: ${e.message ?: "unsupported video"}"); render() }
            }
        }
    }

    private fun startLocalCompress(sourceUri: Uri, sourceName: String, config: CompressConfig) {
        if (jobStage != null) return
        val cancel = AtomicBoolean(false)
        jobCancel = cancel; jobStage = "Compressing"; jobPercent = 0; fill.level = 0; setBanner(""); render()
        val outName = "${sourceName.substringBeforeLast('.')}${config.suffix()}.mp4"
        thread(name = "Grab-Compress") {
            try {
                val res = VideoCompressor.compressUri(applicationContext, sourceUri, outName, config, cancel) { p ->
                    ui.post { jobPercent = p; animateFill(p); render() }
                }
                ui.post {
                    finishJob(); animateListBatch = true; refresh()
                    val orig = Formatter.formatShortFileSize(this, res.origBytes)
                    val out = Formatter.formatShortFileSize(this, res.outBytes)
                    celebrate(if (res.savedPct > 0) "Saved ${res.savedPct}% · $orig → $out" else "Compressed · $out")
                }
            } catch (_: InterruptedException) {
                ui.post { finishJob(); setBanner("Compression cancelled.", isError = false); render() }
            } catch (e: Exception) {
                ui.post { finishJob(); setBanner("Compression failed: ${e.message ?: "unsupported video"}"); render() }
            }
        }
    }

    private fun startLocalSplit(sourceUri: Uri, sourceName: String, config: SplitConfig) {
        if (jobStage != null) return
        val cancel = AtomicBoolean(false)
        jobCancel = cancel; jobStage = if (config.mode == SplitMode.TRIM_RANGE) "Trimming" else "Splitting"; jobPercent = 0; fill.level = 0; setBanner(""); render()
        thread(name = "Grab-Split") {
            try {
                val parts = VideoSplitter.splitUri(applicationContext, sourceUri, sourceName, config, cancel) { p ->
                    ui.post { jobPercent = p; animateFill(p); render() }
                }
                ui.post {
                    finishJob(); animateListBatch = true; refresh()
                    celebrate(if (config.mode == SplitMode.TRIM_RANGE) "Trimmed clip saved ✓" else "Split into ${parts.size} parts ✓")
                }
            } catch (_: InterruptedException) {
                ui.post { finishJob(); setBanner("Splitting cancelled.", isError = false); render() }
            } catch (e: Exception) {
                ui.post { finishJob(); setBanner("Split failed: ${e.message ?: "could not split"}"); render() }
            }
        }
    }

    private fun runLocalAudioExtract(sourceUri: Uri, knownName: String?) {
        if (jobStage != null) return
        val info = probeVideoInfo(this, sourceUri, knownName ?: "Grab_audio.mp4")
        val outName = "${info.displayName.substringBeforeLast('.')}.m4a"
        val cancel = AtomicBoolean(false)
        jobCancel = cancel; jobStage = "Extracting audio"; jobPercent = 0; fill.level = 0; setBanner(""); render()
        thread(name = "Grab-LocalAudio") {
            try {
                extractAudioFromUri(applicationContext, sourceUri, outName, cancel) { p ->
                    ui.post { jobPercent = p; animateFill(p); render() }
                }
                ui.post { finishJob(); animateListBatch = true; refresh(); celebrate("Lossless audio saved ✓") }
            } catch (_: InterruptedException) {
                ui.post { finishJob(); setBanner("Cancelled.", isError = false); render() }
            } catch (e: Exception) {
                ui.post { finishJob(); setBanner("Audio extraction failed: ${e.message ?: "no audio track"}"); render() }
            }
        }
    }

    private fun finishJob() {
        jobStage = null
        jobDetail = ""
        jobPercent = 0
        jobCancel = null
        fillAnim?.cancel()
        fill.level = 0
        DownloadKeepService.stop(applicationContext)
    }

    private fun sheet(title: String, labels: List<String>, subtitle: String? = null, pick: (Int) -> Unit) {
        try { SurfaceKit.showActionSheet(this, title, subtitle, labels, pick) } catch (_: Exception) {}
    }

    private fun history() {
        val links = Library.read(this, "links")
        if (links.isEmpty()) {
            setBanner("No link history yet.", isError = false)
            return
        }
        val labels = links.map {
            val plat = Platform.fromId(it.optString("platform")).shortLabel
            "$plat · ${it.optString("user")}  (${ago(it.optLong("time"))})"
        }
        sheet("Recent links", labels + "Clear link history") { i ->
            if (i == links.size) {
                Library.clear(this, "links")
                Toast.makeText(this, "History cleared", Toast.LENGTH_SHORT).show()
            } else {
                val url = links[i].optString("url").ifBlank { "https://www.instagram.com/p/${links[i].optString("id")}/" }
                input.setText(url)
            }
        }
    }

    private fun shared(i: Intent?) {
        i?.getStringExtra(Intent.EXTRA_TEXT)?.let {
            if (parseMediaTarget(it) != null) input.setText(it)
        }
    }

    override fun onNewIntent(i: Intent) {
        super.onNewIntent(i)
        if (!uiReady) return
        shared(i)
    }

    private fun enqueue(url: String, name: String) {
        val dm = manager
        if (dm == null) {
            setBanner("Download Manager is unavailable on this device.")
            return
        }
        try {
            watching = dm.enqueue(
                DownloadManager.Request(Uri.parse(url))
                    .setTitle(name)
                    .setMimeType(mime(name))
                    .addRequestHeader("User-Agent", UA)
                    .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                    .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, "Grab/$name")
            )
            percent = 0
            fill.level = 0
            render()
            ui.removeCallbacks(poll)
            ui.post(poll)
        } catch (e: Exception) {
            setBanner("Could not start download: ${e.message ?: "check storage"}")
        }
    }

    private fun audio(url: String, name: String, userAgent: String = UA, referer: String = "") {
        if (jobStage != null) return
        val cancel = AtomicBoolean(false)
        jobCancel = cancel; jobStage = "Extracting audio"; jobPercent = 0; fill.level = 0; setBanner(""); render()
        DownloadKeepService.start(applicationContext, "Extracting audio…")
        thread(name = "Grab-Audio") {
            val err = try {
                saveAudio(applicationContext, url, name, cancel, userAgent, referer) { p ->
                    ui.post { jobPercent = p; animateFill(p); render() }
                }
                null
            } catch (e: Exception) { e.message ?: "Couldn't extract audio." }
            ui.post {
                finishJob()
                if (err == null) { animateListBatch = true; refresh(); celebrate("Lossless audio saved ✓") }
                else { if (cancel.get()) setBanner("Cancelled.", isError = false) else setBanner("Audio failed: $err"); render() }
            }
        }
    }

    private fun render() {
        val isClear = input.length() > 0
        if (isClear != lastPasteIsClear) {
            lastPasteIsClear = isClear
            paste.text = if (isClear) "Clear" else "Paste"
            Motion.microPop(paste)
        }
        if (celebrating) return

        val target = currentTarget()
        val activeDm = watching != -1L
        val activeJob = jobStage != null
        val busy = activeDm || activeJob
        val isFinding = wantedKey != null || (loading && target != null)

        // Drive our signature Hand-Grabbing Animation Window!
        when {
            activeJob -> grabWindow.show(
                GrabAnimState.GRABBING,
                title = jobStage ?: "Grabbing media…",
                subtitle = jobDetail.ifBlank { "Holding stream · saving to Downloads/Grab" },
                platform = activePlatform ?: target?.platform,
                percent = jobPercent
            )
            activeDm -> grabWindow.show(
                GrabAnimState.GRABBING,
                title = if (waiting) "Waiting for network…" else "Grabbing media…",
                subtitle = "Downloading to Downloads/Grab",
                platform = activePlatform ?: target?.platform,
                percent = percent
            )
            isFinding -> {
                val p = target?.platform
                val kind = when {
                    p == Platform.YOUTUBE && target.isShort -> "YouTube Short"
                    p == Platform.YOUTUBE -> "YouTube video"
                    p == Platform.FACEBOOK && target.isShort -> "Facebook Reel"
                    p == Platform.FACEBOOK -> "Facebook video"
                    p == Platform.X -> "X post"
                    else -> "Instagram media"
                }
                grabWindow.show(
                    GrabAnimState.FINDING,
                    title = "Finding $kind…",
                    subtitle = "Reaching for public streams on ${p?.label ?: "web"}",
                    platform = p
                )
            }
            else -> grabWindow.show(GrabAnimState.IDLE, "", "")
        }

        button.background = if (busy) filling else solidPrimary
        button.setTextColor(if (busy) Palette.ON_PRIMARY_CONTAINER else Palette.ON_PRIMARY)
        button.text = when {
            activeJob -> "$jobStage $jobPercent% · Cancel"
            activeDm -> if (waiting) "Waiting for network · Cancel" else "Grabbing $percent% · Cancel"
            isFinding -> "Finding media…"
            target != null -> "Grab from ${target.platform.label}"
            else -> "Grab"
        }
        button.isEnabled = busy || (wantedKey == null && target != null)
        if (isFinding) {
            if (!pulse.isStarted) pulse.start()
        } else {
            pulse.cancel()
            button.alpha = if (button.isEnabled) 1f else 0.38f
        }
    }

    private fun celebrate(label: String = "Grabbed to Downloads/Grab ✓") {
        celebrating = true
        grabWindow.show(
            GrabAnimState.CAUGHT,
            title = label,
            subtitle = "Ready in your Saved Library",
            platform = activePlatform
        )
        button.apply {
            background = solidSuccess
            setTextColor(Palette.ON_TERTIARY)
            text = label
            alpha = 1f
            isEnabled = false
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            scaleX = 0.93f
            scaleY = 0.93f
            animate().scaleX(1f).scaleY(1f).setInterpolator(Motion.popSpring).setDuration(400L).start()
        }
        if (visibleItems.isNotEmpty()) list.smoothScrollToPosition(0)
        ui.postDelayed({ celebrating = false; render() }, 2300)
    }

    private fun refresh() {
        val done = ArrayList<Item>()
        var stillThere = false
        var finished = false
        try {
            manager?.query(DownloadManager.Query())?.use { c ->
                fun safeLong(col: String) = c.getColumnIndex(col).let { if (it >= 0) c.getLong(it) else 0L }
                fun safeString(col: String) = c.getColumnIndex(col).let { if (it >= 0) c.getString(it).orEmpty() else "" }
                while (c.moveToNext()) {
                    val id = safeLong(DownloadManager.COLUMN_ID)
                    val total = safeLong(DownloadManager.COLUMN_TOTAL_SIZE_BYTES)
                    val status = safeLong(DownloadManager.COLUMN_STATUS).toInt()
                    when (status) {
                        DownloadManager.STATUS_SUCCESSFUL -> {
                            val title = safeString(DownloadManager.COLUMN_TITLE).ifBlank { "Grab_$id.mp4" }
                            val modified = safeLong(DownloadManager.COLUMN_LAST_MODIFIED_TIMESTAMP)
                            done.add(Item(id, title, total.coerceAtLeast(0L), modified))
                            if (id == watching) finished = true
                        }
                        DownloadManager.STATUS_FAILED -> {
                            try { manager?.remove(id) } catch (_: Exception) {}
                            found.clear()
                            if (id == watching) setBanner("Download failed. Check your connection and storage.")
                        }
                        else -> {
                            if (watching == -1L) watching = id
                            if (id == watching) {
                                stillThere = true
                                waiting = status == DownloadManager.STATUS_PAUSED
                                val soFar = safeLong(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)
                                percent = if (total > 0) ((soFar * 100) / total).toInt().coerceIn(0, 100) else 0
                                animateFill(percent, 240L)
                            }
                        }
                    }
                }
            }
        } catch (_: Exception) {}
        if (!stillThere) watching = -1L

        val seenUris = HashSet<String>()
        listOf("media", "audio").forEach { key ->
            Library.read(this, key).forEach {
                val u = it.optString("id")
                if (u.isNotEmpty() && seenUris.add(u)) {
                    done.add(
                        Item(
                            -(u.hashCode() and 0x7fffffff).toLong() - 2,
                            it.optString("name").ifBlank { if (key == "audio") "Grab_audio.m4a" else "Grab_video.mp4" },
                            it.optLong("size").coerceAtLeast(0L),
                            it.optLong("time"),
                            u
                        )
                    )
                }
            }
        }
        done.sortByDescending { it.time }
        val changed = !listLoaded || allItems != done
        listLoaded = true
        allItems.clear()
        allItems.addAll(done)

        val totalBytes = allItems.sumOf { it.size }
        statsChip.text = if (allItems.isEmpty()) {
            "IG · FB · X · YT · Video Studio"
        } else {
            "${allItems.size} saved · ${Formatter.formatShortFileSize(this, totalBytes)}"
        }

        if (changed) applyFilters()
        if (finished) celebrate() else render()
    }

    private fun applyFilters() {
        val counts = mapOf(
            "all" to allItems.size,
            "video" to allItems.count { it.kind == "video" },
            "audio" to allItems.count { it.kind == "audio" },
            "photo" to allItems.count { it.kind == "photo" }
        )
        val labels = mapOf("all" to "All", "video" to "Videos", "audio" to "Audio", "photo" to "Photos")
        filterChips.forEach { (key, tv) ->
            val selected = key == activeFilter
            val count = counts[key] ?: 0
            tv.text = if (count > 0) "${labels[key]} $count" else labels[key]
            tv.setTextColor(if (selected) Palette.ON_SECONDARY_CONTAINER else Palette.ON_SURFACE_VARIANT)
            tv.background = if (selected) {
                SurfaceKit.ripple(this, Palette.SECONDARY_CONTAINER, 12)
            } else {
                SurfaceKit.ripple(this, Palette.SURFACE_LOWEST, 999, Palette.OUTLINE_VARIANT)
            }
        }

        visibleItems.clear()
        allItems.forEach { item ->
            val matchesFilter = activeFilter == "all" || item.kind == activeFilter
            val matchesSearch = searchQuery.isEmpty() ||
                item.name.lowercase().contains(searchQuery) ||
                displayTitle(item.name).lowercase().contains(searchQuery)
            if (matchesFilter && matchesSearch) visibleItems.add(item)
        }
        adapter.notifyDataSetChanged()
        if (animateListBatch) ui.post { animateListBatch = false }

        val hasAny = allItems.isNotEmpty()
        recentHeader.visibility = if (hasAny) View.VISIBLE else View.GONE
        filterScroll.visibility = if (hasAny) View.VISIBLE else View.GONE
        if (visibleItems.isEmpty()) {
            if (hasAny) {
                emptyTitle.text = "No matching items"
                emptySubtitle.text = "Try another filter or clear your search query."
            } else {
                emptyTitle.text = "Ready to Grab"
                emptySubtitle.text = "Paste any public Instagram, Facebook, X, or YouTube (Shorts & Long) link above, or open Tools to compress & split device videos."
            }
        }
        empty.visibility = if (visibleItems.isEmpty()) View.VISIBLE else View.GONE
        list.visibility = if (visibleItems.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun row(item: Item, old: View?, position: Int): View {
        val view = (old as? LinearLayout) ?: line().apply {
            background = SurfaceKit.listRow(this@MainActivity)
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(11), dp(8), dp(11))

            val thumbBox = FrameLayout(context).apply {
                addView(ImageView(context).apply {
                    background = SurfaceKit.roundRect(context, Palette.SURFACE_CONTAINER, 13)
                    clipToOutline = true
                    scaleType = ImageView.ScaleType.CENTER_CROP
                }, FrameLayout.LayoutParams(dp(52), dp(72)))
                addView(text("♪", 22f, Palette.PRIMARY).apply {
                    gravity = Gravity.CENTER
                    visibility = View.GONE
                }, FrameLayout.LayoutParams(dp(52), dp(72)))
            }
            addView(thumbBox, LinearLayout.LayoutParams(dp(52), dp(72)))

            addView(column().apply {
                setPadding(dp(14), 0, dp(6), 0)
                addView(text("", 15f, Palette.ON_SURFACE).apply {
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    setSingleLine()
                    ellipsize = TextUtils.TruncateAt.END
                })
                addView(text("", 12f, Palette.ON_SURFACE_VARIANT).apply {
                    fontFeatureSettings = "tnum"
                    setSingleLine()
                }, margin(-2, 3))
            }, LinearLayout.LayoutParams(0, -2, 1f))

            addView(text("⋮", 20f, Palette.ON_SURFACE_VARIANT).apply {
                contentDescription = "More actions"
                gravity = Gravity.CENTER
                minWidth = dp(48)
                minHeight = dp(48)
                background = SurfaceKit.ripple(context, Color.TRANSPARENT, 999)
            })
        }

        view.translationX = 0f
        if (animateListBatch && position < 7) {
            Motion.glideIn(view, delayMs = position * 28L, offsetDp = 12f, durationMs = 320L)
        }

        val thumbBox = view.getChildAt(0) as FrameLayout
        val img = thumbBox.getChildAt(0) as ImageView
        val audioGlyph = thumbBox.getChildAt(1) as TextView
        val labels = view.getChildAt(1) as LinearLayout
        val moreBtn = view.getChildAt(2) as TextView

        (labels.getChildAt(0) as TextView).text = displayTitle(item.name)
        val ext = item.name.substringAfterLast('.', "MP4").uppercase()
        (labels.getChildAt(1) as TextView).text = "${Formatter.formatShortFileSize(this, item.size)} · $ext · ${ago(item.time)}"

        if (item.kind == "audio") {
            img.setImageBitmap(null)
            img.background = SurfaceKit.roundRect(this, Palette.PRIMARY_CONTAINER, 13)
            audioGlyph.visibility = View.VISIBLE
        } else {
            img.background = SurfaceKit.roundRect(this, Palette.SURFACE_CONTAINER, 13)
            audioGlyph.visibility = View.GONE
            val cached = thumbCache.get(item.id)
            img.setImageBitmap(cached)
            if (cached == null) thumbnail(item)
        }

        moreBtn.setOnClickListener { menu(item) }

        view.contentDescription = "${displayTitle(item.name)}, ${item.kind}"
        var startX = 0f
        var startY = 0f
        var swiping = false
        var crossedDelete = false
        view.setOnTouchListener { v, e ->
            val dx = e.rawX - startX
            val dy = e.rawY - startY
            val still = abs(dx) < dp(10) && abs(dy) < dp(10)
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = e.rawX; startY = e.rawY
                    swiping = false
                    crossedDelete = false
                    v.animate().scaleX(0.985f).scaleY(0.985f).alpha(0.90f).setDuration(80).start()
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!swiping && abs(dx) > dp(20) && abs(dx) > abs(dy) * 1.6f) {
                        swiping = true
                        v.parent?.requestDisallowInterceptTouchEvent(true)
                    }
                    if (swiping) {
                        v.translationX = dx
                        val threshold = (v.width * 0.38f).coerceAtLeast(dp(100).toFloat())
                        val ratio = (abs(dx) / threshold).coerceIn(0f, 1f)
                        v.alpha = 1f - ratio * 0.45f
                        val past = abs(dx) >= threshold
                        if (past != crossedDelete) {
                            crossedDelete = past
                            v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        }
                    }
                }
                else -> {
                    v.animate().scaleX(1f).scaleY(1f).alpha(1f).translationX(0f).setDuration(280).setInterpolator(Motion.spatialSpring).start()
                    if (e.actionMasked == MotionEvent.ACTION_UP) {
                        val threshold = (v.width * 0.38f).coerceAtLeast(dp(100).toFloat())
                        if (swiping && abs(dx) >= threshold) act(item, "Delete")
                        else if (!swiping && still && e.eventTime - e.downTime > 450) {
                            v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                            menu(item)
                        } else if (!swiping && still) {
                            v.performClick()
                            act(item, "Play")
                        }
                    }
                }
            }
            true
        }
        return view
    }

    private fun menu(item: Item) {
        val actions = if (item.kind == "video") {
            listOf("Play / View", "Compress video", "Split / Trim video", "Extract audio (Lossless M4A)", "Share", "Open with", "Delete")
        } else {
            listOf("Play / View", "Share", "Open with", "Delete")
        }
        sheet(displayTitle(item.name), actions) { i ->
            when (val picked = actions[i]) {
                "Play / View" -> act(item, "Play")
                "Compress video" -> fileUri(item)?.let { openLocalCompressFlow(it, item.name) } ?: setBanner("File no longer on device.")
                "Split / Trim video" -> fileUri(item)?.let { openLocalSplitFlow(it, item.name) } ?: setBanner("File no longer on device.")
                "Extract audio (Lossless M4A)" -> fileUri(item)?.let { runLocalAudioExtract(it, item.name) } ?: setBanner("File no longer on device.")
                else -> act(item, picked)
            }
        }
    }

    private fun fileUri(item: Item): Uri? = try {
        if (item.uri != null) Uri.parse(item.uri) else manager?.getUriForDownloadedFile(item.id)
    } catch (_: Exception) { null }

    private fun act(item: Item, action: String) {
        if (action == "Delete") {
            SurfaceKit.showConfirmSheet(
                activity = this,
                title = "Delete file?",
                body = "Remove ${displayTitle(item.name)} from your device? This can't be undone.",
                confirmLabel = "Delete",
                isDestructive = true
            ) {
                if (item.uri == null) {
                    try { manager?.remove(item.id) } catch (_: Exception) {}
                } else {
                    try { contentResolver.delete(Uri.parse(item.uri), null, null) } catch (_: Exception) {}
                    Library.remove(this, "audio", item.uri)
                    Library.remove(this, "media", item.uri)
                }
                thumbCache.remove(item.id)
                refresh()
            }
            return
        }
        val uri = fileUri(item) ?: return setBanner("That file is no longer on your device.")
        val type = mime(item.name)
        val play = action == "Play" && !type.startsWith("image")
        val intent = when {
            play -> Intent(this, PlayerActivity::class.java)
                .setData(uri)
                .putExtra("title", displayTitle(item.name))
                .putExtra("audio", item.kind == "audio")
            action == "Share" -> Intent(Intent.ACTION_SEND)
                .setType(type)
                .putExtra(Intent.EXTRA_STREAM, uri)
                .apply { clipData = ClipData.newRawUri("media", uri) }
            else -> Intent(Intent.ACTION_VIEW).setDataAndType(uri, type)
        }
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        launch(if (play) intent else Intent.createChooser(intent, null).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
    }

    private fun launch(i: Intent) {
        try {
            startActivity(i)
            @Suppress("DEPRECATION")
            overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out)
        } catch (_: ActivityNotFoundException) {
            setBanner("No app on your device can open this.")
        } catch (_: Exception) {
            setBanner("Could not open this item.")
        }
    }

    private fun thumbnail(item: Item) {
        if (item.kind == "audio" || thumbPool.isShutdown) return
        if (!thumbLoading.add(item.id)) return
        thumbPool.execute {
            val retriever = MediaMetadataRetriever()
            try {
                val source = fileUri(item) ?: return@execute
                val frame: Bitmap? = if (item.kind == "photo") {
                    val opts = BitmapFactory.Options().apply { inSampleSize = 4 }
                    contentResolver.openInputStream(source)?.use { BitmapFactory.decodeStream(it, null, opts) }
                } else {
                    retriever.setDataSource(this, source)
                    retriever.getFrameAtTime(0)
                }
                if (frame != null) {
                    val small = ThumbnailUtils.extractThumbnail(frame, dp(52), dp(72))
                    if (small != null) {
                        thumbCache.put(item.id, small)
                        ui.post { adapter.notifyDataSetChanged() }
                    }
                }
            } catch (_: Exception) {
            } finally {
                thumbLoading.remove(item.id)
                try { retriever.release() } catch (_: Exception) {}
            }
        }
    }

    private fun copyText(text: String, toast: String) {
        try {
            val cm = getSystemService(CLIPBOARD_SERVICE) as? ClipboardManager ?: return
            cm.setPrimaryClip(ClipData.newPlainText("Grab", text))
            Toast.makeText(this, toast, Toast.LENGTH_SHORT).show()
        } catch (_: Exception) {}
    }

    private var lastClipStamp: Long = -1L

    private fun fromClipboard(asked: Boolean) {
        try {
            val cm = getSystemService(CLIPBOARD_SERVICE) as? ClipboardManager
            val desc = cm?.primaryClipDescription
            if (!asked) {
                if (desc == null || !desc.hasMimeType("text/plain")) return
                val ts = desc.timestamp
                if (ts != 0L && ts == lastClipStamp) return
                lastClipStamp = ts
            }
            val clip = cm?.primaryClip
            val s = if (clip != null && clip.itemCount > 0) clip.getItemAt(0)?.coerceToText(this)?.toString() else null
            val target = parseMediaTarget(s)
            if (target != null && (asked || target.cacheKey != savedKey)) {
                input.setText(s)
            } else if (asked) {
                setBanner("Copy an Instagram, Facebook, X, or YouTube link first.", isError = false)
            }
        } catch (_: Exception) {
            if (asked) setBanner("Could not read clipboard.", isError = false)
        }
    }

    override fun onWindowFocusChanged(focus: Boolean) {
        super.onWindowFocusChanged(focus)
        if (!uiReady) return
        if (focus && input.length() == 0) fromClipboard(false)
    }

    override fun onResume() {
        super.onResume()
        if (!uiReady) return
        ui.post(poll)
    }

    override fun onPause() {
        super.onPause()
        ui.removeCallbacks(poll)
        ui.removeCallbacks(debounceLookup)
    }

    override fun onDestroy() {
        super.onDestroy()
        activeExtractor?.cancel()
        jobCancel?.set(true)
        DownloadKeepService.stop(applicationContext)
        try { pulse.cancel() } catch (_: Exception) {}
        try { fillAnim?.cancel() } catch (_: Exception) {}
        ui.removeCallbacksAndMessages(null)
        if (receiverRegistered) {
            try { unregisterReceiver(downloadReceiver) } catch (_: Exception) {}
            receiverRegistered = false
        }
        netPool.shutdownNow()
        thumbPool.shutdownNow()
    }

    override fun onSaveInstanceState(b: Bundle) {
        super.onSaveInstanceState(b)
        b.putLong("watching", watching)
        b.putString("filter", activeFilter)
        if (uiReady) b.putString("input_text", input.text?.toString().orEmpty())
    }

    private fun ago(time: Long) = if (time > 0) DateUtils.getRelativeTimeSpanString(time) else ""
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun line() = LinearLayout(this)
    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    private fun text(s: String, size: Float, color: Int) = TextView(this).apply { text = s; textSize = size; setTextColor(color) }
    private fun margin(height: Int, top: Int) = LinearLayout.LayoutParams(-1, height).apply { topMargin = dp(top) }

    private fun animateFill(pct: Int, durationMs: Long = 180L) {
        val targetLevel = (pct.coerceIn(0, 100)) * 100
        fillAnim?.cancel()
        fillAnim = ObjectAnimator.ofInt(fill, "level", fill.level, targetLevel).apply {
            duration = durationMs
            interpolator = Motion.smoothOut
            start()
        }
    }

    private fun hideKeyboard(v: View?) {
        try {
            val imm = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
            val token = v?.windowToken ?: currentFocus?.windowToken ?: return
            imm.hideSoftInputFromWindow(token, 0)
        } catch (_: Exception) {}
    }

    private fun showKeyboard(v: View) {
        try {
            val imm = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
            v.post { imm.showSoftInput(v, InputMethodManager.SHOW_IMPLICIT) }
        } catch (_: Exception) {}
    }

    private fun tonalPill(label: String, bg: Int, fg: Int, onClick: () -> Unit): TextView = text(label, 12.5f, fg).apply {
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        gravity = Gravity.CENTER
        setPadding(dp(13), dp(9), dp(13), dp(9))
        minHeight = dp(42)
        background = SurfaceKit.ripple(this@MainActivity, bg, 999)
        Motion.attachPressSpring(this, 0.955f)
        setOnClickListener { onClick() }
    }
}
