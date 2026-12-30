package com.grab

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.StatFs
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Zero-FFmpeg Native Media Stream Engine v4.5 for Grab:
 * - HTTP Keep-Alive connection pooling (8 persistent sockets)
 * - Chunked Range downloader with exponential backoff & 200-vs-206 corruption guard
 * - Concurrent 2-track DASH downloader (video + audio fetched simultaneously)
 * - 4-worker parallel HLS (.m3u8) segment fetcher with ordered assembly
 * - PTS-interleaved native MediaExtractor + MediaMuxer lossless MP4 merger
 * - Atomic MediaStore IS_PENDING commits (zero corrupt gallery thumbnails)
 * - Live throughput (MB/s) + ETA telemetry
 */
object StreamDownloader {
    private const val CHUNK_BYTES = 8L * 1024L * 1024L // 8 MB range chunks
    private const val HLS_WORKERS = 4

    private fun isFatalHttp(msg: String?): Boolean =
        msg == "HTTP 400" || msg == "HTTP 401" || msg == "HTTP 403" || msg == "HTTP 404" || msg == "HTTP 410"

    /** Removes stale grab_* cache files older than 2 hours (e.g. left after an OS kill). */
    fun pruneStaleCache(cacheDir: File) {
        val cutoff = System.currentTimeMillis() - 2L * 3600L * 1000L
        try {
            cacheDir.listFiles()?.forEach { f ->
                if (f.name.startsWith("grab_") || f.name.startsWith("tmp_") || f.name.startsWith("rg_")) {
                    if (f.lastModified() in 1L until cutoff) f.deleteRecursively()
                }
            }
        } catch (_: Exception) {}
    }

    init {
        try {
            System.setProperty("http.keepAlive", "true")
            System.setProperty("http.maxConnections", "8")
        } catch (_: Exception) {}
    }

    fun formatSpeedEta(bytesPerSec: Long, remainingBytes: Long): String {
        if (bytesPerSec <= 1024L) return "Holding stream · saving to Downloads/Grab"
        val speedStr = when {
            bytesPerSec >= 1024L * 1024L -> String.format("%.1f MB/s", bytesPerSec / (1024.0 * 1024.0))
            else -> "${bytesPerSec / 1024L} KB/s"
        }
        val etaSec = if (remainingBytes > 0L) (remainingBytes / bytesPerSec).coerceIn(1L, 3599L) else 0L
        val etaStr = when {
            etaSec >= 60L -> "${etaSec / 60}m ${etaSec % 60}s left"
            etaSec > 0L -> "${etaSec}s left"
            else -> ""
        }
        return if (etaStr.isNotEmpty()) "$speedStr · $etaStr" else speedStr
    }

    private fun checkDiskSpace(dir: File, requiredBytes: Long) {
        if (requiredBytes <= 0L) return
        val stat = StatFs(dir.path)
        val avail = stat.availableBytes
        if (avail < requiredBytes) {
            val needMb = (requiredBytes / (1024 * 1024)).coerceAtLeast(1)
            val haveMb = (avail / (1024 * 1024)).coerceAtLeast(0)
            throw IOException("Not enough free storage (need ~${needMb} MB, available ${haveMb} MB).")
        }
    }

    private fun buildHeaders(referer: String, extra: Map<String, String> = emptyMap()): Map<String, String> {
        val map = LinkedHashMap<String, String>()
        map["Accept-Encoding"] = "identity"
        if (referer.isNotBlank()) map["Referer"] = referer
        map.putAll(extra)
        return map
    }

    private fun probeRangeByte0(url: String, userAgent: String, referer: String): Pair<Long, Boolean> {
        var conn: HttpURLConnection? = null
        return try {
            conn = connect(
                url,
                userAgent,
                connectMs = 8000,
                readMs = 12000,
                headers = buildHeaders(referer, mapOf("Range" to "bytes=0-0"))
            )
            val code = conn.responseCode
            if (code == 206) {
                val cr = conn.getHeaderField("Content-Range").orEmpty()
                val total = Regex("""/(\d+)""").find(cr)?.groupValues?.get(1)?.toLongOrNull() ?: -1L
                try { conn.inputStream.use { it.read() } } catch (_: Exception) {}
                if (total > 0L) total to true else -1L to false
            } else if (code in 200..299) {
                val len = conn.contentLengthLong
                len to false
            } else {
                -1L to false
            }
        } catch (_: Exception) {
            -1L to false
        } finally {
            conn?.disconnect()
        }
    }

