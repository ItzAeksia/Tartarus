package io.github.itzaeksia.tartarus.browser

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.itzaeksia.tartarus.core.Native
import org.json.JSONObject
import org.mozilla.geckoview.AllowOrDeny
import org.mozilla.geckoview.ContentBlocking
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoSessionSettings
import org.mozilla.geckoview.MediaSession
import org.mozilla.geckoview.WebExtension
import org.mozilla.geckoview.WebResponse

const val NEW_TAB = "about:blank"

/** One browser tab. Fields are Compose state, written on the main thread. */
class Tab(val id: Long, val private: Boolean, startUrl: String) {
    var session: GeckoSession? = null
    /** URL to load the first time this tab is shown (restored tabs load lazily). */
    var pendingUrl: String? = startUrl

    var url by mutableStateOf(startUrl)
    var title by mutableStateOf("")
    var progress by mutableIntStateOf(100)
    var canGoBack by mutableStateOf(false)
    var canGoForward by mutableStateOf(false)
    var secure by mutableStateOf(false)
    /** Requests blocked by uBlock Origin on this page. */
    var blocked by mutableIntStateOf(0)
    /** Trackers blocked by the engine's own tracking protection on this page. */
    var trackers by mutableIntStateOf(0)
    var shieldsUp by mutableStateOf(true)
    var fullscreen by mutableStateOf(false)
    var desktop by mutableStateOf(false)

    var media: MediaSession? = null
    var mediaPlaying by mutableStateOf(false)
    var mediaTitle by mutableStateOf("")
    var mediaArtist by mutableStateOf("")

    var helperPort: WebExtension.Port? = null

    /** Vertical scroll position of the page, for hiding the address bar. */
    var scrollY = 0
    /** Videos and audio the helper found on this page. */
    var mediaFound by mutableIntStateOf(0)
    /** Waiting for the helper's list of media on this page. */
    var onMedia: ((List<MediaItem>) -> Unit)? = null

    val isNewTab: Boolean get() = url.isBlank() || url == NEW_TAB
    val host: String get() = Uri.parse(url).host ?: ""
}

/** A context-menu request from a long-press on a link or image. */
data class ContextMenuRequest(val tab: Tab, val element: GeckoSession.ContentDelegate.ContextElement)

/** All tabs and browser-wide state. Lives for the whole process. */
object Browser {
    lateinit var appContext: Context
        private set
    lateinit var prefs: BrowserPrefs
        private set
    lateinit var db: BrowserDb
        private set

    val tabs = mutableStateListOf<Tab>()
    var selectedId by mutableStateOf(-1L)
    private var nextId = 1L

    var contextMenu by mutableStateOf<ContextMenuRequest?>(null)
    var prompt by mutableStateOf<PendingPrompt?>(null)
    var toast by mutableStateOf<String?>(null)

    /** Whether the address bar is showing (it slides away while scrolling). */
    var toolbarShown by mutableStateOf(true)

    /** Recently closed tabs, newest last, so they can be reopened. */
    private val closed = ArrayList<Pair<String, Int>>()
    /** Bumped when a tab closes, to offer "Undo". */
    var closedEvent by mutableIntStateOf(0)
    val canReopen: Boolean get() = closed.isNotEmpty()

    val selected: Tab? get() = tabs.firstOrNull { it.id == selectedId }

    fun init(context: Context) {
        if (::prefs.isInitialized) return
        appContext = context.applicationContext
        prefs = BrowserPrefs(appContext)
        db = BrowserDb(appContext)
        Gecko.init(appContext, prefs)
        val saved = prefs.savedTabs
        if (saved.isEmpty()) {
            newTab(NEW_TAB, private = false, select = true)
        } else {
            saved.forEach { newTab(it, private = false, select = false, load = false) }
            selectedId = tabs.getOrNull(prefs.savedSelected.coerceIn(0, tabs.size - 1))?.id ?: tabs.first().id
        }
    }

    // ------------------------------------------------------------ tabs

