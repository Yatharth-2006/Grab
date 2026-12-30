package com.grab

import android.content.Context
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.GZIPInputStream

const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
const val MOBILE_UA = "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

enum class Platform(val id: String, val label: String, val shortLabel: String) {
    INSTAGRAM("ig", "Instagram", "IG"),
    FACEBOOK("fb", "Facebook", "FB"),
    X("x", "X", "X"),
    YOUTUBE("yt", "YouTube", "YT");

    companion object {
        fun fromId(id: String?): Platform = values().firstOrNull { it.id == id } ?: INSTAGRAM
    }
}

data class MediaTarget(
    val platform: Platform,
    val id: String,
    val rawUrl: String,
    val isShort: Boolean = false
) {
    val cacheKey: String get() = "${platform.id}:$id"

    fun canonicalUrl(): String = when (platform) {
        Platform.INSTAGRAM -> "https://www.instagram.com/p/$id/"
        Platform.FACEBOOK -> rawUrl
        Platform.X -> "https://x.com/i/status/$id"
        Platform.YOUTUBE -> if (isShort) "https://www.youtube.com/shorts/$id" else "https://www.youtube.com/watch?v=$id"
    }
}

private val urlExtractRegex = Regex("""https?://[^\s<>"'\)\]]+""", RegexOption.IGNORE_CASE)
private val igRegex = Regex("""(?:instagram\.com|instagr\.am)/(?:[\w.]+/)?(?:reels?|p|tv)/([\w-]+)""", RegexOption.IGNORE_CASE)
private val xRegex = Regex("""(?:(?:mobile\.)?(?:x|twitter)\.com|(?:fixupx|fxtwitter|vxtwitter)\.com)/(?:[\w.]+|i(?:/web)?)/status(?:es)?/(\d+)""", RegexOption.IGNORE_CASE)
private val ytShortRegex = Regex("""(?:youtube\.com|m\.youtube\.com)/shorts/([\w-]{11})""", RegexOption.IGNORE_CASE)
private val ytWatchRegex = Regex("""(?:youtube\.com|m\.youtube\.com|music\.youtube\.com)/(?:watch\?(?:[^#\s]*&)?v=|live/|embed/)([\w-]{11})""", RegexOption.IGNORE_CASE)
private val ytBeRegex = Regex("""youtu\.be/([\w-]{11})""", RegexOption.IGNORE_CASE)
private val fbReelRegex = Regex("""(?:facebook\.com|m\.facebook\.com|web\.facebook\.com)/reel/(\d+)""", RegexOption.IGNORE_CASE)
private val fbWatchRegex = Regex("""(?:facebook\.com|m\.facebook\.com|web\.facebook\.com)/watch/?\?(?:[^#\s]*&)?v=(\d+)""", RegexOption.IGNORE_CASE)
private val fbVideosRegex = Regex("""(?:facebook\.com|m\.facebook\.com|web\.facebook\.com)/[^/\s]+/videos/(?:[^/\s]+/)?(\d+)""", RegexOption.IGNORE_CASE)
private val fbShareRegex = Regex("""(?:facebook\.com|m\.facebook\.com|web\.facebook\.com)/share/([rvp])/([\w-]+)""", RegexOption.IGNORE_CASE)
private val fbShortRegex = Regex("""fb\.watch/([\w-]+)""", RegexOption.IGNORE_CASE)

