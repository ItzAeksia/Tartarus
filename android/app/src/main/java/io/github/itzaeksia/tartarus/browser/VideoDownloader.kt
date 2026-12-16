package io.github.itzaeksia.tartarus.browser

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.json.JSONObject
import org.mozilla.geckoview.GeckoWebExecutor
import org.mozilla.geckoview.WebRequest

/** A video or audio file found on a page. */
data class MediaItem(
    val url: String,
    /** "hls" for .m3u8 streams, "file" for plain files. */
    val kind: String,
    val mime: String,
    /** Bytes, or -1 when unknown. */
    val size: Long,
    val pageUrl: String,
    val title: String,
) {
    val isAudio: Boolean get() = mime.startsWith("audio/")

    companion object {
        fun from(j: JSONObject, pageUrl: String, title: String) = MediaItem(
            url = j.optString("url"),
            kind = j.optString("kind", "file"),
            mime = j.optString("mime", ""),
            size = j.optLong("size", -1),
            pageUrl = pageUrl,
            title = title,
        )
    }
}

/** One choice in the download sheet: a file, or one quality of a stream. */
data class MediaChoice(
    val item: MediaItem,
    val label: String,
    val detail: String,
    val variant: Hls.Variant?,
    /** Why this one can't be downloaded, if it can't. */
    val blocked: String? = null,
)

/**
 * Downloads videos from any site except YouTube: plain files directly, and
 * HLS streams (.m3u8) segment by segment, decrypted when they use plain
 * AES-128, then joined into one .mp4. DRM-protected video can't be saved.
 */
object VideoDownloader {
    private val NOT_SUPPORTED = Regex("(^|\\.)(youtube\\.com|youtube-nocookie\\.com|googlevideo\\.com|youtu\\.be)$")

    fun supported(pageUrl: String): Boolean {
        val host = Uri.parse(pageUrl).host ?: return false
        return !NOT_SUPPORTED.containsMatchIn(host)
    }

    // ------------------------------------------------------------ fetching

    private class Fetched(val bytes: ByteArray, val status: Int)

    private fun get(url: String, item: MediaItem, private: Boolean, range: Pair<Long, Long>? = null): Fetched {
        val b = WebRequest.Builder(url).referrer(item.pageUrl)
        if (range != null) b.header("Range", "bytes=${range.second}-${range.second + range.first - 1}")
        val flags = if (private) GeckoWebExecutor.FETCH_FLAGS_PRIVATE else GeckoWebExecutor.FETCH_FLAGS_NONE
        val resp = GeckoWebExecutor(Gecko.runtime).fetch(b.build(), flags).poll(TimeUnit.SECONDS.toMillis(60))
            ?: throw java.io.IOException("No response from $url")
        if (resp.statusCode !in 200..299) {
            resp.body?.close()
            throw java.io.IOException("HTTP ${resp.statusCode} for $url")
        }
        val bytes = resp.body?.use { it.readBytes() } ?: ByteArray(0)
        return Fetched(bytes, resp.statusCode)
    }

    private fun getText(url: String, item: MediaItem, private: Boolean) = String(get(url, item, private).bytes, Charsets.UTF_8)

    // ------------------------------------------------------------ choices

    /**
     * Turns found items into choices: each stream's qualities, best first,
     * then plain files. Runs network requests, so call it off the main thread.
     */
    fun choices(items: List<MediaItem>, private: Boolean): List<MediaChoice> {
        val out = ArrayList<MediaChoice>()
        val variantUrls = HashSet<String>()
        val streams = items.filter { it.kind == "hls" }
        val masters = ArrayList<Pair<MediaItem, List<Hls.Variant>>>()
        val medias = ArrayList<Pair<MediaItem, Hls.Media>>()
        for (item in streams) {
            try {
                val text = getText(item.url, item, private)
                if (!Hls.isPlaylist(text)) continue
                if (Hls.isMaster(text)) {
                    val v = Hls.parseMaster(text, item.url)
                    masters += item to v
                    v.forEach { variantUrls += it.url; it.audioUrl?.let { a -> variantUrls += a } }
                } else {
                    medias += item to Hls.parseMedia(text, item.url)
                }
            } catch (_: Exception) {
            }
        }
        for ((item, variants) in masters) {
            variants.forEach { v ->
                val kbps = if (v.bandwidth > 0) "${v.bandwidth / 1000} kbps" else "stream"
                out += MediaChoice(item, v.label, "$kbps · saved as MP4", v)
            }
        }
        for ((item, media) in medias) {
            if (item.url in variantUrls) continue
            val dur = formatDuration(media.duration)
            out += MediaChoice(
                item, if (item.isAudio) "Audio stream" else "Video stream", "$dur · saved as MP4", null,
                blocked = if (media.drm) "Protected with DRM, can't be saved" else null,
            )
        }
        for (item in items.filter { it.kind != "hls" }) {
            val ext = extensionFor(item)
            val size = if (item.size > 0) formatSize(item.size) + " · " else ""
            out += MediaChoice(item, if (item.isAudio) "Audio file" else "Video file", "$size${ext.uppercase()}", null)
        }
        return out
    }

