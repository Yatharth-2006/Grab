package com.grab

import android.os.Build
import android.util.Xml
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import java.io.StringReader
import java.net.HttpURLConnection
import java.net.URLEncoder
import kotlin.math.PI

/**
 * Multi-platform logged-out HTTP extraction engine (Stage 1 + Stage 2).
 * Strictly supports public, non-DRM media streams.
 */
fun extractPlatformDirect(target: MediaTarget): JSONObject? = when (target.platform) {
    Platform.INSTAGRAM -> extractInstagram(target.id)
    Platform.X -> extractX(target.id)
    Platform.FACEBOOK -> extractFacebook(target)
    Platform.YOUTUBE -> extractYouTube(target)
}

// ---------------------------------------------------------------------------
// 1. INSTAGRAM (Stage 1 Direct Polaris/GraphQL + Stage 2 Embed)
// ---------------------------------------------------------------------------
private fun extractInstagram(code: String): JSONObject? {
    fetchIgDirectPage(code)?.let { return it }
    fetchIgEmbedPage(code)?.let { return it }
    return null
}

private fun fetchIgDirectPage(code: String): JSONObject? {
    var conn: HttpURLConnection? = null
    return try {
        conn = connect(
            "https://www.instagram.com/p/$code/",
            "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36",
            connectMs = 6000,
            readMs = 10000,
            headers = mapOf(
                "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
                "Accept-Language" to "en-US,en;q=0.9",
                "Referer" to "https://www.instagram.com/",
                "x-ig-app-id" to "936619743392459"
            )
        )
        if (conn.responseCode !in 200..299) return null
        val html = readBody(conn)
        Regex("""<script type="application/json"[^>]*>(.*?)</script>""", RegexOption.DOT_MATCHES_ALL)
            .findAll(html)
            .map { it.groupValues[1] }
            .filter { "xig_polaris_media" in it || "xdt_shortcode_media" in it }
            .mapNotNull { raw -> try { findIgMediaNode(JSONObject(raw)) } catch (_: Exception) { null } }
            .firstOrNull()
    } catch (_: Exception) {
        null
    } finally {
        conn?.disconnect()
    }
}

