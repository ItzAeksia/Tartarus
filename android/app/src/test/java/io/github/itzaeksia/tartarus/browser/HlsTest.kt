package io.github.itzaeksia.tartarus.browser

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HlsTest {
    private val master = """
        #EXTM3U
        #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="English",DEFAULT=YES,URI="audio/en.m3u8"
        #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="French",DEFAULT=NO,URI="audio/fr.m3u8"
        #EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=640x360,CODECS="avc1.4d401e,mp4a.40.2"
        low/index.m3u8
        #EXT-X-STREAM-INF:BANDWIDTH=5000000,RESOLUTION=1920x1080,AUDIO="aud"
        https://cdn.example.com/hi/index.m3u8?token=a,b
        #EXT-X-STREAM-INF:BANDWIDTH=2500000,RESOLUTION=1280x720

        mid/index.m3u8
    """.trimIndent()

    @Test
    fun masterPlaylistListsQualitiesBestFirst() {
        assertTrue(Hls.isPlaylist(master))
        assertTrue(Hls.isMaster(master))
        val v = Hls.parseMaster(master, "https://site.example/video/master.m3u8")
        assertEquals(listOf("1080p", "720p", "360p"), v.map { it.label })
        assertEquals("https://cdn.example.com/hi/index.m3u8?token=a,b", v[0].url)
        assertEquals("https://site.example/video/audio/en.m3u8", v[0].audioUrl)
        assertEquals("https://site.example/video/mid/index.m3u8", v[1].url)
        assertNull(v[2].audioUrl)
        assertEquals(800000L, v[2].bandwidth)
    }

    @Test
    fun mediaPlaylistWithKeysAndSequence() {
        val text = """
            #EXTM3U
            #EXT-X-TARGETDURATION:6
            #EXT-X-MEDIA-SEQUENCE:7
            #EXTINF:6.0,
            seg7.ts
            #EXT-X-KEY:METHOD=AES-128,URI="key.bin",IV=0x000102030405060708090a0b0c0d0e0f
            #EXTINF:5.5,
            seg8.ts
            #EXT-X-KEY:METHOD=AES-128,URI="https://keys.example/k2"
            #EXTINF:4.5,title
            /abs/seg9.ts
            #EXT-X-ENDLIST
        """.trimIndent()
        assertFalse(Hls.isMaster(text))
        val m = Hls.parseMedia(text, "https://cdn.example/v/index.m3u8")
        assertEquals(3, m.segments.size)
        assertEquals(16.0, m.duration, 0.001)
        assertFalse(m.drm)
        assertNull(m.segments[0].key)
        assertEquals("https://cdn.example/v/seg7.ts", m.segments[0].url)
        assertEquals(7L, m.segments[0].sequence)
        assertEquals("https://cdn.example/v/key.bin", m.segments[1].key!!.url)
        assertArrayEquals(ByteArray(16) { it.toByte() }, Hls.iv(m.segments[1]))
        assertEquals("https://cdn.example/abs/seg9.ts", m.segments[2].url)
        // No IV given: the media sequence number, big-endian.
        val iv = Hls.iv(m.segments[2])
        assertEquals(9, iv[15].toInt())
        assertEquals(0, iv[14].toInt())
    }

    @Test
    fun fmp4InitSectionAndByteRanges() {
        val text = """
            #EXTM3U
            #EXT-X-MAP:URI="init.mp4",BYTERANGE="720@0"
            #EXTINF:4,
            #EXT-X-BYTERANGE:1000@720
            video.mp4
            #EXTINF:4,
            #EXT-X-BYTERANGE:2000
            video.mp4
        """.trimIndent()
        val m = Hls.parseMedia(text, "https://cdn.example/v/index.m3u8")
        assertEquals("https://cdn.example/v/init.mp4", m.initUrl)
        assertEquals(720L to 0L, m.initRange)
        assertEquals(1000L to 720L, m.segments[0].range)
        // A range with no offset continues where the last one ended.
        assertEquals(2000L to 1720L, m.segments[1].range)
    }

    @Test
    fun drmStreamsAreFlagged() {
        val text = """
            #EXTM3U
            #EXT-X-KEY:METHOD=SAMPLE-AES,URI="skd://key",KEYFORMAT="com.apple.streamingkeydelivery"
            #EXTINF:6,
            a.ts
        """.trimIndent()
        assertTrue(Hls.parseMedia(text, "https://x.example/i.m3u8").drm)
    }

    @Test
    fun quotedAttributesKeepCommas() {
        val a = Hls.attrs("BANDWIDTH=1,CODECS=\"avc1.4d401e,mp4a.40.2\",RESOLUTION=2x3")
        assertEquals("avc1.4d401e,mp4a.40.2", a["CODECS"])
        assertEquals("2x3", a["RESOLUTION"])
        assertEquals("1", a["BANDWIDTH"])
    }
}
