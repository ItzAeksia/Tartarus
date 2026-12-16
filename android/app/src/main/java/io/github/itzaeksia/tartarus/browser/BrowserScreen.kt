package io.github.itzaeksia.tartarus.browser

import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import io.github.itzaeksia.tartarus.R
import io.github.itzaeksia.tartarus.core.Native
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.mozilla.geckoview.BasicSelectionActionDelegate
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoView

private val PrivatePurple = Color(0xFF3B1F6B)

enum class Sheet { NONE, MENU, SHIELDS, TABS, LIBRARY, SETTINGS, MEDIA }

@Composable
fun BrowserScreen(activity: BrowserActivity) {
    val tab = Browser.selected ?: return
    val pip by activity.pip
    val prefsVersion by Browser.prefs.version.collectAsState()
    val bottom = prefsVersion.let { Browser.prefs.toolbarBottom }
    var editing by remember { mutableStateOf(false) }
    var finding by remember { mutableStateOf(false) }
    var sheet by remember { mutableStateOf(Sheet.NONE) }
    val snackbar = remember { SnackbarHostState() }

    // Full-screen video hides the bars.
    LaunchedEffect(tab.fullscreen) {
        val ctl = WindowCompat.getInsetsController(activity.window, activity.window.decorView)
        if (tab.fullscreen) {
            ctl.hide(WindowInsetsCompat.Type.systemBars())
            ctl.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        } else {
            ctl.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    // "Tab closed · Undo"
    LaunchedEffect(Browser.closedEvent) {
        if (Browser.closedEvent == 0) return@LaunchedEffect
        snackbar.currentSnackbarData?.dismiss()
        val r = snackbar.showSnackbar("Tab closed", actionLabel = "Undo", duration = SnackbarDuration.Short)
        if (r == SnackbarResult.ActionPerformed) Browser.reopenClosed()
    }

    ShieldsPoller(tab)

    BackHandler {
        val s = tab.session
        when {
            editing -> editing = false
            finding -> {
                s?.finder?.clear()
                finding = false
            }
            tab.fullscreen -> s?.exitFullScreen()
            tab.canGoBack -> s?.goBack()
            else -> activity.moveTaskToBack(true)
        }
    }

    val chrome = !tab.fullscreen && !pip
    val barVisible = chrome && (Browser.toolbarShown || editing || finding || tab.isNewTab || tab.progress < 100)
    val bar: @Composable () -> Unit = {
        AnimatedVisibility(
            visible = barVisible,
            enter = expandVertically(expandFrom = if (bottom) Alignment.Top else Alignment.Bottom),
            exit = shrinkVertically(shrinkTowards = if (bottom) Alignment.Top else Alignment.Bottom),
        ) {
            Column {
                if (bottom) Progress(tab)
                Toolbar(
                    tab = tab,
                    editing = editing,
                    onEdit = { editing = it },
                    onShields = { sheet = Sheet.SHIELDS },
                    onTabs = { sheet = Sheet.TABS },
                    onMenu = { sheet = Sheet.MENU },
                    onMedia = { sheet = Sheet.MEDIA },
                )
                if (!bottom) Progress(tab)
            }
        }
    }
    Column(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surface)
            .then(if (chrome) Modifier.windowInsetsPadding(WindowInsets.safeDrawing) else Modifier),
    ) {
        if (!bottom) bar()
        Box(Modifier.weight(1f).fillMaxWidth()) {
            GeckoHost(activity, tab)
            if (tab.isNewTab) NewTabPage(tab)
            if (editing && chrome) {
                Suggestions(tab, bottom, onPick = { url ->
                    editing = false
                    Browser.load(tab, url)
                })
            }
            SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter))
        }
        if (finding && chrome) FindBar(tab) { finding = false }
        if (bottom) bar()
    }

    when (sheet) {
        Sheet.MENU -> MenuSheet(
            activity, tab,
            onDismiss = { sheet = Sheet.NONE },
            onFind = { sheet = Sheet.NONE; finding = true },
            onOpen = { sheet = it },
        )
        Sheet.SHIELDS -> ShieldsSheet(tab) { sheet = Sheet.NONE }
        Sheet.TABS -> TabsScreen(onDismiss = { sheet = Sheet.NONE })
        Sheet.LIBRARY -> LibraryScreen(activity) { sheet = Sheet.NONE }
        Sheet.SETTINGS -> BrowserSettingsScreen(activity) { sheet = Sheet.NONE }
        Sheet.MEDIA -> MediaSheet(activity, tab) { sheet = Sheet.NONE }
        Sheet.NONE -> {}
    }
    Browser.contextMenu?.let { ContextMenuSheet(activity, it) { Browser.contextMenu = null } }
    Browser.prompt?.let { PromptDialogs(activity, it) }
    Toasts(activity)
}

