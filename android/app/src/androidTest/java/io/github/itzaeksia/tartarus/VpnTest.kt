package io.github.itzaeksia.tartarus

import android.net.VpnService
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.itzaeksia.tartarus.core.Native
import io.github.itzaeksia.tartarus.data.FW_MOBILE
import io.github.itzaeksia.tartarus.data.FW_WIFI
import io.github.itzaeksia.tartarus.vpn.TartarusVpnService
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Runs on an emulator in CI. The VPN permission is granted beforehand with
 * `adb shell appops set io.github.itzaeksia.tartarus ACTIVATE_VPN allow`.
 * These tests run inside the app's own process, so the app's lookups and
 * connections go through its own VPN.
 */
@RunWith(AndroidJUnit4::class)
class VpnTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val app get() = ctx.applicationContext as TartarusApp

    private fun waitFor(what: String, timeoutMs: Long = 20_000, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            if (cond()) return
            Thread.sleep(200)
        }
        throw AssertionError("Timed out waiting for: $what")
    }

    private fun running() = TartarusVpnService.runningState.value
    private fun mode() = TartarusVpnService.modeState.value

    private fun canConnect(host: String, port: Int): Boolean = try {
        Socket().use { it.connect(InetSocketAddress(host, port), 5000) }
        true
    } catch (_: Exception) {
        false
    }

    @Before
    fun setUp() {
        assertNull("VPN permission must be granted with appops first", VpnService.prepare(ctx))
        app.settings.firewall = emptyMap()
        app.settings.wgEnabled = false
        app.settings.strict = false
        app.engine.applySettings()
        TartarusVpnService.start(ctx)
        waitFor("VPN running") { running() }
        Thread.sleep(1000)
    }

    @After
    fun tearDown() {
        app.settings.firewall = emptyMap()
        TartarusVpnService.stop(ctx)
        waitFor("VPN stopped") { !running() }
    }

    @Test
    fun blocksAdDomains() {
        val addrs = InetAddress.getAllByName("pagead2.googlesyndication.com")
        assertTrue("ad domain should resolve to 0.0.0.0, got ${addrs.toList()}", addrs.all { it.isAnyLocalAddress })
        val app = ctx.applicationContext as TartarusApp
        assertTrue("blocked lookup should be logged", app.stats.recent().any { it.domain == "pagead2.googlesyndication.com" && it.blocked })
    }

    @Test
    fun resolvesNormalDomains() {
        val addrs = InetAddress.getAllByName("example.com")
        assertTrue("example.com should resolve, got ${addrs.toList()}", addrs.any { !it.isAnyLocalAddress })
        assertTrue("normal connections should work", canConnect("1.1.1.1", 443))
    }

    @Test
    fun cleansLinks() {
        assertEquals("https://example.com/a?id=5", Native.cleanUrl("https://example.com/a?utm_source=x&id=5&fbclid=abc"))
    }

    @Test
    fun firewallForwardsAllowedAppsAndBlocksCutOffOnes() {
        // A rule for some other app switches the tunnel to firewall mode;
        // our own connections must still get through the userspace stack.
        app.settings.firewall = mapOf("com.android.settings" to (FW_WIFI or FW_MOBILE))
        TartarusVpnService.firewallChanged(ctx)
        waitFor("firewall mode") { running() && mode() == TartarusVpnService.MODE_FIREWALL }
        Thread.sleep(1500)
        assertTrue("TCP should be forwarded in firewall mode", canConnect("1.1.1.1", 443))
        assertTrue("DNS should still work in firewall mode", InetAddress.getAllByName("example.org").any { !it.isAnyLocalAddress })

        // Now cut this app off every network.
        app.settings.firewall = mapOf(ctx.packageName to (FW_WIFI or FW_MOBILE))
        TartarusVpnService.firewallChanged(ctx)
        Thread.sleep(1500)
        assertFalse("a blocked app must not connect", canConnect("1.1.1.1", 443))

        // And back.
        app.settings.firewall = emptyMap()
        TartarusVpnService.firewallChanged(ctx)
        waitFor("DNS-only mode") { running() && mode() == TartarusVpnService.MODE_DNS }
        Thread.sleep(1500)
        assertTrue("connections work again after unblocking", canConnect("1.1.1.1", 443))
    }
}
