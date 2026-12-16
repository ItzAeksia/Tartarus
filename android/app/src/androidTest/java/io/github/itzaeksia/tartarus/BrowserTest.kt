package io.github.itzaeksia.tartarus

import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.itzaeksia.tartarus.browser.Browser
import io.github.itzaeksia.tartarus.browser.BrowserActivity
import io.github.itzaeksia.tartarus.browser.Gecko
import io.github.itzaeksia.tartarus.browser.MediaItem
import io.github.itzaeksia.tartarus.browser.ShieldsBridge
import io.github.itzaeksia.tartarus.browser.VideoDownloader
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.thread
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Opens Tartarus Browser on the emulator and checks the parts that only fail
 * at runtime: the engine starts, both built-in extensions load, the Shields
 * bridge inside uBlock Origin answers, the helper connects to the page,
 * history is recorded, and tabs open and close.
 */
@RunWith(AndroidJUnit4::class)
class BrowserTest {
    private val inst = InstrumentationRegistry.getInstrumentation()

    private fun waitFor(what: String, timeoutMs: Long = 30_000, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            var ok = false
            inst.runOnMainSync { ok = cond() }
            if (ok) return
            Thread.sleep(300)
        }
        throw AssertionError("Timed out waiting for: $what")
    }

    @Test
    fun browserLoadsPagesWithBlockerAndHelper() {
        ActivityScenario.launch(BrowserActivity::class.java).use {
            waitFor("helper loaded", 60_000) { Gecko.helper.value != null }
            waitFor("uBlock Origin loaded", 60_000) { Gecko.ubo.value != null }

            inst.runOnMainSync {
                val t = Browser.newTab("https://example.com/", private = false, select = true)
                assertNotNull(t.session)
            }
            waitFor("page loaded", 45_000) {
                val t = Browser.selected!!
                t.progress == 100 && t.title.contains("Example", ignoreCase = true)
            }
            waitFor("Shields bridge connected") { ShieldsBridge.available }
            val stats = runBlocking { withContext(Dispatchers.Main) { ShieldsBridge.stats(Browser.selected!!.url) } }
            assertNotNull("Shields bridge should answer", stats)
            assertTrue("Shields start up", stats!!.shieldsUp)

            waitFor("helper connected to the page") { Browser.selected!!.helperPort != null }
            waitFor("history recorded") { Browser.db.history().any { it.url.contains("example.com") } }

            // Shields down and back up for this site.
            val down = runBlocking { withContext(Dispatchers.Main) { ShieldsBridge.setShields("https://example.com/", false) } }
            assertEquals(false, down)
            val up = runBlocking { withContext(Dispatchers.Main) { ShieldsBridge.setShields("https://example.com/", true) } }
            assertEquals(true, up)

            // Private tab: opens, isn't saved, closes.
            inst.runOnMainSync {
                val before = Browser.tabs.size
                val p = Browser.newTab("https://example.org/", private = true, select = true)
                assertEquals(before + 1, Browser.tabs.size)
                assertTrue(p.private)
                Browser.close(p)
                assertEquals(before, Browser.tabs.size)
            }

            // Closed tabs can be reopened.
            inst.runOnMainSync {
                val t = Browser.newTab("https://example.net/", private = false, select = true)
                val before = Browser.tabs.size
                Browser.close(t)
                assertTrue(Browser.canReopen)
                Browser.reopenClosed()
                assertEquals(before, Browser.tabs.size)
                assertEquals("https://example.net/", Browser.selected!!.url)
            }

            // Address bar input becomes a search or an address.
            inst.runOnMainSync {
                assertEquals("https://example.com", Browser.toUrl("example.com"))
                assertTrue(Browser.toUrl("best pizza").startsWith("https://duckduckgo.com/?q="))
            }
        }
    }

    /**
     * Video downloader end to end against a local server: the page has a
     * <video> file and loads an AES-128 encrypted HLS stream. Both must be
     * found, the stream's quality listed, and the download decrypted.
     */
    @Test
    fun findsAndDownloadsVideos() {
        val key = ByteArray(16) { (it * 7).toByte() }
        val plain = listOf(ByteArray(4000) { 1 }, ByteArray(3000) { 2 })
        val iv0 = ByteArray(16)
        val iv1 = ByteArray(16).also { it[15] = 1 }
        fun enc(data: ByteArray, iv: ByteArray) = Cipher.getInstance("AES/CBC/PKCS5Padding").run {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
            doFinal(data)
        }
        val files = mapOf(
            "/page.html" to ("text/html" to """
                <!doctype html><title>Test clip</title>
                <video src="/clip.mp4" preload="auto" muted></video>
                <script>fetch('/s/master.m3u8').then(r => r.text());</script>
            """.trimIndent().toByteArray()),
            "/clip.mp4" to ("video/mp4" to ByteArray(300_000)),
            "/s/master.m3u8" to ("application/vnd.apple.mpegurl" to
                "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=2000000,RESOLUTION=1280x720\nv.m3u8\n".toByteArray()),
            "/s/v.m3u8" to ("application/vnd.apple.mpegurl" to (
                "#EXTM3U\n#EXT-X-TARGETDURATION:4\n#EXT-X-MEDIA-SEQUENCE:0\n" +
                    "#EXT-X-KEY:METHOD=AES-128,URI=\"key.bin\"\n#EXTINF:4,\n0.ts\n#EXTINF:3,\n1.ts\n#EXT-X-ENDLIST\n"
                ).toByteArray()),
            "/s/key.bin" to ("application/octet-stream" to key),
            "/s/0.ts" to ("video/mp2t" to enc(plain[0], iv0)),
            "/s/1.ts" to ("video/mp2t" to enc(plain[1], iv1)),
        )
        val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val sock = try { server.accept() } catch (_: Exception) { break }
                thread(isDaemon = true) {
                    sock.use {
                        val reader = BufferedReader(InputStreamReader(it.getInputStream()))
                        val path = reader.readLine()?.split(' ')?.getOrNull(1)?.substringBefore('?') ?: return@use
                        while (reader.readLine()?.isNotEmpty() == true) { }
                        val out = it.getOutputStream()
                        val f = files[path]
                        if (f == null) {
                            out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                        } else {
                            out.write(("HTTP/1.1 200 OK\r\nContent-Type: ${f.first}\r\nContent-Length: ${f.second.size}\r\n" +
                                "Connection: close\r\n\r\n").toByteArray())
                            out.write(f.second)
                        }
                        out.flush()
                    }
                }
            }
        }
        val base = "http://127.0.0.1:${server.localPort}"
        try {
            ActivityScenario.launch(BrowserActivity::class.java).use {
                waitFor("helper loaded", 60_000) { Gecko.helper.value != null }
                inst.runOnMainSync {
                    Browser.prefs.httpsOnly = false
                    Gecko.apply(Browser.prefs)
                    Browser.newTab("$base/page.html", private = false, select = true)
                }
                waitFor("test page loaded") { Browser.selected!!.title == "Test clip" }
                waitFor("video and stream noticed") { Browser.selected!!.mediaFound >= 2 }

                var items: List<MediaItem>? = null
                inst.runOnMainSync { Browser.requestMedia(Browser.selected!!) { items = it } }
                waitFor("media list") { items != null }
                val found = items!!
                assertTrue("video file found: $found", found.any { it.url.endsWith("/clip.mp4") && it.kind == "file" })
                assertTrue("stream found: $found", found.any { it.url.endsWith("/s/master.m3u8") && it.kind == "hls" })

                val choices = VideoDownloader.choices(found, private = false)
                val stream = choices.firstOrNull { it.variant != null }
                assertNotNull("stream quality listed: $choices", stream)
                assertEquals("720p", stream!!.label)
                assertTrue(choices.any { it.label == "Video file" })

                var before = 0L
                inst.runOnMainSync {
                    before = Browser.db.downloads().firstOrNull()?.id ?: 0L
                    VideoDownloader.download(inst.targetContext, stream, private = false)
                }
                waitFor("stream downloaded", 60_000) {
                    Browser.db.downloads().firstOrNull()?.let { d -> d.id > before && d.status != 0 } == true
                }
                val d = Browser.db.downloads().first()
                assertEquals("download finished: $d", 1, d.status)
                // Test segments aren't real video, so they're kept as the decrypted stream.
                assertEquals(plain.sumOf { p -> p.size }.toLong(), d.size)
                assertTrue(d.name.startsWith("Test clip"))

                inst.runOnMainSync {
                    Browser.prefs.httpsOnly = true
                    Gecko.apply(Browser.prefs)
                }
            }
        } finally {
            server.close()
        }
    }
}
