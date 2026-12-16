package io.github.itzaeksia.tartarus.browser

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.mozilla.geckoview.ContentBlocking
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoRuntimeSettings
import org.mozilla.geckoview.WebExtension

/** The one Gecko engine for the process, plus the two built-in extensions. */
object Gecko {
    private const val TAG = "TartarusGecko"
    private const val UBO_ID = "uBlock0@raymondhill.net"
    private const val UBO_PATH = "resource://android/assets/extensions/ublock/"
    private const val HELPER_ID = "helper@tartarus.itzaeksia"
    private const val HELPER_PATH = "resource://android/assets/extensions/helper/"
    const val NATIVE_APP = "tartarus"

    lateinit var runtime: GeckoRuntime
        private set

    private val _helper = MutableStateFlow<WebExtension?>(null)
    /** Reader mode, dark mode and background play helper, once installed. */
    val helper: StateFlow<WebExtension?> = _helper

    private val _ubo = MutableStateFlow<WebExtension?>(null)
    val ubo: StateFlow<WebExtension?> = _ubo

    fun init(context: Context, prefs: BrowserPrefs) {
        if (::runtime.isInitialized) return
        val settings = GeckoRuntimeSettings.Builder()
            // Extension and page console messages go to logcat in debug builds only.
            .consoleOutput(context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0)
            .globalPrivacyControlEnabled(prefs.globalPrivacyControl)
            .contentBlocking(
                ContentBlocking.Settings.Builder()
                    .antiTracking(antiTracking(prefs))
                    .enhancedTrackingProtectionLevel(etpLevel(prefs))
                    .cookieBehavior(cookieBehavior(prefs))
                    .cookieBehaviorPrivateMode(cookieBehavior(prefs))
                    .queryParameterStrippingEnabled(true)
                    .queryParameterStrippingPrivateBrowsingEnabled(true)
                    .build(),
            )
            .allowInsecureConnections(if (prefs.httpsOnly) GeckoRuntimeSettings.HTTPS_ONLY else GeckoRuntimeSettings.ALLOW_ALL)
            .automaticFontSizeAdjustment(false)
            .fontSizeFactor(prefs.textScale / 100f)
            .forceUserScalableEnabled(prefs.forceZoom)
            .build()
        runtime = GeckoRuntime.create(context.applicationContext, settings)
        runtime.settings.setFingerprintingProtection(prefs.blockFingerprinting)
        runtime.settings.setFingerprintingProtectionPrivateBrowsing(true)
        install(UBO_PATH, UBO_ID, _ubo) {
            ShieldsBridge.attach(it)
            ShieldsBridge.onConnected = { ShieldsBridge.setAnnoyances(prefs.hideAnnoyances) }
        }
        install(HELPER_PATH, HELPER_ID, _helper) { Browser.onHelperReady() }
    }

    private fun install(path: String, id: String, into: MutableStateFlow<WebExtension?>, ready: (WebExtension) -> Unit) {
        val controller = runtime.webExtensionController
        Log.i(TAG, "Installing $id")
        controller.ensureBuiltIn(path, id).accept(
            { ext ->
                Log.i(TAG, "Installed $id: ${ext?.metaData?.version}")
                if (ext == null) return@accept
                // Built-in extensions are off in private tabs unless allowed.
                controller.setAllowedInPrivateBrowsing(ext, true).accept(
                    { allowed ->
                        val e = allowed ?: ext
                        into.value = e
                        ready(e)
                    },
                    { err ->
                        Log.w(TAG, "Private browsing not enabled for $id", err)
                        into.value = ext
                        ready(ext)
                    },
                )
            },
            { err -> Log.e(TAG, "Couldn't load $id", err) },
        )
    }

    private fun antiTracking(p: BrowserPrefs): Int {
        var cats = if (p.strictTrackers) ContentBlocking.AntiTracking.STRICT else ContentBlocking.AntiTracking.DEFAULT
        cats = if (p.blockFingerprinting) {
            cats or ContentBlocking.AntiTracking.FINGERPRINTING or ContentBlocking.AntiTracking.CRYPTOMINING
        } else {
            cats and ContentBlocking.AntiTracking.FINGERPRINTING.inv()
        }
        return cats
    }