/** Detects Instagram, Facebook (Reels & Long), X (short & long), or YouTube (Shorts & Long) links. */
fun parseMediaTarget(text: CharSequence?): MediaTarget? {
    if (text.isNullOrBlank()) return null
    val raw = urlExtractRegex.find(text)?.value?.trimEnd('.', ',', ';', ')', ']') ?: text.toString().trim()

    igRegex.find(raw)?.let { m ->
        val isReel = raw.contains("/reel", ignoreCase = true)
        return MediaTarget(Platform.INSTAGRAM, m.groupValues[1], raw, isShort = isReel)
    }
    xRegex.find(raw)?.let { m ->
        return MediaTarget(Platform.X, m.groupValues[1], raw, isShort = false)
    }
    ytShortRegex.find(raw)?.let { m ->
        return MediaTarget(Platform.YOUTUBE, m.groupValues[1], raw, isShort = true)
    }
    ytWatchRegex.find(raw)?.let { m ->
        return MediaTarget(Platform.YOUTUBE, m.groupValues[1], raw, isShort = false)
    }
    ytBeRegex.find(raw)?.let { m ->
        return MediaTarget(Platform.YOUTUBE, m.groupValues[1], raw, isShort = false)
    }
    fbReelRegex.find(raw)?.let { m ->
        return MediaTarget(Platform.FACEBOOK, m.groupValues[1], raw, isShort = true)
    }
    fbWatchRegex.find(raw)?.let { m ->
        return MediaTarget(Platform.FACEBOOK, m.groupValues[1], raw, isShort = false)
    }
    fbVideosRegex.find(raw)?.let { m ->
        return MediaTarget(Platform.FACEBOOK, m.groupValues[1], raw, isShort = false)
    }
    fbShareRegex.find(raw)?.let { m ->
        val isReel = m.groupValues[1].equals("r", ignoreCase = true)
        return MediaTarget(Platform.FACEBOOK, "share_${m.groupValues[2]}", raw, isShort = isReel)
    }
    fbShortRegex.find(raw)?.let { m ->
        return MediaTarget(Platform.FACEBOOK, "fbw_${m.groupValues[1]}", raw, isShort = false)
    }
    return null
}

fun JSONArray?.objects(): List<JSONObject> =
    if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }

fun connect(
    url: String,
    agent: String = UA,
    connectMs: Int = 7000,
    readMs: Int = 14000,
    headers: Map<String, String> = emptyMap()
): HttpURLConnection =
    (URL(url).openConnection() as HttpURLConnection).apply {
        connectTimeout = connectMs
        readTimeout = readMs
        instanceFollowRedirects = true
        setRequestProperty("User-Agent", agent)
        setRequestProperty("Accept-Encoding", "gzip")
        headers.forEach { (k, v) -> setRequestProperty(k, v) }
    }

fun readBody(conn: HttpURLConnection): String {
    val stream = if ("gzip".equals(conn.contentEncoding, ignoreCase = true)) {
        GZIPInputStream(conn.inputStream)
    } else {
        conn.inputStream
    }
    return stream.bufferedReader().use { it.readText() }
}

/** Follows HTTP redirects to resolve fb.watch, /share/r/, and shortened links. */
fun resolveRedirect(url: String, agent: String = UA): String {
    var current = url
    repeat(5) {
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(current).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 6000
                readTimeout = 8000
                setRequestProperty("User-Agent", agent)
                setRequestProperty("Accept", "text/html,application/xhtml+xml,*/*;q=0.8")
                setRequestProperty("Sec-Fetch-Mode", "navigate")
            }
            val code = conn.responseCode
            if (code in 300..399) {
                val loc = conn.getHeaderField("Location") ?: return current
                val next = URL(URL(current), loc).toString()
                if (!next.startsWith("https://", ignoreCase = true)) return current
                current = next
            } else {
                return current
            }
        } catch (_: Exception) {
            return current
        } finally {
            conn?.disconnect()
        }
    }
    return current
}

enum class StreamKind { PROGRESSIVE, SPLIT_DASH, HLS }

data class VideoVariant(
    val label: String,
    val url: String,
    val kind: StreamKind = StreamKind.PROGRESSIVE,
    val audioUrl: String? = null,
    val height: Int = 0,
    val mimeType: String = "video/mp4",
    val estimatedBytes: Long = 0L,
    val userAgent: String = UA,
    val referer: String = ""
)

class MediaSlide(val variants: List<VideoVariant>, val cover: String) {
    val isVideo: Boolean get() = variants.isNotEmpty()
    val bestLabel: String get() = variants.firstOrNull()?.label ?: "Photo"
}

fun formatDurationBadge(sec: Long): String {
    if (sec <= 0) return ""
    val h = sec / 3600
    val m = (sec % 3600) / 60
    val s = sec % 60
    return if (h > 0) String.format("%d:%02d:%02d", h, m, s) else String.format("%d:%02d", m, s)
}

