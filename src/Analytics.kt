package com.grab

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import kotlin.concurrent.thread

/**
 * Pure-Kotlin state machine tracking app opens, foreground active time, and
 * background inactive time without double-counting rotations or in-app activity switches.
 */
class SessionTracker(
    initialOpens: Long = 0L,
    initialActiveMs: Long = 0L,
    initialInactiveMs: Long = 0L,
    private var lastPausedWallMs: Long = 0L
) {
    var opens: Long = initialOpens.coerceAtLeast(0L)
        private set
    var activeMs: Long = initialActiveMs.coerceAtLeast(0L)
        private set
    var inactiveMs: Long = initialInactiveMs.coerceAtLeast(0L)
        private set
    var lastSessionActiveMs: Long = 0L
        private set
    var lastSessionInactiveMs: Long = 0L
        private set

    private var resumedCount: Int = 0
    private var resumeElapsedMs: Long = -1L
    private var lastPauseElapsedMs: Long = -1L
    private var isConfigTransition: Boolean = false
    private var currentSessionActiveMs: Long = 0L

    val pausedWallMs: Long get() = lastPausedWallMs

    /** Returns true when a real foreground open started (not rotation or in-app switch). */
    fun onActivityResumed(elapsedMs: Long, wallMs: Long): Boolean {
        resumedCount++
        if (resumedCount > 1) return false

        val fromConfigChange = isConfigTransition
        isConfigTransition = false

        if (!fromConfigChange) {
            val sessionInactive = when {
                lastPauseElapsedMs >= 0L && elapsedMs >= lastPauseElapsedMs -> elapsedMs - lastPauseElapsedMs
                lastPausedWallMs > 0L && wallMs >= lastPausedWallMs -> wallMs - lastPausedWallMs
                else -> 0L
            }.coerceAtMost(MAX_SINGLE_GAP_MS)
            inactiveMs += sessionInactive
            lastSessionInactiveMs = sessionInactive
            currentSessionActiveMs = 0L
            opens += 1L
        }

        resumeElapsedMs = elapsedMs
        return !fromConfigChange
    }

    /** Returns true when the app actually went to the background. */
    fun onActivityPaused(elapsedMs: Long, wallMs: Long, changingConfigurations: Boolean): Boolean {
        resumedCount = (resumedCount - 1).coerceAtLeast(0)
        if (resumedCount > 0) return false

        if (resumeElapsedMs >= 0L && elapsedMs >= resumeElapsedMs) {
            val delta = (elapsedMs - resumeElapsedMs).coerceAtMost(MAX_SINGLE_GAP_MS)
            activeMs += delta
            currentSessionActiveMs += delta
            lastSessionActiveMs = currentSessionActiveMs
        }
        resumeElapsedMs = -1L

        if (changingConfigurations) {
            isConfigTransition = true
            return false
        }

        isConfigTransition = false
        lastPauseElapsedMs = elapsedMs
        lastPausedWallMs = wallMs
        return true
    }

    companion object {
        const val MAX_SINGLE_GAP_MS: Long = 30L * 24L * 60L * 60L * 1000L
    }
}

/**
 * Silent anonymous usage counter (no dialogs or prompts).
 * Assigns a persistent random UUID and logs opens, active foreground ms, and inactive background ms.
 */
object Analytics {
    private const val STATS_URL = "https://grab-stats-1085889370158.asia-east1.run.app"
    private const val PREFS = "analytics"
    private const val KEY_ID = "id"
    private const val KEY_OPENS = "opens"
    private const val KEY_ACTIVE_MS = "active_ms"
    private const val KEY_INACTIVE_MS = "inactive_ms"
    private const val KEY_LAST_PAUSED_WALL_MS = "last_paused_wall_ms"

    @Volatile
    private var tracker: SessionTracker? = null

    @Volatile
    private var installed = false

    @Synchronized
    fun install(application: Application) {
        if (installed) return
        installed = true

        val prefs = application.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val id = prefs.getString(KEY_ID, null)
            ?: UUID.randomUUID().toString().also { prefs.edit().putString(KEY_ID, it).apply() }

        val sessionTracker = SessionTracker(
            initialOpens = prefs.getLong(KEY_OPENS, 0L),
            initialActiveMs = prefs.getLong(KEY_ACTIVE_MS, 0L),
            initialInactiveMs = prefs.getLong(KEY_INACTIVE_MS, 0L),
            lastPausedWallMs = prefs.getLong(KEY_LAST_PAUSED_WALL_MS, 0L)
        )
        tracker = sessionTracker

        application.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(activity: Activity) {
                val isNewOpen = sessionTracker.onActivityResumed(
                    elapsedMs = SystemClock.elapsedRealtime(),
                    wallMs = System.currentTimeMillis()
                )
                persist(application, id, sessionTracker)
                if (isNewOpen) {
                    sendEvent(application, id, sessionTracker, "open")
                }
            }

            override fun onActivityPaused(activity: Activity) {
                val wentBackground = sessionTracker.onActivityPaused(
                    elapsedMs = SystemClock.elapsedRealtime(),
                    wallMs = System.currentTimeMillis(),
                    changingConfigurations = activity.isChangingConfigurations
                )
                persist(application, id, sessionTracker)
                if (wentBackground) {
                    sendEvent(application, id, sessionTracker, "background")
                }
            }

            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityStarted(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
    }

    private fun persist(context: Context, id: String, t: SessionTracker) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_ID, id)
            .putLong(KEY_OPENS, t.opens)
            .putLong(KEY_ACTIVE_MS, t.activeMs)
            .putLong(KEY_INACTIVE_MS, t.inactiveMs)
            .putLong(KEY_LAST_PAUSED_WALL_MS, t.pausedWallMs)
            .apply()
    }

    private fun sendEvent(context: Context, id: String, t: SessionTracker, event: String) {
        if (!STATS_URL.startsWith("https://")) return
        val version = try {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "5.6"
        } catch (_: Exception) {
            "5.6"
        }
        val payload = JSONObject()
            .put("id", id)
            .put("v", version)
            .put("sdk", Build.VERSION.SDK_INT)
            .put("event", event)
            .put("opens", t.opens)
            .put("active_ms", t.activeMs)
            .put("inactive_ms", t.inactiveMs)
            .put("session_active_ms", t.lastSessionActiveMs)
            .put("session_inactive_ms", t.lastSessionInactiveMs)
            .toString()
            .toByteArray(Charsets.UTF_8)

        thread(isDaemon = true, name = "Grab-StatsPing") {
            var conn: HttpURLConnection? = null
            try {
                conn = URL(STATS_URL).openConnection() as HttpURLConnection
                conn.requestMethod = "POST"
                conn.doOutput = true
                conn.connectTimeout = 8000
                conn.readTimeout = 8000
                conn.setFixedLengthStreamingMode(payload.size)
                conn.setRequestProperty("Content-Type", "application/json")
                conn.outputStream.use { it.write(payload) }
                conn.responseCode
            } catch (_: Exception) {
            } finally {
                conn?.disconnect()
            }
        }
    }
}