    // ------------------------------------------------------------ download

    fun download(context: Context, choice: MediaChoice, private: Boolean) {
        val item = choice.item
        if (item.kind != "hls") {
            val name = Downloads.safeName(item.title, extensionFor(item))
            val mime = item.mime.ifBlank { "video/mp4" }
            Downloads.run(context, name, mime) { id ->
                val req = WebRequest.Builder(item.url).referrer(item.pageUrl).build()
                val flags = if (private) GeckoWebExecutor.FETCH_FLAGS_PRIVATE else GeckoWebExecutor.FETCH_FLAGS_NONE
                val resp = GeckoWebExecutor(Gecko.runtime).fetch(req, flags).poll(TimeUnit.SECONDS.toMillis(60))
                    ?: throw java.io.IOException("No response")
                if (resp.statusCode !in 200..299) throw java.io.IOException("HTTP ${resp.statusCode}")
                val total = (resp.headers["Content-Length"] ?: resp.headers["content-length"])?.toLongOrNull() ?: item.size
                Downloads.store(context, name, mime, resp.body ?: throw java.io.IOException("Empty")) { done ->
                    if (total > 0) Downloads.report(context, id, name, done.toFloat() / total)
                }
            }
            return
        }
        val label = if (choice.variant != null) " ${choice.label}" else ""
        val mp4Name = Downloads.safeName(item.title + label, "mp4")
        Downloads.run(context, mp4Name, "video/mp4") { id ->
            val work = File(context.cacheDir, "hls-$id").apply { mkdirs() }
            try {
                val videoUrl = choice.variant?.url ?: item.url
                val audioUrl = choice.variant?.audioUrl
                val video = Hls.parseMedia(getText(videoUrl, item, private), videoUrl)
                val audio = audioUrl?.let { Hls.parseMedia(getText(it, item, private), it) }
                if (video.drm || audio?.drm == true) throw java.io.IOException("DRM")
                val total = video.segments.size + (audio?.segments?.size ?: 0)
                var done = 0
                val tick = {
                    done++
                    Downloads.report(context, id, mp4Name, done.toFloat() / total)
                }
                val vFile = File(work, "video")
                fetchAll(video, vFile, item, private, tick)
                val parts = mutableListOf(vFile)
                if (audio != null) {
                    val aFile = File(work, "audio")
                    fetchAll(audio, aFile, item, private, tick)
                    parts += aFile
                }
                val mp4 = File(work, "out.mp4")
                if (remux(parts, mp4)) {
                    mp4.inputStream().let { Downloads.store(context, mp4Name, "video/mp4", it, null) }
                } else {
                    // Couldn't join into MP4 (unusual codec): keep the raw stream, which most players open.
                    val ext = if (video.initUrl != null) "mp4" else "ts"
                    val mime = if (ext == "ts") "video/mp2t" else "video/mp4"
                    vFile.inputStream().let { Downloads.store(context, Downloads.safeName(item.title + label, ext), mime, it, null) }
                }
            } finally {
                work.deleteRecursively()
            }
        }
    }

    /** Downloads every segment of a playlist into one file, in order. */
    private fun fetchAll(media: Hls.Media, out: File, item: MediaItem, private: Boolean, tick: () -> Unit) {
        val keys = HashMap<String, ByteArray>()
        FileOutputStream(out).use { os ->
            media.initUrl?.let { os.write(get(it, item, private, media.initRange).bytes) }
            for (seg in media.segments) {
                var data = retry { get(seg.url, item, private, seg.range).bytes }
                val key = seg.key
                if (key != null && key.method == "AES-128" && key.url != null) {
                    val k = keys.getOrPut(key.url) { retry { get(key.url, item, private).bytes } }
                    val c = Cipher.getInstance("AES/CBC/PKCS5Padding")
                    c.init(Cipher.DECRYPT_MODE, SecretKeySpec(k, "AES"), IvParameterSpec(Hls.iv(seg)))
                    data = c.doFinal(data)
                }
                os.write(data)
                tick()
            }
        }
    }