    private fun probeRemote(url: String, userAgent: String = UA, referer: String = ""): Pair<Long, Boolean> {
        // googlevideo.com rejects HEAD but supports 206 Range requests — probe byte 0-0 to unlock 8 MB chunked streaming!
        if (url.contains("googlevideo.com", ignoreCase = true)) {
            return probeRangeByte0(url, userAgent, referer)
        }
        var headConn: HttpURLConnection? = null
        val headRes = try {
            headConn = connect(url, userAgent, connectMs = 8000, readMs = 12000, headers = buildHeaders(referer))
            headConn.requestMethod = "HEAD"
            if (headConn.responseCode in 200..299) {
                val len = headConn.contentLengthLong
                val ranges = headConn.getHeaderField("Accept-Ranges")?.contains("bytes", true) == true
                len to ranges
            } else {
                -1L to false
            }
        } catch (_: Exception) {
            -1L to false
        } finally {
            headConn?.disconnect()
        }
        return if (headRes.first > 0L) headRes else probeRangeByte0(url, userAgent, referer)
    }

    /** Downloads a URL to disk using chunked HTTP Range requests (or retried GET) with custom UA/Referer. */
    fun downloadFileChunked(
        url: String,
        dest: File,
        cancel: AtomicBoolean,
        userAgent: String = UA,
        referer: String = "",
        onBytes: ((done: Long, total: Long) -> Unit)? = null,
        onProgress: (Int) -> Unit
    ) {
        val (total, supportsRange) = probeRemote(url, userAgent, referer)

        if (!supportsRange || total <= CHUNK_BYTES) {
            var attempts = 0
            while (attempts < 4) {
                attempts++
                var conn: HttpURLConnection? = null
                try {
                    if (cancel.get()) throw InterruptedException("Cancelled")
                    conn = connect(url, userAgent, connectMs = 12000, readMs = 45000, headers = buildHeaders(referer))
                    val code = conn.responseCode
                    if (code !in 200..299) throw IOException("HTTP $code")
                    val len = conn.contentLengthLong.takeIf { it > 0 } ?: total
                    conn.inputStream.use { input ->
                        BufferedOutputStream(FileOutputStream(dest), 131072).use { out ->
                            val buf = ByteArray(65536)
                            var done = 0L
                            var lastPct = -1
                            var lastTick = 0L
                            while (true) {
                                if (cancel.get()) throw InterruptedException("Cancelled")
                                val n = input.read(buf)
                                if (n < 0) break
                                out.write(buf, 0, n)
                                done += n
                                val now = System.currentTimeMillis()
                                if (now - lastTick >= 180L) {
                                    lastTick = now
                                    onBytes?.invoke(done, len)
                                }
                                if (len > 0) {
                                    val p = ((done * 100) / len).toInt().coerceIn(0, 100)
                                    if (p != lastPct) { lastPct = p; onProgress(p) }
                                }
                            }
                            onBytes?.invoke(done, len)
                        }
                    }
                    return
                } catch (e: InterruptedException) {
                    throw e
                } catch (e: Exception) {
                    if (attempts >= 4 || isFatalHttp(e.message)) throw e
                    try { Thread.sleep(350L * (1 shl (attempts - 1))) } catch (_: InterruptedException) { throw InterruptedException("Cancelled") }
                } finally {
                    conn?.disconnect()
                }
            }
            return
        }

        // Chunked Range download (resumable per chunk with exponential backoff & 200-vs-206 guard)
        BufferedOutputStream(FileOutputStream(dest), 131072).use { out ->
            var offset = 0L
            var lastPct = -1
            var lastTick = 0L
            val buf = ByteArray(65536)
            while (offset < total) {
                if (cancel.get()) throw InterruptedException("Cancelled")
                val targetEnd = (offset + CHUNK_BYTES - 1).coerceAtMost(total - 1)
                var attempts = 0
                var chunkDone = false
                while (!chunkDone && attempts < 4) {
                    attempts++
                    var conn: HttpURLConnection? = null
                    try {
                        conn = connect(
                            url,
                            userAgent,
                            connectMs = 12000,
                            readMs = 45000,
                            headers = buildHeaders(referer, mapOf("Range" to "bytes=$offset-$targetEnd"))
                        )
                        val code = conn.responseCode
                        if (code == 200 && offset > 0L) {
                            throw IOException("Server ignored Range header at offset $offset")
                        }
                        if (code != 206 && code != 200) throw IOException("HTTP $code")
                        var chunkRead = 0L
                        conn.inputStream.use { input ->
                            while (true) {
                                if (cancel.get()) throw InterruptedException("Cancelled")
                                val n = input.read(buf)
                                if (n < 0) break
                                out.write(buf, 0, n)
                                chunkRead += n
                                offset += n
                                val now = System.currentTimeMillis()
                                if (now - lastTick >= 180L) {
                                    lastTick = now
                                    onBytes?.invoke(offset, total)
                                }
                                val p = ((offset * 100) / total).toInt().coerceIn(0, 100)
                                if (p != lastPct) { lastPct = p; onProgress(p) }
                            }
                        }
                        if (chunkRead == 0L) throw IOException("Empty chunk returned at offset $offset")
                        chunkDone = true
                    } catch (e: InterruptedException) {
                        throw e
                    } catch (e: Exception) {
                        if (attempts >= 4 || isFatalHttp(e.message)) throw e
                        try { Thread.sleep(350L * (1 shl (attempts - 1))) } catch (_: InterruptedException) { throw InterruptedException("Cancelled") }
                    } finally {
                        conn?.disconnect()
                    }
                }
            }
            onBytes?.invoke(offset, total)
        }
        if (total > 0L && dest.length() != total) {
            throw IOException("Incomplete download (${dest.length()}/$total bytes)")
        }
    }