/**
 * Unified multi-platform Post model.
 * Parses both Grab normalized JSON (IG/FB/X/YT) and raw Instagram Polaris/GraphQL JSON seamlessly.
 */
class Post(item: JSONObject, fallbackPlatform: Platform = Platform.INSTAGRAM) {
    val platform: Platform = Platform.fromId(item.optString("platform").ifBlank { fallbackPlatform.id })
    val isShort: Boolean = item.optBoolean("is_short", platform == Platform.INSTAGRAM)
    val durationSec: Long = item.optLong("duration_sec", 0L)
    val directAudioUrl: String = item.optString("audio_url").takeIf { it.startsWith("https://") }.orEmpty()
    val streamUserAgent: String = item.optString("stream_ua").ifBlank { UA }
    val streamReferer: String = item.optString("stream_referer").orEmpty()

    val user: String = (
        item.optString("author").takeIf { it.isNotBlank() }
            ?: item.optJSONObject("user")?.optString("username")
            ?: item.optJSONObject("owner")?.optString("username")
        )?.replace(Regex("[^\\w.\\- ]"), "")?.trim()?.ifBlank { platform.label.lowercase() }
        ?: platform.label.lowercase()

    val safeUserSlug: String = user.replace(Regex("[^\\w.]"), "_").take(28).ifBlank { platform.id }

    private val coverOnly = item.optBoolean("partial")

    val caption: String = (
        item.optString("title").takeIf { it.isNotBlank() }
            ?: item.optJSONObject("caption")?.optString("text")
            ?: item.optJSONObject("edge_media_to_caption")?.optJSONArray("edges")
                ?.optJSONObject(0)?.optJSONObject("node")?.optString("text")
        ).orEmpty().trim()

    val slides: List<MediaSlide> = run {
        // Unified Grab normalized slides array
        val unified = item.optJSONArray("grab_slides").objects()
        if (unified.isNotEmpty()) {
            unified.map { parseUnifiedSlide(it) }.filter { it.variants.isNotEmpty() || it.cover.isNotEmpty() }
        } else {
            val carousel = item.optJSONArray("carousel_media").objects()
            val sidecar = item.optJSONObject("edge_sidecar_to_children")?.optJSONArray("edges")
                .objects().mapNotNull { it.optJSONObject("node") }
            val rawNodes = when {
                carousel.isNotEmpty() -> carousel
                sidecar.isNotEmpty() -> sidecar
                else -> listOf(item)
            }
            rawNodes.map { parseInstagramSlide(it) }.filter { it.variants.isNotEmpty() || it.cover.isNotEmpty() }
        }
    }

    val isCarousel: Boolean get() = slides.size > 1
    private val primary: MediaSlide? get() = slides.firstOrNull { it.isVideo } ?: slides.firstOrNull()
    val cover: String get() = primary?.cover.orEmpty()
    val variants: List<VideoVariant> get() = primary?.variants.orEmpty()
    val isLongForm: Boolean get() = durationSec >= 180L || (!isShort && platform == Platform.YOUTUBE && durationSec > 65L)

    val typeBadge: String get() {
        val dur = if (durationSec > 0) " · ${formatDurationBadge(durationSec)}" else ""
        return when {
            coverOnly -> "${platform.shortLabel} · COVER"
            isCarousel -> "${platform.shortLabel} · ${slides.size} ITEMS"
            variants.isNotEmpty() -> {
                val kindTag = when {
                    platform == Platform.YOUTUBE && isShort -> "YT SHORT"
                    platform == Platform.YOUTUBE -> "YT VIDEO"
                    platform == Platform.FACEBOOK && isShort -> "FB REEL"
                    platform == Platform.FACEBOOK -> "FB VIDEO"
                    platform == Platform.X -> "X VIDEO"
                    else -> "IG REEL"
                }
                "$kindTag · ${variants.first().label}$dur"
            }
            cover.isNotEmpty() -> "${platform.shortLabel} · PHOTO"
            else -> platform.label.uppercase()
        }
    }

