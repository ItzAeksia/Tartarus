package io.github.itzaeksia.tartarus.browser

import java.net.URI

/**
 * Minimal HLS (.m3u8) playlist reader for the video downloader. Plain Kotlin
 * with no Android code, so it has fast unit tests.
 */
object Hls {
    data class Variant(
        val url: String,
        val bandwidth: Long,
        val width: Int,
        val height: Int,
        /** Separate audio playlist for this variant, if the stream keeps audio apart. */
        val audioUrl: String?,
    ) {
        val label: String
            get() = when {
                height > 0 -> "${height}p"
                bandwidth > 0 -> "${bandwidth / 1000} kbps"
                else -> "Default"
            }
    }

    data class Key(val method: String, val url: String?, val iv: ByteArray?)

    data class Segment(
        val url: String,
        val sequence: Long,
        val key: Key?,
        /** Byte range (length, offset) when segments are slices of one file. */
        val range: Pair<Long, Long>?,
        val duration: Double,
    )

    data class Media(
        val segments: List<Segment>,
        /** fMP4 streams start with an init section that must come first. */
        val initUrl: String?,
        val initRange: Pair<Long, Long>?,
    ) {
        val duration: Double get() = segments.sumOf { it.duration }
        /** DRM methods can't be downloaded. Plain AES-128 can. */
        val drm: Boolean get() = segments.any { it.key != null && it.key.method != "NONE" && it.key.method != "AES-128" }
    }

    fun isMaster(text: String): Boolean = text.contains("#EXT-X-STREAM-INF")

    fun isPlaylist(text: String): Boolean = text.trimStart().startsWith("#EXTM3U")

    /** Variants of a master playlist, best first. */
    fun parseMaster(text: String, base: String): List<Variant> {
        val audio = HashMap<String, MutableList<Pair<Boolean, String>>>()
        for (line in text.lines()) {
            if (!line.startsWith("#EXT-X-MEDIA:")) continue
            val a = attrs(line.substringAfter(':'))
            if (a["TYPE"] != "AUDIO") continue
            val uri = a["URI"] ?: continue
            val group = a["GROUP-ID"] ?: continue
            audio.getOrPut(group) { mutableListOf() } += (a["DEFAULT"] == "YES") to resolve(base, uri)
        }
        val out = ArrayList<Variant>()
        val lines = text.lines()
        var i = 0
        while (i < lines.size) {
            val line = lines[i].trim()
            if (line.startsWith("#EXT-X-STREAM-INF:")) {
                val a = attrs(line.substringAfter(':'))
                var j = i + 1
                while (j < lines.size && (lines[j].isBlank() || lines[j].trim().startsWith("#"))) j++
                if (j < lines.size) {
                    val res = a["RESOLUTION"]?.split('x')
                    val group = a["AUDIO"]?.let { audio[it] }
                    val audioUrl = group?.firstOrNull { it.first }?.second ?: group?.firstOrNull()?.second
                    out += Variant(
                        url = resolve(base, lines[j].trim()),
                        bandwidth = a["BANDWIDTH"]?.toLongOrNull() ?: 0,
                        width = res?.getOrNull(0)?.toIntOrNull() ?: 0,
                        height = res?.getOrNull(1)?.toIntOrNull() ?: 0,
                        audioUrl = audioUrl,
                    )
                }
                i = j
            }
            i++
        }
        return out.distinctBy { it.url }.sortedWith(compareByDescending<Variant> { it.height }.thenByDescending { it.bandwidth })
    }

    fun parseMedia(text: String, base: String): Media {
        val segments = ArrayList<Segment>()
        var sequence = 0L
        var key: Key? = null
        var duration = 0.0
        var range: Pair<Long, Long>? = null
        var lastRangeEnd = 0L
        var initUrl: String? = null
        var initRange: Pair<Long, Long>? = null
        for (raw in text.lines()) {
            val line = raw.trim()
            when {
                line.isEmpty() -> {}
                line.startsWith("#EXT-X-MEDIA-SEQUENCE:") -> sequence = line.substringAfter(':').trim().toLongOrNull() ?: 0
                line.startsWith("#EXT-X-KEY:") -> {
                    val a = attrs(line.substringAfter(':'))
                    val method = a["METHOD"] ?: "NONE"
                    key = if (method == "NONE") null else Key(method, a["URI"]?.let { resolve(base, it) }, a["IV"]?.let { hex(it) })
                }
                line.startsWith("#EXT-X-MAP:") -> {
                    val a = attrs(line.substringAfter(':'))
                    initUrl = a["URI"]?.let { resolve(base, it) }
                    initRange = a["BYTERANGE"]?.let { parseRange(it, 0) }
                }
                line.startsWith("#EXTINF:") -> duration = line.substringAfter(':').substringBefore(',').trim().toDoubleOrNull() ?: 0.0
                line.startsWith("#EXT-X-BYTERANGE:") -> range = parseRange(line.substringAfter(':'), lastRangeEnd)
                line.startsWith("#") -> {}
                else -> {
                    segments += Segment(resolve(base, line), sequence, key, range, duration)
                    range?.let { lastRangeEnd = it.second + it.first }
                    range = null
                    duration = 0.0
                    sequence++
                }
            }
        }
        return Media(segments, initUrl, initRange)
    }

    /** "length[@offset]" → (length, offset). */
    private fun parseRange(s: String, defaultOffset: Long): Pair<Long, Long>? {
        val parts = s.trim().split('@')
        val len = parts[0].toLongOrNull() ?: return null
        val off = parts.getOrNull(1)?.toLongOrNull() ?: defaultOffset
        return len to off
    }

    /** IV for a segment: the explicit one, or the media sequence number as 16 big-endian bytes. */
    fun iv(segment: Segment): ByteArray {
        segment.key?.iv?.let { return it }
        val iv = ByteArray(16)
        var n = segment.sequence
        for (i in 15 downTo 8) {
            iv[i] = (n and 0xff).toByte()
            n = n shr 8
        }
        return iv
    }

    fun attrs(s: String): Map<String, String> {
        val out = HashMap<String, String>()
        var i = 0
        while (i < s.length) {
            val eq = s.indexOf('=', i)
            if (eq < 0) break
            val name = s.substring(i, eq).trim().trimStart(',').trim()
            var j = eq + 1
            val value: String
            if (j < s.length && s[j] == '"') {
                val end = s.indexOf('"', j + 1).let { if (it < 0) s.length else it }
                value = s.substring(j + 1, end)
                j = end + 1
            } else {
                val end = s.indexOf(',', j).let { if (it < 0) s.length else it }
                value = s.substring(j, end).trim()
                j = end
            }
            out[name] = value
            i = j + 1
        }
        return out
    }

    private fun hex(s: String): ByteArray? {
        val h = s.removePrefix("0x").removePrefix("0X")
        if (h.length % 2 != 0) return null
        return try {
            ByteArray(h.length / 2) { h.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        } catch (_: NumberFormatException) {
            null
        }
    }

    fun resolve(base: String, ref: String): String = try {
        URI(base).resolve(URI(ref.replace(" ", "%20"))).toString()
    } catch (_: Exception) {
        ref
    }
}