    /** Downloads a progressive MP4/JPG directly with custom UA/Referer and atomic MediaStore commit. */
    fun downloadProgressive(
        c: Context,
        url: String,
        fileName: String,
        mimeType: String,
        userAgent: String = UA,
        referer: String = "",
        cancel: AtomicBoolean,
        onProgress: (percent: Int, stage: String, detail: String) -> Unit
    ): Uri {
        val stamp = System.currentTimeMillis()
        val ext = if (mimeType.startsWith("image/")) "jpg" else "mp4"
        val tmp = File(c.cacheDir, "grab_prog_$stamp.$ext")
        val startMs = System.currentTimeMillis()
        try {
            onProgress(1, "Grabbing media", "Connecting to stream…")
            downloadFileChunked(
                url,
                tmp,
                cancel,
                userAgent = userAgent,
                referer = referer,
                onBytes = { done, total ->
                    val elapsed = ((System.currentTimeMillis() - startMs) / 1000.0).coerceAtLeast(0.25)
                    val bps = (done / elapsed).toLong()
                    val rem = if (total > 0L) (total - done).coerceAtLeast(0L) else 0L
                    val pct = if (total > 0L) ((done * 94L) / total).toInt().coerceIn(1, 94) else 50
                    onProgress(pct, "Grabbing media", formatSpeedEta(bps, rem))
                },
                onProgress = { p -> onProgress((p * 94) / 100, "Grabbing media", "Downloading to Downloads/Grab") }
            )
            if (cancel.get()) throw InterruptedException("Cancelled")
            onProgress(96, "Saving to Grab", "Finalizing MediaStore entry…")
            val uri = commitToMediaStore(c, tmp, fileName, mimeType, "media")
            onProgress(100, "Saved", "Ready in Downloads/Grab")
            return uri
        } finally {
            tmp.delete()
        }
    }

    /**
     * Concurrently downloads DASH video + audio tracks in parallel, then losslessly muxes
     * them into a PTS-interleaved MP4 via native MediaExtractor + MediaMuxer.
     */
    fun downloadSplitDash(
        c: Context,
        variant: VideoVariant,
        fileName: String,
        cancel: AtomicBoolean,
        onProgress: (percent: Int, stage: String, detail: String) -> Unit
    ): Uri {
        val audioUrl = variant.audioUrl ?: throw IOException("Missing audio track URL")
        checkDiskSpace(c.cacheDir, (variant.estimatedBytes * 32L) / 10L)

        val stamp = System.currentTimeMillis()
        val vidFile = File(c.cacheDir, "grab_v_$stamp.mp4")
        val audFile = File(c.cacheDir, "grab_a_$stamp.m4a")
        val outFile = File(c.cacheDir, "grab_mux_$stamp.mp4")

        val pool = Executors.newFixedThreadPool(2)
        val vDone = AtomicLong(0L)
        val vTotal = AtomicLong(variant.estimatedBytes.coerceAtLeast(1L))
        val aDone = AtomicLong(0L)
        val aTotal = AtomicLong(0L)
        val startMs = System.currentTimeMillis()
        val lastReportMs = AtomicLong(0L)

        fun reportConcurrent() {
            val now = System.currentTimeMillis()
            if (now - lastReportMs.get() < 200L) return
            lastReportMs.set(now)
            val done = vDone.get() + aDone.get()
            val tot = (vTotal.get() + aTotal.get()).coerceAtLeast(1L)
            val pct = ((done * 86L) / tot).toInt().coerceIn(1, 86)
            val elapsedSec = ((now - startMs) / 1000.0).coerceAtLeast(0.25)
            val bps = (done / elapsedSec).toLong()
            val rem = (tot - done).coerceAtLeast(0L)
            onProgress(pct, "Grabbing video + audio", formatSpeedEta(bps, rem))
        }

        try {
            onProgress(1, "Grabbing video + audio", "Connecting parallel streams…")
            val vidTask = pool.submit(Callable {
                downloadFileChunked(
                    variant.url,
                    vidFile,
                    cancel,
                    userAgent = variant.userAgent,
                    referer = variant.referer,
                    onBytes = { d, t ->
                        vDone.set(d)
                        if (t > 0L) vTotal.set(t)
                        reportConcurrent()
                    },
                    onProgress = { reportConcurrent() }
                )
            })
            val audTask = pool.submit(Callable {
                downloadFileChunked(
                    audioUrl,
                    audFile,
                    cancel,
                    userAgent = variant.userAgent,
                    referer = variant.referer,
                    onBytes = { d, t ->
                        aDone.set(d)
                        if (t > 0L) aTotal.set(t)
                        reportConcurrent()
                    },
                    onProgress = { reportConcurrent() }
                )
            })

            try {
                vidTask.get()
                audTask.get()
            } catch (e: Exception) {
                cancel.set(true)
                vidTask.cancel(true)
                audTask.cancel(true)
                val cause = e.cause ?: e
                if (cause is InterruptedException) throw cause
                throw IOException(cause.message ?: "Stream download failed", cause)
            }
            if (cancel.get()) throw InterruptedException("Cancelled")

            onProgress(89, "Muxing lossless MP4", "Interleaving video & audio tracks…")
            muxVideoAndAudioInterleaved(vidFile, audFile, outFile, cancel)
            if (cancel.get()) throw InterruptedException("Cancelled")

            onProgress(96, "Saving to Grab", "Finalizing MediaStore entry…")
            val uri = commitToMediaStore(c, outFile, fileName, "video/mp4", "media")
            onProgress(100, "Saved", "Ready in Downloads/Grab")
            return uri
        } finally {
            pool.shutdownNow()
            vidFile.delete()
            audFile.delete()
            outFile.delete()
        }
    }