    private fun parseUnifiedSlide(node: JSONObject): MediaSlide {
        val coverUrl = node.optString("cover").takeIf { it.startsWith("https://") }.orEmpty()
        val list = node.optJSONArray("variants").objects().mapNotNull { v ->
            val u = v.optString("url")
            if (!u.startsWith("https://")) return@mapNotNull null
            val kind = when (v.optString("kind")) {
                "dash" -> StreamKind.SPLIT_DASH
                "hls" -> StreamKind.HLS
                else -> StreamKind.PROGRESSIVE
            }
            VideoVariant(
                label = v.optString("label").ifBlank { "HD" },
                url = u,
                kind = kind,
                audioUrl = v.optString("audio_url").takeIf { it.startsWith("https://") },
                height = v.optInt("height", 0),
                mimeType = v.optString("mime").ifBlank { "video/mp4" },
                estimatedBytes = v.optLong("bytes", 0L),
                userAgent = v.optString("ua").ifBlank { streamUserAgent },
                referer = v.optString("referer").ifBlank { streamReferer }
            )
        }.sortedByDescending { it.height }
        return MediaSlide(list, coverUrl)
    }

    private fun parseInstagramSlide(node: JSONObject): MediaSlide {
        val coverUrl = (
            node.optJSONObject("image_versions2")?.optJSONArray("candidates").objects()
                .firstOrNull()?.optString("url")
                ?: node.optString("display_url")
                ?: node.optString("thumbnail_src")
            ).takeIf { it.startsWith("https://") }.orEmpty()

        val parsedVideos = node.optJSONArray("video_versions").objects()
            .map { minOf(it.optInt("width"), it.optInt("height")) to it.optString("url") }
            .filter { it.second.startsWith("https://") }
            .sortedByDescending { it.first }
            .distinctBy { it.first }
            .map { (q, u) ->
                VideoVariant(
                    label = if (q > 0) "${q}p" else "Original",
                    url = u,
                    kind = StreamKind.PROGRESSIVE,
                    height = q
                )
            }
            .toMutableList()

        if (parsedVideos.isEmpty()) {
            val single = node.optString("video_url")
            if (single.startsWith("https://")) {
                val dim = node.optJSONObject("dimensions")
                val q = minOf(dim?.optInt("width") ?: 0, dim?.optInt("height") ?: 0)
                parsedVideos.add(VideoVariant(if (q > 0) "${q}p" else "HD", single, StreamKind.PROGRESSIVE, height = q))
            }
        }
        return MediaSlide(parsedVideos, coverUrl)
    }
}

/** Small persistent lists: link history and saved media/audio. */
object Library {
    private fun prefs(c: Context) = c.getSharedPreferences("grab_library", Context.MODE_PRIVATE)

    fun read(c: Context, key: String): List<JSONObject> =
        try { JSONArray(prefs(c).getString(key, "[]")).objects() } catch (_: JSONException) { emptyList() }

    private fun write(c: Context, key: String, list: List<JSONObject>) {
        prefs(c).edit().putString(key, JSONArray(list).toString()).apply()
    }

    fun add(c: Context, key: String, entry: JSONObject) =
        write(c, key, (listOf(entry) + read(c, key).filter { it.optString("id") != entry.optString("id") }).take(100))

    fun remove(c: Context, key: String, id: String) =
        write(c, key, read(c, key).filter { it.optString("id") != id })

    fun clear(c: Context, key: String) = write(c, key, emptyList())
}


/** Sanitizes a filename for safe MediaStore storage (no traversal, control chars, or excessive length). */
fun sanitizeFileName(raw: String, fallback: String = "grab_media.mp4"): String {
    val cleaned = raw
        .replace(Regex("""[\\/:*?"<>|\x00-\x1F\x7F]"""), "_")
        .replace("..", "_")
        .trim(' ', '.')
    if (cleaned.isEmpty() || cleaned.all { it == '_' || it == '.' || it == ' ' }) return fallback
    val dot = cleaned.lastIndexOf('.')
    return if (dot > 0 && cleaned.length > 140) {
        val ext = cleaned.substring(dot).take(10)
        cleaned.substring(0, 140 - ext.length) + ext
    } else {
        cleaned.take(140)
    }
}