private fun fetchIgEmbedPage(code: String): JSONObject? {
    var conn: HttpURLConnection? = null
    return try {
        conn = connect(
            "https://www.instagram.com/p/$code/embed/captioned/",
            UA,
            connectMs = 5000,
            readMs = 8000,
            headers = mapOf("Accept-Language" to "en-US,en;q=0.9")
        )
        if (conn.responseCode !in 200..299) return null
        val html = readBody(conn)

        val gqlMatch = Regex("""\\"gql_data\\":(\{.*?\}),\\"has_public_story\\"""").find(html)
        if (gqlMatch != null) {
            val unescaped = gqlMatch.groupValues[1]
                .replace("""\"""", "\"")
                .replace("""\/""", "/")
                .replace("""\\u0026""", "&")
            try {
                JSONObject(unescaped).optJSONObject("shortcode_media")?.let { return it }
            } catch (_: Exception) {}
        }

        val videoUrl = Regex(""""video_url"\s*:\s*"(https:[^"]+)"""").find(html)?.groupValues?.get(1)
            ?.replace("""\/""", "/")?.replace("""\u0026""", "&")
        val imgUrl = Regex("""class="EmbeddedMediaImage"[^>]*src="(https://[^"]+)"""").find(html)?.groupValues?.get(1)
            ?.replace("&amp;", "&")
        val user = Regex("""class="UsernameText"[^>]*>([^<]+)<""").find(html)?.groupValues?.get(1)?.trim() ?: "instagram"
        val caption = Regex("""class="Caption"[^>]*>(.*?)</div>""", RegexOption.DOT_MATCHES_ALL).find(html)
            ?.groupValues?.get(1)?.replace(Regex("<[^>]+>"), " ")?.replace(Regex("\\s+"), " ")?.trim().orEmpty()

        if (videoUrl != null || imgUrl != null) {
            JSONObject().apply {
                put("platform", Platform.INSTAGRAM.id)
                put("user", JSONObject().put("username", user))
                put("caption", JSONObject().put("text", caption))
                put("partial", videoUrl == null)
                if (imgUrl != null) put("image_versions2", JSONObject().put("candidates", JSONArray().put(JSONObject().put("url", imgUrl))))
                if (videoUrl != null) put("video_versions", JSONArray().put(JSONObject().put("width", 1080).put("height", 1920).put("url", videoUrl)))
            }
        } else null
    } catch (_: Exception) {
        null
    } finally {
        conn?.disconnect()
    }
}

private fun findIgMediaNode(node: Any?): JSONObject? = when (node) {
    is JSONObject -> node.optJSONObject("xig_polaris_media")?.optJSONObject("if_not_gated_logged_out")
        ?: node.optJSONObject("xdt_shortcode_media")
        ?: node.keys().asSequence().firstNotNullOfOrNull { findIgMediaNode(node.opt(it)) }
    is JSONArray -> (0 until node.length()).firstNotNullOfOrNull { findIgMediaNode(node.opt(it)) }
    else -> null
}

// ---------------------------------------------------------------------------
// 2. X / TWITTER (Short clips, Long videos, Multi-media, Quote videos & Photos)
// ---------------------------------------------------------------------------
private const val GRAB_API_UA = "Grab/5.0 (Android; +https://github.com/Yatharth-2006/ReelGrab)"

/** Base-36 syndication token matching official Twitter widgets.js: ((Number(id)/1e15)*Math.PI).toString(36).replace(/(0+|\.)/g, '') */
fun xSyndicationToken(tweetId: String): String {
    val n = tweetId.toDoubleOrNull() ?: return "1"
    val v = (n / 1e15) * PI
    val digits = "0123456789abcdefghijklmnopqrstuvwxyz"
    val sb = StringBuilder()
    var intPart = v.toLong()
    var frac = v - intPart.toDouble()
    if (intPart > 0L) {
        sb.append(intPart.toString(36))
    }
    repeat(12) {
        frac *= 36.0
        val d = frac.toInt().coerceIn(0, 35)
        sb.append(digits[d])
        frac -= d.toDouble()
    }
    return sb.toString().replace("0", "").take(12).ifEmpty { "1" }
}

private fun extractX(tweetId: String): JSONObject? {
    extractXFxTwitter(tweetId)?.let { return it }
    extractXVxTwitter(tweetId)?.let { return it }
    extractXSyndication(tweetId)?.let { return it }
    return null
}

/** Stage 1A: FxTwitter public JSON API (handles short/long videos, multi-media, GIFs, and quote-tweet media). */
private fun extractXFxTwitter(tweetId: String): JSONObject? {
    var conn: HttpURLConnection? = null
    return try {
        conn = connect(
            "https://api.fxtwitter.com/status/$tweetId",
            GRAB_API_UA,
            connectMs = 6000,
            readMs = 10000,
            headers = mapOf("Accept" to "application/json")
        )
        if (conn.responseCode !in 200..299) return null
        parseFxTwitterJson(JSONObject(readBody(conn)))
    } catch (_: Exception) {
        null
    } finally {
        conn?.disconnect()
    }
}

fun parseFxTwitterJson(root: JSONObject): JSONObject? {
    val tweet = root.optJSONObject("tweet") ?: return null
    val author = tweet.optJSONObject("author")?.optString("screen_name").orEmpty().ifBlank { "x" }
    val text = tweet.optString("text").trim()

    fun extractMediaSlides(tObj: JSONObject?): Pair<JSONArray, Long> {
        val slides = JSONArray()
        var maxDur = 0L
        val media = tObj?.optJSONObject("media") ?: return slides to 0L
        val items = media.optJSONArray("all").objects().ifEmpty {
            media.optJSONArray("videos").objects() + media.optJSONArray("photos").objects()
        }
        items.forEach { m ->
            val type = m.optString("type").lowercase()
            val cover = m.optString("thumbnail_url").ifBlank { m.optString("url") }
            val variantsArr = JSONArray()
            if (type == "video" || type == "gif") {
                val dur = m.optDouble("duration", 0.0).toLong()
                if (dur > maxDur) maxDur = dur
                val rawVars = m.optJSONArray("variants").objects()
                val seenUrls = HashSet<String>()
                rawVars
                    .filter { it.optString("content_type") == "video/mp4" && it.optString("url").startsWith("https://") }
                    .sortedByDescending { it.optInt("bitrate", 0) }
                    .forEach { v ->
                        val vUrl = v.optString("url")
                        if (!seenUrls.add(vUrl)) return@forEach
                        val res = Regex("""/(\d+)x(\d+)/""").find(vUrl)
                        val h = res?.let { minOf(it.groupValues[1].toInt(), it.groupValues[2].toInt()) }
                            ?: minOf(m.optInt("width", 0), m.optInt("height", 0))
                        val br = v.optInt("bitrate", 0)
                        val label = when {
                            h > 0 -> "${h}p"
                            br >= 2_000_000 -> "1080p"
                            br >= 800_000 -> "720p"
                            else -> "MP4"
                        }
                        variantsArr.put(
                            JSONObject()
                                .put("label", label)
                                .put("url", vUrl)
                                .put("kind", "progressive")
                                .put("height", if (h > 0) h else br / 1000)
                        )
                    }
                val directUrl = m.optString("url")
                if (variantsArr.length() == 0 && directUrl.startsWith("https://")) {
                    val isHls = directUrl.contains(".m3u8")
                    val h = minOf(m.optInt("width", 0), m.optInt("height", 0)).takeIf { it > 0 } ?: 720
                    variantsArr.put(
                        JSONObject()
                            .put("label", if (isHls) "HD Stream" else "${h}p")
                            .put("url", directUrl)
                            .put("kind", if (isHls) "hls" else "progressive")
                            .put("height", h)
                    )
                }
                if (variantsArr.length() == 0) {
                    val hls = rawVars.firstOrNull {
                        it.optString("content_type").contains("mpegURL", ignoreCase = true) ||
                            it.optString("url").contains(".m3u8")
                    }
                    if (hls != null) {
                        variantsArr.put(
                            JSONObject()
                                .put("label", "HD Stream")
                                .put("url", hls.optString("url"))
                                .put("kind", "hls")
                                .put("height", 720)
                        )
                    }
                }
            }
            if (variantsArr.length() > 0 || cover.startsWith("https://")) {
                slides.put(JSONObject().put("cover", cover).put("variants", variantsArr))
            }
        }
        return slides to maxDur
    }

    var (slides, maxDur) = extractMediaSlides(tweet)
    if (slides.length() == 0) {
        val quoteRes = extractMediaSlides(tweet.optJSONObject("quote"))
        slides = quoteRes.first
        maxDur = quoteRes.second
    }
    if (slides.length() == 0) return null
    return JSONObject()
        .put("platform", Platform.X.id)
        .put("author", author)
        .put("title", text)
        .put("duration_sec", maxDur)
        .put("is_short", maxDur in 1..60)
        .put("stream_referer", "https://x.com/")
        .put("grab_slides", slides)
}

/** Stage 1B: VxTwitter public JSON API fallback. */
private fun extractXVxTwitter(tweetId: String): JSONObject? {
    var conn: HttpURLConnection? = null
    return try {
        conn = connect(
            "https://api.vxtwitter.com/Twitter/status/$tweetId",
            GRAB_API_UA,
            connectMs = 6000,
            readMs = 10000,
            headers = mapOf("Accept" to "application/json")
        )
        if (conn.responseCode !in 200..299) return null
        val json = JSONObject(readBody(conn))
        val user = json.optString("user_screen_name").ifBlank { "x" }
        val text = json.optString("text").trim()
        val mediaExt = json.optJSONArray("media_extended").objects()
        val slides = JSONArray()
        var maxDur = 0L
        mediaExt.forEach { m ->
            val type = m.optString("type").lowercase()
            val url = m.optString("url")
            val thumb = m.optString("thumbnail_url").ifBlank { url }
            val variantsArr = JSONArray()
            if ((type == "video" || type == "gif") && url.startsWith("https://")) {
                val dur = m.optLong("duration_millis", 0L) / 1000L
                if (dur > maxDur) maxDur = dur
                val isHls = url.contains(".m3u8")
                val size = m.optJSONObject("size")
                val h = minOf(size?.optInt("width", 0) ?: 0, size?.optInt("height", 0) ?: 0).takeIf { it > 0 } ?: 720
                variantsArr.put(
                    JSONObject()
                        .put("label", if (isHls) "HD Stream" else "${h}p")
                        .put("url", url)
                        .put("kind", if (isHls) "hls" else "progressive")
                        .put("height", h)
                )
            }
            if (variantsArr.length() > 0 || thumb.startsWith("https://")) {
                slides.put(JSONObject().put("cover", thumb).put("variants", variantsArr))
            }
        }
        if (slides.length() == 0) return null
        JSONObject()
            .put("platform", Platform.X.id)
            .put("author", user)
            .put("title", text)
            .put("duration_sec", maxDur)
            .put("is_short", maxDur in 1..60)
            .put("stream_referer", "https://x.com/")
            .put("grab_slides", slides)
    } catch (_: Exception) {
        null
    } finally {
        conn?.disconnect()
    }
}

/** Stage 1C: Official Twitter Syndication JSON endpoint with corrected base-36 token. */
private fun extractXSyndication(tweetId: String): JSONObject? {
    var conn: HttpURLConnection? = null
    return try {
        val token = xSyndicationToken(tweetId)
        val url = "https://cdn.syndication.twimg.com/tweet-result?id=$tweetId&lang=en&token=$token"
        conn = connect(
            url,
            UA,
            connectMs = 6000,
            readMs = 10000,
            headers = mapOf("Accept" to "application/json", "Origin" to "https://platform.twitter.com", "Referer" to "https://platform.twitter.com/")
        )
        if (conn.responseCode !in 200..299) return null
        val json = JSONObject(readBody(conn))
        val user = json.optJSONObject("user")?.optString("screen_name").orEmpty().ifBlank { "x" }
        val text = json.optString("text").trim()
        val mediaDetails = json.optJSONArray("mediaDetails").objects()
        val slides = JSONArray()
        var maxDurationSec = 0L

        mediaDetails.forEach { m ->
            val cover = m.optString("media_url_https").ifBlank { m.optString("media_url") }
            val variantsArr = JSONArray()
            val videoInfo = m.optJSONObject("video_info")
            if (videoInfo != null) {
                val durMs = videoInfo.optLong("duration_millis", 0L)
                if (durMs / 1000L > maxDurationSec) maxDurationSec = durMs / 1000L
                val rawVars = videoInfo.optJSONArray("variants").objects()

                val mp4s = rawVars
                    .filter { it.optString("content_type") == "video/mp4" && it.optString("url").startsWith("https://") }
                    .sortedByDescending { it.optInt("bitrate", 0) }
                mp4s.forEach { v ->
                    val vUrl = v.optString("url")
                    val res = Regex("""/(\d+)x(\d+)/""").find(vUrl)
                    val h = res?.let { minOf(it.groupValues[1].toInt(), it.groupValues[2].toInt()) } ?: 0
                    val br = v.optInt("bitrate", 0)
                    val label = when {
                        h > 0 -> "${h}p"
                        br >= 2_000_000 -> "1080p"
                        br >= 800_000 -> "720p"
                        br > 0 -> "${br / 1000}kbps"
                        else -> "MP4"
                    }
                    variantsArr.put(
                        JSONObject()
                            .put("label", label)
                            .put("url", vUrl)
                            .put("kind", "progressive")
                            .put("height", if (h > 0) h else br / 1000)
                    )
                }

                if (variantsArr.length() == 0) {
                    val hls = rawVars.firstOrNull {
                        it.optString("content_type").contains("mpegURL", ignoreCase = true) ||
                            it.optString("url").contains(".m3u8")
                    }
                    if (hls != null) {
                        variantsArr.put(
                            JSONObject()
                                .put("label", "HD Stream")
                                .put("url", hls.optString("url"))
                                .put("kind", "hls")
                                .put("height", 720)
                        )
                    }
                }
            }
            if (variantsArr.length() > 0 || cover.startsWith("https://")) {
                slides.put(JSONObject().put("cover", cover).put("variants", variantsArr))
            }
        }

        if (slides.length() == 0) return null
        JSONObject()
            .put("platform", Platform.X.id)
            .put("author", user)
            .put("title", text)
            .put("duration_sec", maxDurationSec)
            .put("is_short", maxDurationSec in 1..60)
            .put("stream_referer", "https://x.com/")
            .put("grab_slides", slides)
    } catch (_: Exception) {
        null
    } finally {
        conn?.disconnect()
    }
}

// ---------------------------------------------------------------------------
// 3. FACEBOOK (Reels, Watch, Share links & Long videos with DASH XML)
// ---------------------------------------------------------------------------
private fun extractFacebook(target: MediaTarget): JSONObject? {
    val canonical = if (target.rawUrl.contains("fb.watch", true) || target.rawUrl.contains("/share/", true)) {
        resolveRedirect(target.rawUrl, UA)
    } else {
        target.rawUrl
    }
    fetchFbDirectHtml(canonical, target.isShort)?.let { return it }
    fetchFbEmbedPlugin(canonical, target.isShort)?.let { return it }
    return null
}

private fun fetchFbDirectHtml(url: String, isShort: Boolean): JSONObject? {
    var conn: HttpURLConnection? = null
    return try {
        conn = connect(
            url,
            UA,
            connectMs = 7000,
            readMs = 12000,
            headers = mapOf(
                "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
                "Accept-Language" to "en-US,en;q=0.9",
                "Sec-Fetch-Dest" to "document",
                "Sec-Fetch-Mode" to "navigate",
                "Sec-Fetch-Site" to "none"
            )
        )
        if (conn.responseCode !in 200..299) return null
        val html = readBody(conn)
        parseFacebookHtml(html, isShort)
    } catch (_: Exception) {
        null
    } finally {
        conn?.disconnect()
    }
}

private fun fetchFbEmbedPlugin(url: String, isShort: Boolean): JSONObject? {
    var conn: HttpURLConnection? = null
    return try {
        val enc = URLEncoder.encode(url, "UTF-8")
        conn = connect(
            "https://www.facebook.com/plugins/video.php?href=$enc&show_text=0",
            UA,
            connectMs = 6000,
            readMs = 10000,
            headers = mapOf("Accept-Language" to "en-US,en;q=0.9")
        )
        if (conn.responseCode !in 200..299) return null
        val html = readBody(conn)
        parseFacebookHtml(html, isShort)
    } catch (_: Exception) {
        null
    } finally {
        conn?.disconnect()
    }
}

private fun unescapeFbStr(s: String): String = s
    .replace("""\/""", "/")
    .replace("""\u0025""", "%")
    .replace("""\u0026""", "&")
    .replace("""\u003C""", "<")
    .replace("""\u003E""", ">")
    .replace("""\u003D""", "=")
    .replace("""\"""", "\"")
    .replace("&amp;", "&")

private fun parseFacebookHtml(html: String, isShort: Boolean): JSONObject? {
    val variants = JSONArray()
    val seenUrls = HashSet<String>()
    var audioUrl = ""

    fun addProgressive(label: String, raw: String?, h: Int) {
        val clean = raw?.let { unescapeFbStr(it) } ?: return
        if (!clean.startsWith("https://") || !seenUrls.add(clean)) return
        variants.put(JSONObject().put("label", label).put("url", clean).put("kind", "progressive").put("height", h))
    }

    // 1. Progressive HD / SD URLs inside Relay JSON
    Regex(""""(?:browser_native_hd_url|playable_url_quality_hd|hd_src(?:_no_ratelimit)?|progressive_url)"\s*:\s*"(https?:[^"]+)"""").find(html)
        ?.let { addProgressive("HD", it.groupValues[1], 720) }
    Regex(""""(?:browser_native_sd_url|playable_url|sd_src(?:_no_ratelimit)?)"\s*:\s*"(https?:[^"]+)"""").find(html)
        ?.let { addProgressive("SD", it.groupValues[1], 480) }

    // 2. DASH XML manifest (provides 1080p / 4K for long Facebook Watch videos + direct M4A audio)
    val dashRaw = Regex(""""dash_manifest"\s*:\s*"([^"]+)"""").find(html)?.groupValues?.get(1)
    if (dashRaw != null) {
        val xml = unescapeFbStr(dashRaw).replace("""\n""", "\n")
        val (dashVideos, bestAudio) = parseDashManifestXml(xml)
        if (bestAudio.startsWith("https://")) audioUrl = bestAudio
        if (bestAudio.startsWith("https://")) {
            dashVideos.forEach { (h, vUrl) ->
                if (seenUrls.add(vUrl)) {
                    variants.put(
                        JSONObject()
                            .put("label", if (h > 0) "${h}p" else "HD")
                            .put("url", vUrl)
                            .put("audio_url", bestAudio)
                            .put("kind", "dash")
                            .put("height", h)
                    )
                }
            }
        }
    }

    if (variants.length() == 0) return null

    val cover = Regex("""property="og:image"\s+content="([^"]+)"""").find(html)?.groupValues?.get(1)?.replace("&amp;", "&")
        ?: Regex(""""preferred_thumbnail"\s*:\s*\{\s*"image"\s*:\s*\{\s*"uri"\s*:\s*"(https:[^"]+)"""").find(html)
            ?.groupValues?.get(1)?.let { unescapeFbStr(it) }.orEmpty()
    val title = Regex("""property="og:title"\s+content="([^"]+)"""").find(html)?.groupValues?.get(1)
        ?.replace("&amp;", "&")?.replace("&#x27;", "'")?.trim().orEmpty()
    val author = Regex(""""owner"\s*:\s*\{[^}]*"name"\s*:\s*"([^"]+)"""").find(html)?.groupValues?.get(1)
        ?.let { unescapeFbStr(it) } ?: "facebook"
    val durSec = Regex(""""playable_duration_in_ms"\s*:\s*(\d+)""").find(html)?.groupValues?.get(1)?.toLongOrNull()?.div(1000L) ?: 0L

    val slides = JSONArray().put(JSONObject().put("cover", cover).put("variants", variants))
    return JSONObject()
        .put("platform", Platform.FACEBOOK.id)
        .put("author", author)
        .put("title", title)
        .put("duration_sec", durSec)
        .put("is_short", isShort || (durSec in 1..65))
        .put("audio_url", audioUrl)
        .put("stream_referer", "https://www.facebook.com/")
        .put("grab_slides", slides)
}

/** Zero-dependency Android XmlPullParser for Facebook DASH XML manifests. */
private fun parseDashManifestXml(xml: String): Pair<List<Pair<Int, String>>, String> {
    val videos = ArrayList<Pair<Int, String>>()
    var bestAudio = ""
    var bestAudioBw = -1
    try {
        val parser = Xml.newPullParser()
        parser.setInput(StringReader(xml))
        var curMime = ""
        var curHeight = 0
        var curBw = 0
        var inBaseUrl = false
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> when (parser.name) {
                    "AdaptationSet" -> {
                        val m = parser.getAttributeValue(null, "mimeType")
                        if (!m.isNullOrBlank()) curMime = m
                    }
                    "Representation" -> {
                        val m = parser.getAttributeValue(null, "mimeType")
                        if (!m.isNullOrBlank()) curMime = m
                        curHeight = parser.getAttributeValue(null, "height")?.toIntOrNull() ?: 0
                        curBw = parser.getAttributeValue(null, "bandwidth")?.toIntOrNull() ?: 0
                    }
                    "BaseURL" -> inBaseUrl = true
                }
                XmlPullParser.TEXT -> if (inBaseUrl) {
                    val u = parser.text?.trim().orEmpty()
                    if (u.startsWith("https://")) {
                        if (curMime.startsWith("audio/")) {
                            if (curBw > bestAudioBw) {
                                bestAudioBw = curBw
                                bestAudio = u
                            }
                        } else if (curMime.startsWith("video/")) {
                            videos.add(curHeight to u)
                        }
                    }
                }
                XmlPullParser.END_TAG -> if (parser.name == "BaseURL") inBaseUrl = false
            }
            event = parser.next()
        }
    } catch (_: Exception) {}
    return videos.sortedByDescending { it.first }.distinctBy { it.first } to bestAudio
}

// ---------------------------------------------------------------------------
// 4. YOUTUBE (Shorts & Long-form — Strictly Public Non-DRM Streams)
// ---------------------------------------------------------------------------
private data class YtClientProfile(
    val clientName: String,
    val clientNameId: String,
    val clientVersion: String,
    val userAgent: String
)

/** Lightweight 1-byte Range pre-flight to verify a public googlevideo URL is reachable (not 403). */
private fun probeStreamReachable(url: String, userAgent: String, referer: String): Boolean {
    if (!url.startsWith("https://")) return false
    var conn: HttpURLConnection? = null
    return try {
        val headers = LinkedHashMap<String, String>()
        headers["Range"] = "bytes=0-0"
        if (referer.isNotEmpty()) headers["Referer"] = referer
        conn = connect(url, userAgent, connectMs = 4000, readMs = 5000, headers = headers)
        conn.responseCode in 200..299
    } catch (_: Exception) {
        false
    } finally {
        conn?.disconnect()
    }
}

private fun firstVariantReachable(postJson: JSONObject): Boolean {
    val slides = postJson.optJSONArray("grab_slides") ?: return false
    val firstSlide = slides.optJSONObject(0) ?: return false
    val variants = firstSlide.optJSONArray("variants") ?: return false
    val firstVar = variants.optJSONObject(0) ?: return false
    val url = firstVar.optString("url")
    val kind = firstVar.optString("kind")
    val ua = firstVar.optString("ua").ifBlank { postJson.optString("stream_ua").ifBlank { UA } }
    val ref = firstVar.optString("referer").ifBlank { "https://www.youtube.com/" }
    // HLS master manifests are tiny text files; verify directly without Range header
    if (kind == "hls") {
        var conn: HttpURLConnection? = null
        return try {
            conn = connect(url, ua, connectMs = 4000, readMs = 5000, headers = mapOf("Referer" to ref))
            conn.responseCode in 200..299
        } catch (_: Exception) {
            false
        } finally {
            conn?.disconnect()
        }
    }
    return probeStreamReachable(url, ua, ref)
}

private fun extractYouTube(target: MediaTarget): JSONObject? {
    // Stage 1: InnerTube public player clients with matching X-YouTube-Client-Name + bound stream User-Agent
    val clients = listOf(
        YtClientProfile(
            "ANDROID_VR",
            "28",
            "1.65.10",
            "com.google.android.apps.youtube.vr.oculus/1.65.10 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip"
        ),
        YtClientProfile(
            "VISIONOS",
            "101",
            "1.02",
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 15_7_3) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/26.0 Safari/605.1.15"
        ),
        YtClientProfile(
            "TVHTML5_SIMPLY_EMBEDDED_PLAYER",
            "85",
            "2.0",
            UA
        ),
        YtClientProfile(
            "WEB_EMBEDDED_PLAYER",
            "56",
            "2.20260708.00.00",
            UA
        )
    )
    var fallbackCandidate: JSONObject? = null
    for (profile in clients) {
        val candidate = fetchYtInnerTube(target, profile) ?: continue
        if (firstVariantReachable(candidate)) return candidate
        if (fallbackCandidate == null) fallbackCandidate = candidate
    }
    // Stage 2: Public watch/shorts page ytInitialPlayerResponse fallback
    fetchYtPageJson(target)?.let { candidate ->
        if (firstVariantReachable(candidate)) return candidate
        if (fallbackCandidate == null) fallbackCandidate = candidate
    }
    return fallbackCandidate
}

private fun fetchYtInnerTube(target: MediaTarget, profile: YtClientProfile): JSONObject? {
    var conn: HttpURLConnection? = null
    return try {
        val body = JSONObject().apply {
            put("videoId", target.id)
            put("contentCheckOk", true)
            put("racyCheckOk", true)
            put("context", JSONObject().apply {
                put("client", JSONObject().apply {
                    put("clientName", profile.clientName)
                    put("clientVersion", profile.clientVersion)
                    put("hl", "en")
                    put("gl", "US")
                    if (profile.clientName == "VISIONOS") {
                        put("deviceMake", "Apple")
                        put("deviceModel", "RealityDevice17,1")
                        put("osName", "visionOS")
                        put("osVersion", "26.5.23O471")
                    }
                    if (profile.clientName == "ANDROID_VR") {
                        put("deviceMake", "Oculus")
                        put("deviceModel", "Quest 3")
                        put("androidSdkVersion", 32)
                        put("osName", "Android")
                        put("osVersion", "12L")
                    }
                })
                if (profile.clientName == "TVHTML5_SIMPLY_EMBEDDED_PLAYER" || profile.clientName == "WEB_EMBEDDED_PLAYER") {
                    put("thirdParty", JSONObject().put("embedUrl", "https://www.youtube.com/"))
                }
            })
        }
        conn = connect(
            "https://www.youtube.com/youtubei/v1/player?prettyPrint=false",
            profile.userAgent,
            connectMs = 7000,
            readMs = 12000,
            headers = mapOf(
                "Content-Type" to "application/json",
                "Origin" to "https://www.youtube.com",
                "Referer" to "https://www.youtube.com/",
                "X-YouTube-Client-Name" to profile.clientNameId,
                "X-YouTube-Client-Version" to profile.clientVersion,
                "Accept-Language" to "en-US,en;q=0.9"
            )
        )
        conn.requestMethod = "POST"
        conn.doOutput = true
        conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
        if (conn.responseCode !in 200..299) return null
        val resp = JSONObject(readBody(conn))
        parseYouTubePlayerResponse(resp, target, profile.userAgent)
    } catch (_: Exception) {
        null
    } finally {
        conn?.disconnect()
    }
}

private fun fetchYtPageJson(target: MediaTarget): JSONObject? {
    var conn: HttpURLConnection? = null
    return try {
        conn = connect(
            target.canonicalUrl(),
            UA,
            connectMs = 7000,
            readMs = 12000,
            headers = mapOf("Accept-Language" to "en-US,en;q=0.9")
        )
        if (conn.responseCode !in 200..299) return null
        val html = readBody(conn)
        val m = Regex("""var\s+ytInitialPlayerResponse\s*=\s*(\{.*?\});""", RegexOption.DOT_MATCHES_ALL).find(html)
            ?: return null
        parseYouTubePlayerResponse(JSONObject(m.groupValues[1]), target, UA)
    } catch (_: Exception) {
        null
    } finally {
        conn?.disconnect()
    }
}

fun parseYouTubePlayerResponse(resp: JSONObject, target: MediaTarget, streamUa: String = UA): JSONObject? {
    val status = resp.optJSONObject("playabilityStatus")?.optString("status").orEmpty()
    if (status != "OK") return null
    val streaming = resp.optJSONObject("streamingData") ?: return null
    val details = resp.optJSONObject("videoDetails") ?: JSONObject()

    val progressive = streaming.optJSONArray("formats").objects()
    val adaptive = streaming.optJSONArray("adaptiveFormats").objects()

    // Strictly skip DRM-protected or cipher-only streams
    val usableAdaptive = adaptive.filter { it.optString("url").startsWith("https://") && !it.has("drmFamilies") }
    val usableProg = progressive.filter { it.optString("url").startsWith("https://") && !it.has("drmFamilies") }

    // Best AAC/M4A audio track for universal MediaMuxer MP4 compatibility
    val bestM4aAudio = usableAdaptive
        .filter { it.optString("mimeType").startsWith("audio/mp4") }
        .maxByOrNull { it.optInt("bitrate", 0) }
    val bestAudioUrl = bestM4aAudio?.optString("url").orEmpty()
    val audioBytes = bestM4aAudio?.optString("contentLength")?.toLongOrNull() ?: 0L

    val variants = JSONArray()
    val seenHeights = HashSet<Int>()

    // 1. Pair H.264/HEVC MP4 video with best M4A audio (universally supported by Android MediaMuxer MP4)
    if (bestAudioUrl.startsWith("https://")) {
        val mp4Videos = usableAdaptive
            .filter {
                val mime = it.optString("mimeType")
                mime.startsWith("video/mp4") && (
                    mime.contains("avc1") ||
                    mime.contains("hvc1") ||
                    mime.contains("hev1")
                )
            }
            .sortedWith(
                compareByDescending<JSONObject> { it.optInt("height", 0) }
                    .thenByDescending {
                        val m = it.optString("mimeType")
                        if (m.contains("avc1") || m.contains("hvc1")) 1 else 0
                    }
                    .thenByDescending { it.optInt("fps", 30) }
            )

        for (v in mp4Videos) {
            val h = v.optInt("height", 0)
            if (h <= 0 || !seenHeights.add(h)) continue
            val fps = v.optInt("fps", 30)
            val label = if (fps > 35) "${h}p${fps}" else "${h}p"
            val vBytes = v.optString("contentLength").toLongOrNull() ?: 0L
            variants.put(
                JSONObject()
                    .put("label", label)
                    .put("url", v.optString("url"))
                    .put("audio_url", bestAudioUrl)
                    .put("kind", "dash")
                    .put("height", h)
                    .put("bytes", vBytes + audioBytes)
                    .put("ua", streamUa)
                    .put("referer", "https://www.youtube.com/")
            )
        }
    }

    // 2. Include progressive MP4 fallback (typically 360p/720p)
    usableProg
        .filter { it.optString("mimeType").startsWith("video/mp4") }
        .sortedByDescending { it.optInt("height", 0) }
        .forEach { v ->
            val h = v.optInt("height", 360)
            if (seenHeights.add(h)) {
                val bytes = v.optString("contentLength").toLongOrNull() ?: 0L
                variants.put(
                    JSONObject()
                        .put("label", "${h}p")
                        .put("url", v.optString("url"))
                        .put("kind", "progressive")
                        .put("height", h)
                        .put("bytes", bytes)
                        .put("ua", streamUa)
                        .put("referer", "https://www.youtube.com/")
                )
            }
        }

    // 3. HLS manifest option (e.g. IOS client public HLS stream — works reliably on long videos)
    val hlsUrl = streaming.optString("hlsManifestUrl")
    if (hlsUrl.startsWith("https://")) {
        variants.put(
            JSONObject()
                .put("label", "HD Stream")
                .put("url", hlsUrl)
                .put("kind", "hls")
                .put("height", 1080)
                .put("ua", streamUa)
                .put("referer", "https://www.youtube.com/")
        )
    }

    if (variants.length() == 0 && bestAudioUrl.isEmpty()) return null

    val thumbs = details.optJSONObject("thumbnail")?.optJSONArray("thumbnails").objects()
    val cover = thumbs.lastOrNull()?.optString("url").orEmpty()
        .ifBlank { "https://i.ytimg.com/vi/${target.id}/hqdefault.jpg" }
    val durSec = details.optString("lengthSeconds").toLongOrNull() ?: 0L

    val slides = JSONArray().put(JSONObject().put("cover", cover).put("variants", variants))
    return JSONObject()
        .put("platform", Platform.YOUTUBE.id)
        .put("author", details.optString("author").ifBlank { "youtube" })
        .put("title", details.optString("title"))
        .put("duration_sec", durSec)
        .put("is_short", target.isShort || (durSec in 1..62))
        .put("audio_url", bestAudioUrl)
        .put("stream_ua", streamUa)
        .put("stream_referer", "https://www.youtube.com/")
        .put("grab_slides", slides)
}