    private fun <T> retry(block: () -> T): T {
        var last: Exception? = null
        repeat(3) { attempt ->
            try {
                return block()
            } catch (e: Exception) {
                last = e
                Thread.sleep(500L * (attempt + 1))
            }
        }
        throw last!!
    }

    /**
     * Joins the downloaded video (and separate audio, if any) into one MP4
     * using Android's own demuxer and muxer. No re-encoding, so it's fast.
     */
    fun remux(inputs: List<File>, out: File): Boolean {
        var muxer: MediaMuxer? = null
        val extractors = ArrayList<MediaExtractor>()
        return try {
            muxer = MediaMuxer(out.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            data class Track(val ex: MediaExtractor, val index: Int, val outIndex: Int)
            val tracks = ArrayList<Track>()
            var haveVideo = false
            var haveAudio = false
            for (f in inputs) {
                val ex = MediaExtractor()
                ex.setDataSource(f.path)
                extractors += ex
                for (i in 0 until ex.trackCount) {
                    val fmt = ex.getTrackFormat(i)
                    val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                    val isVideo = mime.startsWith("video/")
                    val isAudio = mime.startsWith("audio/")
                    // One video and one audio track; skip subtitles and metadata.
                    if ((isVideo && !haveVideo) || (isAudio && !haveAudio)) {
                        tracks += Track(ex, i, muxer.addTrack(fmt))
                        if (isVideo) haveVideo = true else haveAudio = true
                    }
                }
            }
            if (tracks.isEmpty()) return false
            muxer.start()
            // Streams rarely start at time 0; shift everything to start there.
            var start = Long.MAX_VALUE
            for (t in tracks) {
                t.ex.selectTrack(t.index)
                if (t.ex.sampleTime >= 0) start = minOf(start, t.ex.sampleTime)
                t.ex.unselectTrack(t.index)
            }
            if (start == Long.MAX_VALUE) start = 0
            val buf = ByteBuffer.allocate(8 * 1024 * 1024)
            val info = MediaCodec.BufferInfo()
            for (t in tracks) {
                t.ex.selectTrack(t.index)
                t.ex.seekTo(0, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                while (true) {
                    val n = t.ex.readSampleData(buf, 0)
                    if (n < 0) break
                    info.offset = 0
                    info.size = n
                    info.presentationTimeUs = (t.ex.sampleTime - start).coerceAtLeast(0)
                    info.flags = if (t.ex.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                    muxer.writeSampleData(t.outIndex, buf, info)
                    t.ex.advance()
                }
                t.ex.unselectTrack(t.index)
            }
            muxer.stop()
            true
        } catch (e: Exception) {
            android.util.Log.w("TartarusDownloads", "Couldn't join into MP4", e)
            false
        } finally {
            try {
                muxer?.release()
            } catch (_: Exception) {
            }
            extractors.forEach { it.release() }
        }
    }

    // ------------------------------------------------------------ helpers

    private fun extensionFor(item: MediaItem): String {
        val fromUrl = Uri.parse(item.url).lastPathSegment?.substringAfterLast('.', "")?.lowercase()
            ?.takeIf { it.length in 2..4 && it.all(Char::isLetterOrDigit) }
        return fromUrl ?: android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(item.mime)
            ?: if (item.isAudio) "m4a" else "mp4"
    }

    fun formatSize(b: Long): String = when {
        b >= 1L shl 30 -> String.format(java.util.Locale.US, "%.1f GB", b / (1L shl 30).toDouble())
        b >= 1L shl 20 -> String.format(java.util.Locale.US, "%.1f MB", b / (1L shl 20).toDouble())
        b >= 1L shl 10 -> String.format(java.util.Locale.US, "%.0f KB", b / 1024.0)
        else -> "$b B"
    }

    private fun formatDuration(sec: Double): String {
        val s = sec.toLong()
        return if (s >= 3600) String.format(java.util.Locale.US, "%d:%02d:%02d", s / 3600, (s / 60) % 60, s % 60)
        else String.format(java.util.Locale.US, "%d:%02d", s / 60, s % 60)
    }
}