@Composable
private fun Progress(tab: Tab) {
    if (tab.progress < 100 && !tab.isNewTab) {
        LinearProgressIndicator(progress = { tab.progress / 100f }, modifier = Modifier.fillMaxWidth().height(2.dp))
    } else {
        Spacer(Modifier.height(2.dp))
    }
}

/** Polls the bundled uBlock Origin for this page's blocked count and Shields state. */
@Composable
private fun ShieldsPoller(tab: Tab) {
    LaunchedEffect(tab.id, tab.url) {
        if (!tab.url.startsWith("http")) return@LaunchedEffect
        var last = 0
        while (true) {
            val s = ShieldsBridge.stats(tab.url)
            if (s != null) {
                if (s.blocked > last) Browser.prefs.totalBlocked += (s.blocked - last)
                last = s.blocked
                tab.blocked = s.blocked
                tab.shieldsUp = s.shieldsUp
            }
            delay(if (tab.progress < 100) 1000 else 3000)
        }
    }
}

@Composable
private fun GeckoHost(activity: BrowserActivity, tab: Tab) {
    AndroidView(
        modifier = Modifier.fillMaxSize(),
        factory = { ctx -> GeckoView(ctx) },
        update = { view ->
            val s = Browser.ensureSession(tab)
            if (view.session !== s) {
                view.releaseSession()
                if (s.selectionActionDelegate == null) s.selectionActionDelegate = BasicSelectionActionDelegate(activity)
                view.setSession(s)
                s.setActive(true)
            }
        },
    )
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Toolbar(
    tab: Tab,
    editing: Boolean,
    onEdit: (Boolean) -> Unit,
    onShields: () -> Unit,
    onTabs: () -> Unit,
    onMenu: () -> Unit,
    onMedia: () -> Unit,
) {
    val context = LocalContext.current
    val barColor = if (tab.private) PrivatePurple else MaterialTheme.colorScheme.surfaceContainer
    val onBar = if (tab.private) Color.White else MaterialTheme.colorScheme.onSurface
    val swipe = Browser.prefs.swipeTabs
    Row(
        Modifier.fillMaxWidth().background(barColor).padding(horizontal = 6.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (editing) {
            AddressField(tab, onDone = { url ->
                onEdit(false)
                Browser.load(tab, url)
            }, onCancel = { onEdit(false) })
            return@Row
        }
        var drag by remember { mutableFloatStateOf(0f) }
        Row(
            Modifier
                .weight(1f)
                .height(42.dp)
                .background(onBar.copy(alpha = 0.08f), RoundedCornerShape(21.dp))
                .then(
                    if (swipe) {
                        Modifier.pointerInput(tab.id) {
                            detectHorizontalDragGestures(
                                onDragStart = { drag = 0f },
                                onDragEnd = {
                                    // Swipe left for the next tab, right for the previous one.
                                    if (drag < -120f) Browser.switchTab(+1) else if (drag > 120f) Browser.switchTab(-1)
                                    drag = 0f
                                },
                                onDragCancel = { drag = 0f },
                            ) { _, dx -> drag += dx }
                        }
                    } else {
                        Modifier
                    },
                )
                .combinedClickable(
                    onClick = { onEdit(true) },
                    onLongClick = {
                        if (!tab.isNewTab) {
                            context.getSystemService(android.content.ClipboardManager::class.java)
                                .setPrimaryClip(android.content.ClipData.newPlainText("link", tab.url))
                            Browser.toast = "Link copied"
                        }
                    },
                )
                .padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            when {
                tab.isNewTab -> Icon(Icons.Filled.Search, null, tint = onBar.copy(alpha = 0.6f), modifier = Modifier.size(18.dp))
                tab.secure -> Icon(Icons.Filled.Lock, "Secure", tint = onBar.copy(alpha = 0.7f), modifier = Modifier.size(16.dp))
                else -> Icon(Icons.Filled.Warning, "Not secure", tint = Color(0xFFE0533D), modifier = Modifier.size(16.dp))
            }
            Spacer(Modifier.width(8.dp))
            Text(
                if (tab.isNewTab) "Search or enter address" else displayUrl(tab.url),
                color = if (tab.isNewTab) onBar.copy(alpha = 0.6f) else onBar,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                fontSize = 15.sp,
                modifier = Modifier.weight(1f),
            )
            if (tab.mediaFound > 0 && VideoDownloader.supported(tab.url)) {
                Icon(
                    painterResource(R.drawable.ic_download),
                    "Download video",
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(34.dp).clickable(onClick = onMedia).padding(6.dp),
                )
            }
        }
        ShieldButton(tab, onBar, onShields)
        TabCount(onBar, onTabs, onLong = { Browser.newTab(NEW_TAB, private = tab.private, select = true) })
        IconButton(onClick = onMenu) { Icon(Icons.Filled.MoreVert, "Menu", tint = onBar) }
    }
}

@Composable
private fun ShieldButton(tab: Tab, tint: Color, onClick: () -> Unit) {
    val count = tab.blocked + tab.trackers
    Box(Modifier.size(44.dp).clickable(onClick = onClick), contentAlignment = Alignment.Center) {
        Icon(
            painterResource(R.drawable.ic_shield),
            "Shields",
            tint = if (tab.shieldsUp && !tab.isNewTab) Color(0xFFE0533D) else tint.copy(alpha = 0.5f),
            modifier = Modifier.size(24.dp),
        )
        if (count > 0 && tab.shieldsUp) {
            Box(
                Modifier.align(Alignment.TopEnd).padding(top = 4.dp, end = 2.dp)
                    .background(MaterialTheme.colorScheme.primary, CircleShape).padding(horizontal = 4.dp),
            ) {
                Text(if (count > 99) "99+" else "$count", fontSize = 9.sp, color = MaterialTheme.colorScheme.onPrimary)
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TabCount(tint: Color, onClick: () -> Unit, onLong: () -> Unit) {
    val n = Browser.tabs.size
    Box(Modifier.size(44.dp).combinedClickable(onClick = onClick, onLongClick = onLong), contentAlignment = Alignment.Center) {
        Box(
            Modifier.size(22.dp).border(2.dp, tint, RoundedCornerShape(5.dp)),
            contentAlignment = Alignment.Center,
        ) {
            Text(if (n > 99) "99+" else "$n", fontSize = if (n > 99) 8.sp else 11.sp, fontWeight = FontWeight.Bold, color = tint)
        }
    }
}

private fun displayUrl(url: String): String {
    val u = android.net.Uri.parse(url)
    val host = u.host ?: return url
    return host.removePrefix("www.") + (u.path?.takeIf { it.length > 1 } ?: "")
}

@Composable
private fun androidx.compose.foundation.layout.RowScope.AddressField(tab: Tab, onDone: (String) -> Unit, onCancel: () -> Unit) {
    val start = if (tab.isNewTab) "" else tab.url
    var value by remember { mutableStateOf(TextFieldValue(start, TextRange(0, start.length))) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    LaunchedEffect(value.text) { SuggestState.query = value.text }
    TextField(
        value = value,
        onValueChange = { value = it },
        singleLine = true,
        placeholder = { Text("Search or enter address") },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go, autoCorrectEnabled = false),
        keyboardActions = KeyboardActions(onGo = { onDone(Browser.toUrl(value.text)) }),
        trailingIcon = {
            IconButton(onClick = { if (value.text.isEmpty()) onCancel() else value = TextFieldValue("") }) {
                Icon(Icons.Filled.Clear, "Clear")
            }
        },
        shape = RoundedCornerShape(21.dp),
        colors = TextFieldDefaults.colors(
            focusedIndicatorColor = Color.Transparent,
            unfocusedIndicatorColor = Color.Transparent,
        ),
        modifier = Modifier.weight(1f).focusRequester(focus),
    )
}

/** What's typed in the address bar, shared with the suggestion list. */
private object SuggestState {
    var query by mutableStateOf("")
}

@Composable
private fun Suggestions(tab: Tab, bottom: Boolean, onPick: (String) -> Unit) {
    val q = SuggestState.query.trim()
    var web by remember { mutableStateOf(emptyList<String>()) }
    val local = remember(q) { if (q.isEmpty()) Browser.db.topSites(6) else Browser.db.search(q) }
    LaunchedEffect(q) {
        web = emptyList()
        if (q.length < 2 || !Browser.prefs.suggestions || tab.private) return@LaunchedEffect
        delay(150)
        web = fetchSuggestions(q)
    }
    // With the address bar at the bottom, the best match sits next to it.
    LazyColumn(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface), reverseLayout = bottom) {
        if (q.isNotEmpty()) {
            item {
                SuggestionRow(Icons.Filled.Search, q, "Search with ${Browser.prefs.searchEngine.label}") {
                    onPick(Browser.toUrl(q))
                }
            }
        }
        items(web) { s -> SuggestionRow(Icons.Filled.Search, s, null) { onPick(Browser.prefs.searchEngine.url(s)) } }
        if (local.isNotEmpty()) item { HorizontalDivider() }
        items(local) { site -> SuggestionRow(null, site.title.ifBlank { site.url }, site.url) { onPick(site.url) } }
    }
}

@Composable
private fun SuggestionRow(icon: androidx.compose.ui.graphics.vector.ImageVector?, title: String, sub: String?, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            Icon(icon, null, modifier = Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        } else {
            Box(Modifier.size(20.dp).background(MaterialTheme.colorScheme.secondaryContainer, CircleShape))
        }
        Spacer(Modifier.width(14.dp))
        Column {
            Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (sub != null) {
                Text(sub, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

/** Search suggestions from DuckDuckGo (no account, no tracking cookies). */
private suspend fun fetchSuggestions(q: String): List<String> = withContext(Dispatchers.IO) {
    try {
        val conn = URL("https://duckduckgo.com/ac/?type=list&q=" + android.net.Uri.encode(q)).openConnection() as HttpURLConnection
        conn.connectTimeout = 3000
        conn.readTimeout = 3000
        val body = conn.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
        val arr = JSONArray(body).getJSONArray(1)
        (0 until arr.length()).map { arr.getString(it) }.take(6)
    } catch (_: Exception) {
        emptyList()
    }
}

@Composable
private fun NewTabPage(tab: Tab) {
    val dbVersion by Browser.db.version.collectAsState()
    val top = remember(dbVersion) { Browser.db.topSites(8) }
    val bookmarks = remember(dbVersion) { Browser.db.bookmarks().take(8) }
    val bg = if (tab.private) PrivatePurple else MaterialTheme.colorScheme.surface
    val fg = if (tab.private) Color.White else MaterialTheme.colorScheme.onSurface
    LazyColumn(
        Modifier.fillMaxSize().background(bg).padding(horizontal = 20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        item { Spacer(Modifier.height(36.dp)) }
        item {
            Icon(painterResource(R.drawable.ic_shield), null, tint = Color(0xFFE0533D), modifier = Modifier.size(56.dp))
        }
        if (tab.private) {
            item {
                Text("Private tab", color = fg, style = MaterialTheme.typography.headlineSmall, modifier = Modifier.padding(top = 12.dp))
                Text(
                    "Tartarus won't save your history, cookies or site data from private tabs once you close them. " +
                        "Your internet provider, employer and the sites you visit can still see what you do.",
                    color = fg.copy(alpha = 0.8f),
                    modifier = Modifier.padding(top = 8.dp),
                )
            }
        } else {
            item {
                val total = Browser.prefs.totalBlocked
                Text("$total", color = fg, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(top = 12.dp))
                Text("ads and trackers blocked in Tartarus Browser", color = fg.copy(alpha = 0.7f), style = MaterialTheme.typography.bodySmall)
            }
            if (top.isNotEmpty()) item { SiteGrid("Top sites", top, tab) }
            if (bookmarks.isNotEmpty()) item { SiteGrid("Bookmarks", bookmarks, tab) }
        }
        item { Spacer(Modifier.height(24.dp)) }
    }
}

@Composable
private fun SiteGrid(title: String, sites: List<Site>, tab: Tab) {
    Column(Modifier.fillMaxWidth().padding(top = 24.dp)) {
        Text(title, style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(bottom = 8.dp))
        sites.chunked(4).forEach { row ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                row.forEach { site -> SiteTile(site, Modifier.weight(1f)) { Browser.load(tab, site.url) } }
                repeat(4 - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

@Composable
private fun SiteTile(site: Site, modifier: Modifier, onClick: () -> Unit) {
    val host = android.net.Uri.parse(site.url).host?.removePrefix("www.") ?: site.url
    Column(modifier.clickable(onClick = onClick).padding(6.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.size(48.dp).background(MaterialTheme.colorScheme.secondaryContainer, RoundedCornerShape(14.dp)),
            contentAlignment = Alignment.Center) {
            Text(host.take(1).uppercase(), fontWeight = FontWeight.Bold, fontSize = 20.sp,
                color = MaterialTheme.colorScheme.onSecondaryContainer)
        }
        Text(site.title.ifBlank { host }, maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 11.sp,
            modifier = Modifier.padding(top = 4.dp))
    }
}

@Composable
private fun FindBar(tab: Tab, onClose: () -> Unit) {
    var text by remember { mutableStateOf("") }
    var result by remember { mutableStateOf("") }
    val finder = tab.session?.finder
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    fun show(r: GeckoSession.FinderResult?) {
        result = if (r == null || r.total == 0) "0/0" else "${r.current}/${r.total}"
    }
    Row(
        Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainer).imePadding().padding(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TextField(
            value = text,
            onValueChange = {
                text = it
                if (it.isEmpty()) {
                    finder?.clear()
                    result = ""
                } else {
                    finder?.find(it, 0)?.accept { r -> show(r) }
                }
            },
            singleLine = true,
            placeholder = { Text("Find in page") },
            modifier = Modifier.weight(1f).focusRequester(focus),
        )
        Text(result, modifier = Modifier.padding(horizontal = 8.dp), style = MaterialTheme.typography.bodySmall)
        IconButton(onClick = { finder?.find(null, GeckoSession.FINDER_FIND_BACKWARDS)?.accept { r -> show(r) } }) {
            Icon(Icons.Filled.KeyboardArrowUp, "Previous")
        }
        IconButton(onClick = { finder?.find(null, 0)?.accept { r -> show(r) } }) {
            Icon(Icons.Filled.KeyboardArrowDown, "Next")
        }
        IconButton(onClick = {
            finder?.clear()
            onClose()
        }) { Icon(Icons.Filled.Close, "Close") }
    }
}

@Composable
private fun Toasts(activity: BrowserActivity) {
    val msg = Browser.toast ?: return
    LaunchedEffect(msg) {
        android.widget.Toast.makeText(activity, msg, android.widget.Toast.LENGTH_SHORT).show()
        Browser.toast = null
    }
}

/** Shares a page or link with another app. */
fun share(activity: BrowserActivity, url: String, title: String? = null) {
    val i = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, Native.cleanUrl(url))
    if (title != null) i.putExtra(Intent.EXTRA_SUBJECT, title)
    activity.startActivity(Intent.createChooser(i, null))
}
