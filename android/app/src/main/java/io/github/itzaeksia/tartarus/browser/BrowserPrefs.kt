package io.github.itzaeksia.tartarus.browser

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

data class SearchEngine(val id: String, val label: String, val template: String) {
    fun url(query: String): String = template.replace("%s", android.net.Uri.encode(query))
}

val SEARCH_ENGINES = listOf(
    SearchEngine("ddg", "DuckDuckGo", "https://duckduckgo.com/?q=%s"),
    SearchEngine("brave", "Brave Search", "https://search.brave.com/search?q=%s"),
    SearchEngine("startpage", "Startpage", "https://www.startpage.com/do/search?q=%s"),
    SearchEngine("mojeek", "Mojeek", "https://www.mojeek.com/search?q=%s"),
    SearchEngine("qwant", "Qwant", "https://www.qwant.com/?q=%s"),
    SearchEngine("ecosia", "Ecosia", "https://www.ecosia.org/search?q=%s"),
    SearchEngine("google", "Google", "https://www.google.com/search?q=%s"),
    SearchEngine("bing", "Bing", "https://www.bing.com/search?q=%s"),
)

/** Browser settings, stored on the device only. */
class BrowserPrefs(context: Context) {
    private val prefs: SharedPreferences = context.getSharedPreferences("browser", Context.MODE_PRIVATE)
    private val _version = MutableStateFlow(0)
    val version: StateFlow<Int> = _version

    private fun edit(block: SharedPreferences.Editor.() -> Unit) {
        prefs.edit().apply(block).apply()
        _version.value++
    }

    var searchEngineId: String
        get() = prefs.getString("search", "ddg") ?: "ddg"
        set(v) = edit { putString("search", v) }

    val searchEngine: SearchEngine get() = SEARCH_ENGINES.firstOrNull { it.id == searchEngineId } ?: SEARCH_ENGINES[0]

    var suggestions: Boolean
        get() = prefs.getBoolean("suggestions", true)
        set(v) = edit { putBoolean("suggestions", v) }

    /** Upgrade every connection to HTTPS, and warn before loading plain HTTP. */
    var httpsOnly: Boolean
        get() = prefs.getBoolean("https_only", true)
        set(v) = edit { putBoolean("https_only", v) }

    /** Strict tracker blocking (Firefox's Enhanced Tracking Protection). */
    var strictTrackers: Boolean
        get() = prefs.getBoolean("strict_trackers", true)
        set(v) = edit { putBoolean("strict_trackers", v) }

    var blockFingerprinting: Boolean
        get() = prefs.getBoolean("fingerprinting", true)
        set(v) = edit { putBoolean("fingerprinting", v) }

    var blockCrossSiteCookies: Boolean
        get() = prefs.getBoolean("cross_site_cookies", true)
        set(v) = edit { putBoolean("cross_site_cookies", v) }

    var globalPrivacyControl: Boolean
        get() = prefs.getBoolean("gpc", true)
        set(v) = edit { putBoolean("gpc", v) }

    /** Force a dark look on sites that don't have one. */
    var darkSites: Boolean
        get() = prefs.getBoolean("dark_sites", false)
        set(v) = edit { putBoolean("dark_sites", v) }

    var backgroundPlay: Boolean
        get() = prefs.getBoolean("background_play", true)
        set(v) = edit { putBoolean("background_play", v) }

    /** Address bar at the bottom of the screen, within thumb reach. */
    var toolbarBottom: Boolean
        get() = prefs.getBoolean("toolbar_bottom", true)
        set(v) = edit { putBoolean("toolbar_bottom", v) }

    /** Slide the address bar away while scrolling down a page. */
    var hideToolbarOnScroll: Boolean
        get() = prefs.getBoolean("hide_toolbar", true)
        set(v) = edit { putBoolean("hide_toolbar", v) }

    /** Swipe left or right on the address bar to switch tabs. */
    var swipeTabs: Boolean
        get() = prefs.getBoolean("swipe_tabs", true)
        set(v) = edit { putBoolean("swipe_tabs", v) }

    /** Text size for all sites, in percent. */
    var textScale: Int
        get() = prefs.getInt("text_scale", 100)
        set(v) = edit { putInt("text_scale", v) }

    /** Let pinch-zoom work even on sites that try to block it. */
    var forceZoom: Boolean
        get() = prefs.getBoolean("force_zoom", true)
        set(v) = edit { putBoolean("force_zoom", v) }

    /** Hide cookie notices, "open in app" banners and newsletter pop-ups. */
    var hideAnnoyances: Boolean
        get() = prefs.getBoolean("annoyances", true)
        set(v) = edit { putBoolean("annoyances", v) }

    /** Sites with JavaScript blocked (hostnames). */
    var noScriptSites: Set<String>
        get() = prefs.getStringSet("noscript", emptySet())!!.toSet()
        set(v) = edit { putStringSet("noscript", v) }

    /** Sites always shown as the desktop version (hostnames). */
    var desktopSites: Set<String>
        get() = prefs.getStringSet("desktop", emptySet())!!.toSet()
        set(v) = edit { putStringSet("desktop", v) }

    /** Open tabs (URLs) to restore next time. Private tabs are never saved. */
    var savedTabs: List<String>
        get() = prefs.getString("tabs", "")!!.split('\n').filter { it.isNotBlank() }
        set(v) = prefs.edit().putString("tabs", v.joinToString("\n")).apply()

    var savedSelected: Int
        get() = prefs.getInt("tab_selected", 0)
        set(v) = prefs.edit().putInt("tab_selected", v).apply()

    /** Running total for the new tab page. */
    var totalBlocked: Long
        get() = prefs.getLong("total_blocked", 0)
        set(v) = prefs.edit().putLong("total_blocked", v).apply()
}