    fun newTab(url: String, private: Boolean, select: Boolean, load: Boolean = true, after: Tab? = null): Tab {
        val tab = Tab(nextId++, private, url)
        val index = after?.let { tabs.indexOf(it) + 1 }?.takeIf { it > 0 } ?: tabs.size
        tabs.add(index, tab)
        if (load) ensureSession(tab)
        if (select) select(tab)
        save()
        return tab
    }

    fun select(tab: Tab) {
        tabs.forEach { t ->
            if (t !== tab && !(t.mediaPlaying && prefs.backgroundPlay)) t.session?.setActive(false)
        }
        selectedId = tab.id
        ensureSession(tab)
        tab.session?.setActive(true)
        toolbarShown = true
        save()
    }

    fun close(tab: Tab) {
        val i = tabs.indexOf(tab)
        if (i < 0) return
        if (!tab.private && !tab.isNewTab) {
            closed += tab.url to i
            if (closed.size > 25) closed.removeAt(0)
            closedEvent++
        }
        tabs.removeAt(i)
        tab.session?.close()
        tab.session = null
        if (tabs.isEmpty()) {
            newTab(NEW_TAB, private = false, select = true)
        } else if (selectedId == tab.id) {
            select(tabs[(i - 1).coerceAtLeast(0).coerceAtMost(tabs.size - 1)])
        }
        MediaPlaybackService.update(appContext)
        save()
    }

    /** Reopens the most recently closed tab where it was. */
    fun reopenClosed() {
        val (url, index) = closed.removeLastOrNull() ?: return
        val tab = Tab(nextId++, false, url)
        tabs.add(index.coerceIn(0, tabs.size), tab)
        select(tab)
        save()
    }

    /** Moves to the next (+1) or previous (-1) tab of the same kind. */
    fun switchTab(direction: Int) {
        val cur = selected ?: return
        val same = tabs.filter { it.private == cur.private }
        val next = same.getOrNull(same.indexOf(cur) + direction) ?: return
        select(next)
    }

    /** Asks the helper for this page's videos; the answer comes to [Tab.onMedia]. */
    fun requestMedia(tab: Tab, onResult: (List<MediaItem>) -> Unit) {
        val port = tab.helperPort ?: return onResult(emptyList())
        tab.onMedia = onResult
        port.postMessage(JSONObject().put("type", "media"))
    }

    fun closeAll(private: Boolean) {
        tabs.filter { it.private == private }.forEach { close(it) }
    }

    fun ensureSession(tab: Tab): GeckoSession {
        tab.session?.let { return it }
        val s = createSession(tab)
        s.open(Gecko.runtime)
        tab.session = s
        tab.pendingUrl?.let { load(tab, it) }
        tab.pendingUrl = null
        return s
    }

    fun load(tab: Tab, url: String) {
        if (url == NEW_TAB || url.isBlank()) {
            tab.url = NEW_TAB
            tab.title = ""
            return
        }
        val s = tab.session ?: run { tab.pendingUrl = url; ensureSession(tab) }
        tab.url = url
        s.loadUri(Native.cleanUrl(url))
    }

    /** Turns what the user typed into a URL: an address, or a search. */
    fun toUrl(input: String): String {
        val t = input.trim()
        return when {
            t.isEmpty() -> NEW_TAB
            Regex("^[a-zA-Z][a-zA-Z0-9+.-]*://").containsMatchIn(t) || t.startsWith("about:") -> t
            !t.contains(' ') && Regex("^[^\\s/]+\\.[a-zA-Z]{2,}(:\\d+)?(/.*)?$").matches(t) -> "https://$t"
            !t.contains(' ') && Regex("^(localhost|\\d{1,3}(\\.\\d{1,3}){3})(:\\d+)?(/.*)?$").matches(t) -> "http://$t"
            else -> prefs.searchEngine.url(t)
        }
    }

    fun save() {
        prefs.savedTabs = tabs.filter { !it.private && !it.isNewTab }.map { it.url }
        val normal = tabs.filter { !it.private && !it.isNewTab }
        prefs.savedSelected = normal.indexOfFirst { it.id == selectedId }.coerceAtLeast(0)
    }