    private fun etpLevel(p: BrowserPrefs) =
        if (p.strictTrackers) ContentBlocking.EtpLevel.STRICT else ContentBlocking.EtpLevel.DEFAULT

    private fun cookieBehavior(p: BrowserPrefs) =
        if (p.blockCrossSiteCookies) {
            ContentBlocking.CookieBehavior.ACCEPT_FIRST_PARTY_AND_ISOLATE_OTHERS
        } else {
            ContentBlocking.CookieBehavior.ACCEPT_NON_TRACKERS
        }

    /** Applies changed privacy settings to the running engine. */
    fun apply(prefs: BrowserPrefs) {
        if (!::runtime.isInitialized) return
        val cb = runtime.settings.contentBlocking
        cb.setAntiTracking(antiTracking(prefs))
        cb.setEnhancedTrackingProtectionLevel(etpLevel(prefs))
        cb.setCookieBehavior(cookieBehavior(prefs))
        cb.setCookieBehaviorPrivateMode(cookieBehavior(prefs))
        runtime.settings.setAllowInsecureConnections(
            if (prefs.httpsOnly) GeckoRuntimeSettings.HTTPS_ONLY else GeckoRuntimeSettings.ALLOW_ALL,
        )
        runtime.settings.setFingerprintingProtection(prefs.blockFingerprinting)
        runtime.settings.setGlobalPrivacyControl(prefs.globalPrivacyControl)
        runtime.settings.setFontSizeFactor(prefs.textScale / 100f)
        runtime.settings.setForceUserScalableEnabled(prefs.forceZoom)
    }
}

/**
 * Talks to the small bridge added to the bundled uBlock Origin: per-site
 * Shields on/off and the blocked count for the current page.
 */
object ShieldsBridge {
    private var port: WebExtension.Port? = null
    private var nextId = 1
    private val pending = HashMap<Int, CompletableDeferred<JSONObject>>()

    fun attach(ext: WebExtension) {
        ext.setMessageDelegate(
            object : WebExtension.MessageDelegate {
                override fun onConnect(p: WebExtension.Port) {
                    port = p
                    onConnected?.invoke()
                    p.setDelegate(object : WebExtension.PortDelegate {
                        override fun onPortMessage(message: Any, p2: WebExtension.Port) {
                            val json = message as? JSONObject ?: return
                            pending.remove(json.optInt("id", -1))?.complete(json)
                        }

                        override fun onDisconnect(p2: WebExtension.Port) {
                            if (port === p2) port = null
                        }
                    })
                }
            },
            Gecko.NATIVE_APP,
        )
    }

    private suspend fun request(msg: JSONObject): JSONObject? {
        val p = port ?: return null
        val id = nextId++
        val d = CompletableDeferred<JSONObject>()
        pending[id] = d
        msg.put("id", id)
        p.postMessage(msg)
        return withTimeoutOrNull(1500) { d.await() }.also { pending.remove(id) }
    }

    data class Stats(val blocked: Int, val shieldsUp: Boolean)

    /** Must be called on the main thread. */
    suspend fun stats(url: String): Stats? {
        val r = request(JSONObject().put("type", "stats").put("url", url)) ?: return null
        if (r.has("error")) return null
        return Stats(r.optInt("blocked", 0), !r.optBoolean("trusted", false))
    }

    suspend fun setShields(url: String, up: Boolean): Boolean? {
        val r = request(JSONObject().put("type", "setShields").put("url", url).put("up", up)) ?: return null
        if (r.has("error")) return null
        return !r.optBoolean("trusted", false)
    }

    val available: Boolean get() = port != null

    /** Runs each time uBlock Origin's background page connects. */
    var onConnected: (() -> Unit)? = null

    /** Cookie notices, "open in app" banners and newsletter pop-ups (uBlock Origin lists). */
    fun setAnnoyances(on: Boolean) {
        val p = port ?: return
        p.postMessage(JSONObject().put("id", nextId++).put("type", "annoyances").put("on", on))
    }
}
