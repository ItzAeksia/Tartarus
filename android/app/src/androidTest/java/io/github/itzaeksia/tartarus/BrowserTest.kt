package io.github.itzaeksia.tartarus

import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.itzaeksia.tartarus.browser.Browser
import io.github.itzaeksia.tartarus.browser.BrowserActivity
import io.github.itzaeksia.tartarus.browser.Gecko
import io.github.itzaeksia.tartarus.browser.ShieldsBridge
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

            // Address bar input becomes a search or an address.
            inst.runOnMainSync {
                assertEquals("https://example.com", Browser.toUrl("example.com"))
                assertTrue(Browser.toUrl("best pizza").startsWith("https://duckduckgo.com/?q="))
            }
        }
    }
}