    // ------------------------------------------------------------ per-site settings

    private fun applySiteSettings(tab: Tab) {
        val s = tab.session ?: return
        val host = tab.host
        val js = host !in prefs.noScriptSites
        if (s.settings.allowJavascript != js) s.settings.allowJavascript = js
        val desktop = host in prefs.desktopSites
        tab.desktop = desktop
        val ua = if (desktop) GeckoSessionSettings.USER_AGENT_MODE_DESKTOP else GeckoSessionSettings.USER_AGENT_MODE_MOBILE
        if (s.settings.userAgentMode != ua) {
            s.settings.userAgentMode = ua
            s.settings.viewportMode =
                if (desktop) GeckoSessionSettings.VIEWPORT_MODE_DESKTOP else GeckoSessionSettings.VIEWPORT_MODE_MOBILE
        }
    }

    fun toggleDesktop(tab: Tab) {
        val host = tab.host
        if (host.isEmpty()) return
        prefs.desktopSites = if (host in prefs.desktopSites) prefs.desktopSites - host else prefs.desktopSites + host
        applySiteSettings(tab)
        tab.session?.reload()
    }

    fun toggleScripts(tab: Tab) {
        val host = tab.host
        if (host.isEmpty()) return
        prefs.noScriptSites = if (host in prefs.noScriptSites) prefs.noScriptSites - host else prefs.noScriptSites + host
        applySiteSettings(tab)
        tab.session?.reload()
    }

    /** Sends a message to the helper extension's content script in this tab. */
    fun helper(tab: Tab, msg: JSONObject) {
        tab.helperPort?.postMessage(msg)
    }

    fun setDarkSites(on: Boolean) {
        prefs.darkSites = on
        tabs.forEach { helper(it, JSONObject().put("type", "dark").put("on", on)) }
    }

    fun readerMode(tab: Tab) {
        if (tab.helperPort == null) {
            toast = "Reader mode isn't available on this page"
            return
        }
        helper(tab, JSONObject().put("type", "reader"))
    }