    /** Downloads an HLS (.m3u8) playlist using a 4-worker parallel segment pool and remuxes to MP4. */
    fun downloadHls(
        c: Context,
        playlistUrl: String,
        fileName: String,
        cancel: AtomicBoolean,
        userAgent: String = UA,
        referer: String = "",
        onProgress: (percent: Int, stage: String, detail: String) -> Unit
    ): Uri {
        val stamp = System.currentTimeMillis()
        val segDir = File(c.cacheDir, "grab_hls_segs_$stamp").apply { mkdirs() }
        val rawStream = File(c.cacheDir, "grab_hls_$stamp.ts")
        val outFile = File(c.cacheDir, "grab_hls_$stamp.mp4")
        val pool = Executors.newFixedThreadPool(HLS_WORKERS)
        try {
            onProgress(2, "Reading stream", "Parsing HLS playlist…")
            var targetPlaylist = playlistUrl
            var text = fetchText(targetPlaylist, userAgent, referer)

            var audioPlaylistUrl: String? = null
            if (text.contains("#EXT-X-STREAM-INF")) {
                var bestScore = -1L
                var bestUrl: String? = null
                var bestAudioGroup: String? = null
                val audioGroups = HashMap<String, String>()
                val lines = text.lines()
                val masterBase = URL(targetPlaylist)
                for (line in lines) {
                    val t = line.trim()
                    if (t.startsWith("#EXT-X-MEDIA:") && t.contains("TYPE=AUDIO")) {
                        val gid = Regex("""GROUP-ID="([^"]+)"""").find(t)?.groupValues?.get(1) ?: "default"
                        val uri = Regex("""URI="([^"]+)"""").find(t)?.groupValues?.get(1)
                        val isDef = t.contains("DEFAULT=YES")
                        if (uri != null && (!audioGroups.containsKey(gid) || isDef)) {
                            audioGroups[gid] = URL(masterBase, uri).toString()
                        }
                    }
                }
                for (i in lines.indices) {
                    val line = lines[i].trim()
                    if (line.startsWith("#EXT-X-STREAM-INF")) {
                        val bw = Regex("""BANDWIDTH=(\d+)""").find(line)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                        val codecs = Regex("""CODECS="([^"]+)"""").find(line)?.groupValues?.get(1).orEmpty()
                        // Prefer H.264/HEVC over AV1/VP9 for 100% MediaMuxer MP4 compatibility
                        val codecBonus = if (codecs.isEmpty() || codecs.contains("avc1") || codecs.contains("hvc1")) 1_000_000_000L else 0L
                        val score = codecBonus + bw
                        val next = lines.getOrNull(i + 1)?.trim().orEmpty()
                        if (next.isNotEmpty() && !next.startsWith("#") && score > bestScore) {
                            bestScore = score
                            bestUrl = URL(masterBase, next).toString()
                            bestAudioGroup = Regex("""AUDIO="([^"]+)"""").find(line)?.groupValues?.get(1)
                        }
                    }
                }
                if (bestUrl != null) {
                    targetPlaylist = bestUrl
                    text = fetchText(targetPlaylist, userAgent, referer)
                    audioPlaylistUrl = if (bestAudioGroup != null) audioGroups[bestAudioGroup] else audioGroups.values.firstOrNull()
                }
            }

            val segments = ArrayList<String>()
            val base = URL(targetPlaylist)
            Regex("""#EXT-X-MAP:URI="([^"]+)"""").find(text)?.groupValues?.get(1)?.let {
                segments.add(URL(base, it).toString())
            }
            text.lines().forEach { line ->
                val t = line.trim()
                if (t.isNotEmpty() && !t.startsWith("#")) {
                    segments.add(URL(base, t).toString())
                }
            }
            if (segments.isEmpty()) throw IOException("No stream segments found in HLS playlist.")

            val completed = AtomicInteger(0)
            val totalBytes = AtomicLong(0L)
            val startMs = System.currentTimeMillis()
            val segFiles = Array(segments.size) { i -> File(segDir, "seg_$i.bin") }

            val futures = segments.mapIndexed { idx, segUrl ->
                pool.submit(Callable {
                    var attempts = 0
                    while (attempts < 3) {
                        attempts++
                        if (cancel.get()) throw InterruptedException("Cancelled")
                        var conn: HttpURLConnection? = null
                        try {
                            conn = connect(segUrl, userAgent, connectMs = 10000, readMs = 20000, headers = buildHeaders(referer))
                            val code = conn.responseCode
                            if (code !in 200..299) throw IOException("Segment HTTP $code")
                            conn.inputStream.use { input ->
                                BufferedOutputStream(FileOutputStream(segFiles[idx]), 32768).use { out ->
                                    val buf = ByteArray(32768)
                                    while (true) {
                                        if (cancel.get()) throw InterruptedException("Cancelled")
                                        val n = input.read(buf)
                                        if (n < 0) break
                                        out.write(buf, 0, n)
                                        totalBytes.addAndGet(n.toLong())
                                    }
                                }
                            }
                            val doneCount = completed.incrementAndGet()
                            val pct = 5 + (doneCount * 82) / segments.size
                            val elapsed = ((System.currentTimeMillis() - startMs) / 1000.0).coerceAtLeast(0.25)
                            val bps = (totalBytes.get() / elapsed).toLong()
                            val estRem = if (doneCount > 0) ((totalBytes.get() / doneCount) * (segments.size - doneCount)) else 0L
                            onProgress(pct.coerceIn(5, 87), "Grabbing HLS ($doneCount/${segments.size})", formatSpeedEta(bps, estRem))
                            return@Callable Unit
                        } catch (e: InterruptedException) {
                            throw e
                        } catch (e: Exception) {
                            if (attempts >= 3) throw e
                            try { Thread.sleep(300L * attempts) } catch (_: InterruptedException) { throw InterruptedException("Cancelled") }
                        } finally {
                            conn?.disconnect()
                        }
                    }
                })
            }

            try {
                futures.forEach { it.get() }
            } catch (e: Exception) {
                cancel.set(true)
                futures.forEach { it.cancel(true) }
                val cause = e.cause ?: e
                if (cause is InterruptedException) throw cause
                throw IOException(cause.message ?: "HLS segment failed", cause)
            }
            if (cancel.get()) throw InterruptedException("Cancelled")

            // Assemble segments in strict order
            BufferedOutputStream(FileOutputStream(rawStream), 131072).use { out ->
                val buf = ByteArray(65536)
                for (sf in segFiles) {
                    if (cancel.get()) throw InterruptedException("Cancelled")
                    sf.inputStream().use { input ->
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                        }
                    }
                    sf.delete()
                }
            }

            val rawAudio = File(c.cacheDir, "grab_hls_a_$stamp.bin")
            var hasSeparateAudio = false
            if (!audioPlaylistUrl.isNullOrBlank()) {
                try {
                    onProgress(88, "Grabbing HLS audio", "Fetching synced audio track…")
                    val aText = fetchText(audioPlaylistUrl, userAgent, referer)
                    val aBase = URL(audioPlaylistUrl)
                    val aSegs = ArrayList<String>()
                    Regex("""#EXT-X-MAP:URI="([^"]+)"""").find(aText)?.groupValues?.get(1)?.let {
                        aSegs.add(URL(aBase, it).toString())
                    }
                    aText.lines().forEach { line ->
                        val t = line.trim()
                        if (t.isNotEmpty() && !t.startsWith("#")) aSegs.add(URL(aBase, t).toString())
                    }
                    if (aSegs.isNotEmpty()) {
                        val aFiles = Array(aSegs.size) { i -> File(segDir, "aseg_$i.bin") }
                        val aFutures = aSegs.mapIndexed { idx, segUrl ->
                            pool.submit(Callable {
                                var att = 0
                                while (att < 3) {
                                    att++
                                    if (cancel.get()) throw InterruptedException("Cancelled")
                                    var conn: HttpURLConnection? = null
                                    try {
                                        conn = connect(segUrl, userAgent, connectMs = 10000, readMs = 25000, headers = buildHeaders(referer))
                                        if (conn.responseCode !in 200..299) throw IOException("Audio segment HTTP ${conn.responseCode}")
                                        conn.inputStream.use { input ->
                                            BufferedOutputStream(FileOutputStream(aFiles[idx]), 32768).use { out ->
                                                input.copyTo(out, 32768)
                                            }
                                        }
                                        return@Callable Unit
                                    } catch (e: InterruptedException) {
                                        throw e
                                    } catch (e: Exception) {
                                        if (att >= 3) throw e
                                        Thread.sleep(250L * att)
                                    } finally {
                                        conn?.disconnect()
                                    }
                                }
                            })
                        }
                        aFutures.forEach { it.get() }
                        BufferedOutputStream(FileOutputStream(rawAudio), 131072).use { out ->
                            for (af in aFiles) {
                                af.inputStream().use { it.copyTo(out, 65536) }
                                af.delete()
                            }
                        }
                        hasSeparateAudio = rawAudio.length() > 0L
                    }
                } catch (_: Exception) {
                    hasSeparateAudio = false
                }
            }

            onProgress(92, "Remuxing MP4", if (hasSeparateAudio) "Muxing video & audio tracks…" else "Packaging fast-start container…")
            val finalFile = try {
                if (hasSeparateAudio) {
                    muxVideoAndAudioInterleaved(rawStream, rawAudio, outFile, cancel)
                } else {
                    remuxSingleFileToMp4(rawStream, outFile, cancel)
                }
                outFile
            } catch (_: Exception) {
                rawStream
            } finally {
                rawAudio.delete()
            }

            onProgress(96, "Saving to Grab", "Finalizing MediaStore entry…")
            val uri = commitToMediaStore(c, finalFile, fileName, "video/mp4", "media")
            onProgress(100, "Saved", "Ready in Downloads/Grab")
            return uri
        } finally {
            pool.shutdownNow()
            segDir.deleteRecursively()
            rawStream.delete()
            outFile.delete()
        }
    }

    /** Downloads a direct DASH audio stream (M4A) with live speed/ETA telemetry. */
    fun downloadDirectAudio(
        c: Context,
        audioUrl: String,
        fileName: String,
        cancel: AtomicBoolean,
        userAgent: String = UA,
        referer: String = "",
        onProgress: (percent: Int, detail: String) -> Unit
    ): Uri {
        val stamp = System.currentTimeMillis()
        val tmp = File(c.cacheDir, "grab_da_$stamp.m4a")
        val startMs = System.currentTimeMillis()
        try {
            downloadFileChunked(
                audioUrl,
                tmp,
                cancel,
                userAgent = userAgent,
                referer = referer,
                onBytes = { done, total ->
                    val elapsed = ((System.currentTimeMillis() - startMs) / 1000.0).coerceAtLeast(0.25)
                    val bps = (done / elapsed).toLong()
                    val rem = if (total > 0L) (total - done).coerceAtLeast(0L) else 0L
                    val pct = if (total > 0L) ((done * 94L) / total).toInt().coerceIn(1, 94) else 50
                    onProgress(pct, formatSpeedEta(bps, rem))
                },
                onProgress = { p -> onProgress((p * 94) / 100, "Downloading lossless M4A…") }
            )
            if (cancel.get()) throw InterruptedException("Cancelled")
            onProgress(96, "Saving to Downloads/Grab…")
            val uri = commitToMediaStore(c, tmp, fileName, "audio/mp4", "audio")
            onProgress(100, "Saved")
            return uri
        } finally {
            tmp.delete()
        }
    }

    private fun fetchText(url: String, userAgent: String = UA, referer: String = ""): String {
        var conn: HttpURLConnection? = null
        return try {
            conn = connect(url, userAgent, connectMs = 8000, readMs = 15000, headers = buildHeaders(referer))
            val code = conn.responseCode
            if (code !in 200..299) throw IOException("Playlist HTTP $code")
            readBody(conn)
        } finally {
            conn?.disconnect()
        }
    }

    /**
     * PTS-Interleaved Lossless Muxer: writes video and audio samples in presentation-timestamp
     * order so the resulting MP4 seeks instantaneously and minimizes MediaMuxer buffer RAM.
     */
    private fun muxVideoAndAudioInterleaved(vidFile: File, audFile: File, outFile: File, cancel: AtomicBoolean) {
        val vExt = MediaExtractor()
        val aExt = MediaExtractor()
        var muxer: MediaMuxer? = null
        try {
            vExt.setDataSource(vidFile.path)
            aExt.setDataSource(audFile.path)

            val vTrackIdx = (0 until vExt.trackCount).firstOrNull {
                vExt.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
            } ?: throw IOException("No video track in downloaded stream")
            val aTrackIdx = (0 until aExt.trackCount).firstOrNull {
                aExt.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            }

            vExt.selectTrack(vTrackIdx)
            if (aTrackIdx != null) aExt.selectTrack(aTrackIdx)

            val vFmt = vExt.getTrackFormat(vTrackIdx)
            val aFmt = if (aTrackIdx != null) aExt.getTrackFormat(aTrackIdx) else null
            muxer = MediaMuxer(outFile.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            if (vFmt.containsKey(MediaFormat.KEY_ROTATION)) {
                try { muxer.setOrientationHint(vFmt.getInteger(MediaFormat.KEY_ROTATION)) } catch (_: Exception) {}
            }
            val outV = muxer.addTrack(vFmt)
            val outA = if (aFmt != null) muxer.addTrack(aFmt) else -1
            muxer.start()

            val maxIn = if (vFmt.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                try { vFmt.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) } catch (_: Exception) { 0 }
            } else 0
            val buf = ByteBuffer.allocateDirect(maxOf(2 shl 20, maxIn).coerceAtMost(8 shl 20))
            val info = MediaCodec.BufferInfo()

            var curBuf = buf
            fun readSafe(ext: MediaExtractor): Int {
                return try {
                    ext.readSampleData(curBuf, 0)
                } catch (_: IllegalArgumentException) {
                    if (curBuf.capacity() >= 16 shl 20) throw IOException("Video frame exceeds 16 MB buffer")
                    curBuf = ByteBuffer.allocateDirect((curBuf.capacity() * 2).coerceAtMost(16 shl 20))
                    ext.readSampleData(curBuf, 0)
                }
            }

            var vMore = true
            var aMore = outA >= 0
            var lastVPts = -1L
            var lastAPts = -1L

            while (vMore || aMore) {
                if (cancel.get()) throw InterruptedException("Cancelled")
                val vPts = if (vMore) vExt.sampleTime else Long.MAX_VALUE
                val aPts = if (aMore) aExt.sampleTime else Long.MAX_VALUE

                if (vMore && (!aMore || vPts <= aPts)) {
                    val n = readSafe(vExt)
                    if (n < 0) {
                        vMore = false
                    } else {
                        val flags = if ((vExt.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                            MediaCodec.BUFFER_FLAG_KEY_FRAME
                        } else 0
                        val safePts = if (vPts < 0L) (lastVPts + 1L).coerceAtLeast(0L) else vPts
                        lastVPts = maxOf(lastVPts, safePts)
                        info.set(0, n, safePts, flags)
                        muxer.writeSampleData(outV, curBuf, info)
                        vMore = vExt.advance()
                    }
                } else if (aMore) {
                    val n = readSafe(aExt)
                    if (n < 0) {
                        aMore = false
                    } else {
                        val flags = if ((aExt.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                            MediaCodec.BUFFER_FLAG_KEY_FRAME
                        } else 0
                        val safePts = maxOf(aPts.coerceAtLeast(0L), if (lastAPts >= 0L) lastAPts else 0L)
                        lastAPts = safePts
                        info.set(0, n, safePts, flags)
                        muxer.writeSampleData(outA, curBuf, info)
                        aMore = aExt.advance()
                    }
                }
            }
            muxer.stop()
        } finally {
            try { muxer?.release() } catch (_: Exception) {}
            try { vExt.release() } catch (_: Exception) {}
            try { aExt.release() } catch (_: Exception) {}
        }
    }

    private fun remuxSingleFileToMp4(srcFile: File, outFile: File, cancel: AtomicBoolean) {
        val ext = MediaExtractor()
        var muxer: MediaMuxer? = null
        try {
            ext.setDataSource(srcFile.path)
            muxer = MediaMuxer(outFile.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val map = HashMap<Int, Int>()
            var maxIn = 0
            for (i in 0 until ext.trackCount) {
                val fmt = ext.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("video/") || mime.startsWith("audio/")) {
                    if (mime.startsWith("video/") && fmt.containsKey(MediaFormat.KEY_ROTATION)) {
                        try { muxer.setOrientationHint(fmt.getInteger(MediaFormat.KEY_ROTATION)) } catch (_: Exception) {}
                    }
                    if (fmt.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                        try { maxIn = maxOf(maxIn, fmt.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE)) } catch (_: Exception) {}
                    }
                    ext.selectTrack(i)
                    map[i] = muxer.addTrack(fmt)
                }
            }
            if (map.isEmpty()) throw IOException("No valid audio/video tracks")
            muxer.start()
            val buf = ByteBuffer.allocateDirect(maxOf(2 shl 20, maxIn).coerceAtMost(8 shl 20))
            val info = MediaCodec.BufferInfo()
            while (true) {
                if (cancel.get()) throw InterruptedException("Cancelled")
                val n = ext.readSampleData(buf, 0)
                if (n < 0) break
                val track = ext.sampleTrackIndex
                val target = map[track]
                if (target != null) {
                    val flags = if ((ext.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                        MediaCodec.BUFFER_FLAG_KEY_FRAME
                    } else 0
                    info.set(0, n, ext.sampleTime.coerceAtLeast(0L), flags)
                    muxer.writeSampleData(target, buf, info)
                }
                ext.advance()
            }
            muxer.stop()
        } finally {
            try { muxer?.release() } catch (_: Exception) {}
            try { ext.release() } catch (_: Exception) {}
        }
    }

    /** Atomic MediaStore write using IS_PENDING=1 -> 0 so Gallery never indexes partial files. */
    internal fun commitToMediaStore(c: Context, file: File, name: String, mime: String, libKey: String): Uri {
        val safeName = sanitizeFileName(name, if (mime.startsWith("image/")) "grab_image.jpg" else "grab_media.mp4")
        val values = ContentValues().apply {
            put("_display_name", safeName)
            put("mime_type", mime)
            put("relative_path", "Download/Grab")
            put("is_pending", 1)
        }
        val uri = c.contentResolver.insert(Uri.parse("content://media/external_primary/downloads"), values)
            ?: throw IOException("Could not create MediaStore entry")
        try {
            c.contentResolver.openOutputStream(uri)?.use { out ->
                file.inputStream().use { it.copyTo(out, 131072) }
            } ?: throw IOException("Could not write file to Downloads/Grab")
            val doneValues = ContentValues().apply { put("is_pending", 0) }
            c.contentResolver.update(uri, doneValues, null, null)
        } catch (e: Exception) {
            try { c.contentResolver.delete(uri, null, null) } catch (_: Exception) {}
            throw e
        }
        Library.add(
            c,
            libKey,
            JSONObject()
                .put("id", uri.toString())
                .put("name", safeName)
                .put("size", file.length())
                .put("time", System.currentTimeMillis())
        )
        return uri
    }
}

/** Downloads a progressive video and remuxes its audio track losslessly to Download/Grab without re-encoding. */
fun saveAudio(
    c: Context,
    url: String,
    name: String,
    cancel: AtomicBoolean,
    userAgent: String = UA,
    referer: String = "",
    progress: (Int) -> Unit
) {
    val stamp = System.currentTimeMillis()
    val video = File(c.cacheDir, "tmp_$stamp.mp4")
    val audio = File(c.cacheDir, "tmp_$stamp.m4a")
    try {
        StreamDownloader.downloadFileChunked(
            url, video, cancel, userAgent = userAgent, referer = referer
        ) { p -> progress((p * 88) / 100) }
        if (cancel.get()) throw InterruptedException("Cancelled")
        progress(90)
        val source = MediaExtractor()
        try {
            source.setDataSource(video.path)
            val track = (0 until source.trackCount).firstOrNull {
                source.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: throw IOException("No audio track found in video")
            source.selectTrack(track)
            val muxer = MediaMuxer(audio.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            try {
                val target = muxer.addTrack(source.getTrackFormat(track))
                muxer.start()
                val buffer = ByteBuffer.allocateDirect(1 shl 20)
                val info = MediaCodec.BufferInfo()
                while (true) {
                    if (cancel.get()) throw InterruptedException("Cancelled")
                    val n = source.readSampleData(buffer, 0)
                    if (n < 0) break
                    val flags = if ((source.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                        MediaCodec.BUFFER_FLAG_KEY_FRAME
                    } else 0
                    info.set(0, n, source.sampleTime.coerceAtLeast(0L), flags)
                    muxer.writeSampleData(target, buffer, info)
                    source.advance()
                }
                muxer.stop()
            } finally {
                muxer.release()
            }
        } finally {
            source.release()
        }
        progress(96)
        StreamDownloader.commitToMediaStore(c, audio, name, "audio/mp4", "audio")
        progress(100)
    } finally {
        video.delete()
        audio.delete()
    }
}