    fun openExternal(uri: String): Boolean {
        val intent = try {
            if (uri.startsWith("intent:")) Intent.parseUri(uri, Intent.URI_INTENT_SCHEME) else Intent(Intent.ACTION_VIEW, Uri.parse(uri))
        } catch (e: Exception) {
            return false
        }
        intent.addCategory(Intent.CATEGORY_BROWSABLE)
        intent.component = null
        intent.selector = null
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            appContext.startActivity(intent)
            true
        } catch (e: ActivityNotFoundException) {
            // intent:// links can carry a web fallback.
            val fallback = Uri.parse(uri).getQueryParameter("browser_fallback_url")
                ?: Regex("S\\.browser_fallback_url=([^;]+)").find(uri)?.groupValues?.get(1)?.let { Uri.decode(it) }
            if (fallback != null) selected?.let { load(it, fallback) }
            fallback != null
        }
    }

    // ------------------------------------------------------------ session setup

    private fun createSession(tab: Tab): GeckoSession {
        val settings = GeckoSessionSettings.Builder()
            .usePrivateMode(tab.private)
            .useTrackingProtection(true)
            .build()
        val s = GeckoSession(settings)

        s.navigationDelegate = object : GeckoSession.NavigationDelegate {
            override fun onLocationChange(
                session: GeckoSession,
                url: String?,
                perms: MutableList<GeckoSession.PermissionDelegate.ContentPermission>,
                hasUserGesture: Boolean,
            ) {
                val u = url ?: return
                if (u == NEW_TAB && tab.isNewTab) return
                tab.url = u
                applySiteSettings(tab)
                save()
            }

            override fun onCanGoBack(session: GeckoSession, canGoBack: Boolean) {
                tab.canGoBack = canGoBack
            }

            override fun onCanGoForward(session: GeckoSession, canGoForward: Boolean) {
                tab.canGoForward = canGoForward
            }

            override fun onLoadRequest(
                session: GeckoSession,
                request: GeckoSession.NavigationDelegate.LoadRequest,
            ): GeckoResult<AllowOrDeny>? {
                val uri = request.uri
                val scheme = Uri.parse(uri).scheme?.lowercase() ?: ""
                if (scheme !in setOf("http", "https", "about", "data", "blob", "file", "resource", "moz-extension", "view-source")) {
                    openExternal(uri)
                    return GeckoResult.fromValue(AllowOrDeny.DENY)
                }
                // Strip tracking parameters and skip redirect wrappers.
                val clean = Native.cleanUrl(uri)
                if (clean != uri && (scheme == "http" || scheme == "https")) {
                    session.loadUri(clean)
                    return GeckoResult.fromValue(AllowOrDeny.DENY)
                }
                return null
            }

            override fun onNewSession(session: GeckoSession, uri: String): GeckoResult<GeckoSession>? {
                // target=_blank links and window.open: a new tab next to this one.
                val t = Tab(nextId++, tab.private, uri)
                t.pendingUrl = null
                val ns = createSession(t)
                t.session = ns
                val index = tabs.indexOf(tab) + 1
                tabs.add(index.coerceIn(0, tabs.size), t)
                // GeckoView opens the returned session itself; show it once it has.
                tabs.forEach { other -> if (other !== t) other.session?.setActive(false) }
                selectedId = t.id
                save()
                return GeckoResult.fromValue(ns)
            }
        }

        s.progressDelegate = object : GeckoSession.ProgressDelegate {
            override fun onPageStart(session: GeckoSession, url: String) {
                tab.progress = 5
                tab.blocked = 0
                tab.trackers = 0
                tab.mediaFound = 0
                tab.scrollY = 0
                if (tab.id == selectedId) toolbarShown = true
            }

            override fun onPageStop(session: GeckoSession, success: Boolean) {
                tab.progress = 100
                if (tab.helperPort != null && prefs.darkSites) {
                    helper(tab, JSONObject().put("type", "dark").put("on", true))
                }
            }

            override fun onProgressChange(session: GeckoSession, progress: Int) {
                tab.progress = progress
            }

            override fun onSecurityChange(session: GeckoSession, securityInfo: GeckoSession.ProgressDelegate.SecurityInformation) {
                tab.secure = securityInfo.isSecure
            }
        }

        s.contentDelegate = object : GeckoSession.ContentDelegate {
            override fun onTitleChange(session: GeckoSession, title: String?) {
                tab.title = title ?: ""
                if (!tab.private && title != null) db.setTitle(tab.url, title)
            }

            override fun onFullScreen(session: GeckoSession, fullScreen: Boolean) {
                tab.fullscreen = fullScreen
            }

            override fun onContextMenu(
                session: GeckoSession,
                screenX: Int,
                screenY: Int,
                element: GeckoSession.ContentDelegate.ContextElement,
            ) {
                contextMenu = ContextMenuRequest(tab, element)
            }

            override fun onExternalResponse(session: GeckoSession, response: WebResponse) {
                Downloads.save(appContext, response)
            }

            override fun onCloseRequest(session: GeckoSession) {
                close(tab)
            }

            override fun onCrash(session: GeckoSession) {
                recover(tab)
            }

            override fun onKill(session: GeckoSession) {
                recover(tab)
            }
        }

        s.historyDelegate = object : GeckoSession.HistoryDelegate {
            override fun onVisited(session: GeckoSession, url: String, lastVisitedURL: String?, flags: Int): GeckoResult<Boolean>? {
                val topLevel = flags and GeckoSession.HistoryDelegate.VISIT_TOP_LEVEL != 0
                val redirect = flags and (GeckoSession.HistoryDelegate.VISIT_REDIRECT_SOURCE or
                    GeckoSession.HistoryDelegate.VISIT_REDIRECT_SOURCE_PERMANENT) != 0
                if (tab.private || !topLevel || redirect) return GeckoResult.fromValue(false)
                if (url.startsWith("http")) db.visit(url, tab.title)
                return GeckoResult.fromValue(true)
            }
        }

        s.contentBlockingDelegate = object : ContentBlocking.Delegate {
            override fun onContentBlocked(session: GeckoSession, event: ContentBlocking.BlockEvent) {
                tab.trackers++
            }
        }

        s.mediaSessionDelegate = object : MediaSession.Delegate {
            override fun onActivated(session: GeckoSession, mediaSession: MediaSession) {
                tab.media = mediaSession
            }

            override fun onDeactivated(session: GeckoSession, mediaSession: MediaSession) {
                tab.media = null
                tab.mediaPlaying = false
                MediaPlaybackService.update(appContext)
            }

            override fun onMetadata(session: GeckoSession, mediaSession: MediaSession, meta: MediaSession.Metadata) {
                tab.mediaTitle = meta.title ?: ""
                tab.mediaArtist = meta.artist ?: ""
                MediaPlaybackService.update(appContext)
            }

            override fun onPlay(session: GeckoSession, mediaSession: MediaSession) {
                tab.media = mediaSession
                tab.mediaPlaying = true
                MediaPlaybackService.update(appContext)
            }

            override fun onPause(session: GeckoSession, mediaSession: MediaSession) {
                tab.mediaPlaying = false
                MediaPlaybackService.update(appContext)
            }

            override fun onStop(session: GeckoSession, mediaSession: MediaSession) {
                tab.mediaPlaying = false
                MediaPlaybackService.update(appContext)
            }
        }

        s.scrollDelegate = object : GeckoSession.ScrollDelegate {
            override fun onScrollChanged(session: GeckoSession, scrollX: Int, scrollY: Int) {
                val dy = scrollY - tab.scrollY
                tab.scrollY = scrollY
                if (tab.id != selectedId || !prefs.hideToolbarOnScroll) return
                when {
                    scrollY < 40 -> toolbarShown = true
                    dy > 12 -> toolbarShown = false
                    dy < -12 -> toolbarShown = true
                }
            }
        }

        s.promptDelegate = Prompts(tab)
        s.permissionDelegate = Permissions(tab)
        attachHelper(tab, s)
        return s
    }

    /** Hooks the helper extension's per-tab port (reader mode, dark mode). */
    fun attachHelper(tab: Tab, s: GeckoSession) {
        val ext = Gecko.helper.value ?: return
        s.webExtensionController.setMessageDelegate(
            ext,
            object : WebExtension.MessageDelegate {
                override fun onConnect(port: WebExtension.Port) {
                    tab.helperPort = port
                    port.setDelegate(object : WebExtension.PortDelegate {
                        override fun onPortMessage(message: Any, port: WebExtension.Port) {
                            val json = message as? JSONObject ?: return
                            when (json.optString("type")) {
                                "reader" -> if (!json.optBoolean("ok", true)) toast = "This page can't be shown in reader mode"
                                "mediaFound" -> tab.mediaFound = maxOf(tab.mediaFound, json.optInt("count", 0))
                                "media" -> {
                                    val arr = json.optJSONArray("items")
                                    val title = json.optString("title").ifBlank { tab.title }
                                    val items = (0 until (arr?.length() ?: 0)).mapNotNull { i ->
                                        arr?.optJSONObject(i)?.let { MediaItem.from(it, tab.url, title) }
                                    }.filter { it.url.startsWith("http") }
                                    tab.onMedia?.invoke(items)
                                    tab.onMedia = null
                                }
                            }
                        }

                        override fun onDisconnect(port: WebExtension.Port) {
                            if (tab.helperPort === port) tab.helperPort = null
                        }
                    })
                    if (prefs.darkSites) port.postMessage(JSONObject().put("type", "dark").put("on", true))
                }
            },
            Gecko.NATIVE_APP,
        )
    }

    /** Re-hooks the helper on existing tabs once the extension has loaded. */
    fun onHelperReady() {
        tabs.forEach { t -> t.session?.let { attachHelper(t, it) } }
    }

    private fun recover(tab: Tab) {
        val url = tab.url
        tab.session?.close()
        tab.session = null
        tab.pendingUrl = url
        if (selectedId == tab.id) {
            ensureSession(tab)
            tab.session?.setActive(true)
        }
        toast = "The page crashed and was reloaded"
    }
}
