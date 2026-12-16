package io.github.itzaeksia.tartarus.browser

import android.app.role.RoleManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.ArrowForward
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Slider
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab as M3Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.github.itzaeksia.tartarus.R
import java.text.DateFormat
import java.util.Date
import kotlin.coroutines.resume
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.StorageController

// ------------------------------------------------------------ menu

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MenuSheet(activity: BrowserActivity, tab: Tab, onDismiss: () -> Unit, onFind: () -> Unit, onOpen: (Sheet) -> Unit) {
    val dbVersion by Browser.db.version.collectAsState()
    val prefsVersion by Browser.prefs.version.collectAsState()
    val bookmarked = remember(dbVersion, tab.url) { Browser.db.isBookmarked(tab.url) }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.SpaceAround) {
            IconButton(onClick = { tab.session?.goBack(); onDismiss() }, enabled = tab.canGoBack) { Icon(Icons.Filled.ArrowBack, "Back") }
            IconButton(onClick = { tab.session?.goForward(); onDismiss() }, enabled = tab.canGoForward) { Icon(Icons.Filled.ArrowForward, "Forward") }
            IconButton(onClick = { tab.session?.reload(); onDismiss() }, enabled = !tab.isNewTab) { Icon(Icons.Filled.Refresh, "Reload") }
            IconButton(
                onClick = {
                    if (bookmarked) Browser.db.removeBookmark(tab.url) else Browser.db.addBookmark(tab.url, tab.title.ifBlank { tab.host })
                },
                enabled = !tab.isNewTab,
            ) { Icon(Icons.Filled.Star, "Bookmark", tint = if (bookmarked) Color(0xFFFFB300) else MaterialTheme.colorScheme.onSurface) }
            IconButton(onClick = { share(activity, tab.url, tab.title); onDismiss() }, enabled = !tab.isNewTab) {
                Icon(Icons.Filled.Share, "Share")
            }
        }
        HorizontalDivider(Modifier.padding(vertical = 4.dp))
        Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
            MenuItem("New tab") { Browser.newTab(NEW_TAB, private = false, select = true); onDismiss() }
            MenuItem("New private tab") { Browser.newTab(NEW_TAB, private = true, select = true); onDismiss() }
            if (Browser.canReopen) MenuItem("Reopen closed tab") { Browser.reopenClosed(); onDismiss() }
            MenuItem("Bookmarks, history and downloads") { onOpen(Sheet.LIBRARY) }
            if (!tab.isNewTab) {
                if (VideoDownloader.supported(tab.url)) {
                    MenuItem(if (tab.mediaFound > 0) "Download video (${tab.mediaFound} found)" else "Download video") { onOpen(Sheet.MEDIA) }
                }
                MenuItem("Find in page") { onFind() }
                MenuItem("Reader mode") { Browser.readerMode(tab); onDismiss() }
                MenuSwitch("Desktop site", tab.desktop) { Browser.toggleDesktop(tab) }
                MenuItem("Copy link") {
                    activity.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("link", tab.url))
                    Browser.toast = "Link copied"
                    onDismiss()
                }
                MenuItem("Save page as PDF") { savePdf(activity, tab); onDismiss() }
                MenuItem("Add to home screen") { addToHomeScreen(activity, tab); onDismiss() }
            }
            MenuSwitch("Dark mode for sites", prefsVersion.let { Browser.prefs.darkSites }) { Browser.setDarkSites(it) }
            MenuItem("Settings") { onOpen(Sheet.SETTINGS) }
        }
    }
}

@Composable
private fun MenuItem(text: String, onClick: () -> Unit) {
    Text(text, Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 24.dp, vertical = 14.dp))
}

@Composable
private fun MenuSwitch(text: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable { onChange(!checked) }.padding(horizontal = 24.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text, Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

// ------------------------------------------------------------ Shields

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ShieldsSheet(tab: Tab, onDismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    val v by Browser.prefs.version.collectAsState()
    val p = Browser.prefs
    val host = tab.host
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 24.dp).padding(bottom = 32.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(painterResource(R.drawable.ic_shield), null, tint = if (tab.shieldsUp) Color(0xFFE0533D) else Color.Gray,
                    modifier = Modifier.size(32.dp))
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(host.ifBlank { "New tab" }, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(
                        if (tab.shieldsUp) "Shields are UP" else "Shields are DOWN for this site",
                        style = MaterialTheme.typography.bodySmall,
                        color = if (tab.shieldsUp) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                    )
                }
                Switch(
                    checked = tab.shieldsUp,
                    enabled = host.isNotEmpty(),
                    onCheckedChange = { up ->
                        scope.launch {
                            val r = ShieldsBridge.setShields(tab.url, up)
                            if (r == null) {
                                Browser.toast = "Couldn't reach the blocker. Try again in a moment."
                            } else {
                                tab.shieldsUp = r
                                tab.session?.reload()
                            }
                        }
                    },
                )
            }
            Spacer(Modifier.height(16.dp))
            Text("${tab.blocked + tab.trackers}", style = MaterialTheme.typography.displaySmall, fontWeight = FontWeight.Bold)
            Text("ads, trackers and other junk blocked on this page", style = MaterialTheme.typography.bodySmall)
            if (tab.trackers > 0) {
                Text("including ${tab.trackers} caught by tracker protection", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            HorizontalDivider(Modifier.padding(vertical = 16.dp))
            Text("This site", style = MaterialTheme.typography.titleSmall)
            ToggleRow("Block scripts", "Breaks most sites; stops nearly all tracking", v.let { host in p.noScriptSites }, host.isNotEmpty()) {
                Browser.toggleScripts(tab)
            }
            HorizontalDivider(Modifier.padding(vertical = 16.dp))
            Text("All sites", style = MaterialTheme.typography.titleSmall)
            ToggleRow("Strict tracker blocking", "Blocks social, analytics and cross-site trackers", v.let { p.strictTrackers }) {
                p.strictTrackers = it
                Gecko.apply(p)
            }
            ToggleRow("Block fingerprinting", "Stops sites identifying your phone from its settings", v.let { p.blockFingerprinting }) {
                p.blockFingerprinting = it
                Gecko.apply(p)
            }
            ToggleRow("Block cross-site cookies", "Each site gets its own cookie jar", v.let { p.blockCrossSiteCookies }) {
                p.blockCrossSiteCookies = it
                Gecko.apply(p)
            }
            ToggleRow("HTTPS everywhere", "Upgrade every connection and warn before insecure sites", v.let { p.httpsOnly }) {
                p.httpsOnly = it
                Gecko.apply(p)
            }
        }
    }
}

@Composable
private fun ToggleRow(title: String, sub: String?, checked: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title)
            if (sub != null) Text(sub, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = checked, enabled = enabled, onCheckedChange = onChange)
    }
}

// ------------------------------------------------------------ tabs

@Composable
fun TabsScreen(onDismiss: () -> Unit) {
    var showPrivate by remember { mutableStateOf(Browser.selected?.private == true) }
    FullScreen(onDismiss) {
        Column(Modifier.fillMaxSize()) {
            Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onDismiss) { Icon(Icons.Filled.Close, "Close") }
                TabRow(selectedTabIndex = if (showPrivate) 1 else 0, modifier = Modifier.weight(1f)) {
                    M3Tab(selected = !showPrivate, onClick = { showPrivate = false }, text = {
                        Text("Tabs (${Browser.tabs.count { !it.private }})")
                    })
                    M3Tab(selected = showPrivate, onClick = { showPrivate = true }, text = {
                        Text("Private (${Browser.tabs.count { it.private }})")
                    })
                }
                TextButton(onClick = { Browser.closeAll(showPrivate) }) { Text("Close all") }
            }
            Box(Modifier.weight(1f)) {
                val list = Browser.tabs.filter { it.private == showPrivate }
                if (list.isEmpty()) {
                    Text(
                        if (showPrivate) "No private tabs. History, cookies and site data from private tabs are deleted when you close them." else "No tabs",
                        Modifier.align(Alignment.Center).padding(32.dp),
                    )
                }
                LazyVerticalGrid(columns = GridCells.Fixed(2), modifier = Modifier.fillMaxSize().padding(8.dp)) {
                    items(list, key = { it.id }) { t ->
                        TabCard(t, selected = t.id == Browser.selectedId, onClick = {
                            Browser.select(t)
                            onDismiss()
                        }, onClose = { Browser.close(t) })
                    }
                }
                FloatingActionButton(
                    onClick = {
                        Browser.newTab(NEW_TAB, private = showPrivate, select = true)
                        onDismiss()
                    },
                    modifier = Modifier.align(Alignment.BottomEnd).padding(24.dp),
                ) { Icon(Icons.Filled.Add, "New tab") }
            }
        }
    }
}

@Composable
private fun TabCard(tab: Tab, selected: Boolean, onClick: () -> Unit, onClose: () -> Unit) {
    Card(
        Modifier.padding(6.dp).fillMaxWidth().aspectRatio(0.8f).clickable(onClick = onClick),
        colors = CardDefaults.cardColors(
            containerColor = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
        ),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(start = 10.dp)) {
            Text(
                tab.title.ifBlank { if (tab.isNewTab) "New tab" else tab.host },
                Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.labelLarge,
            )
            IconButton(onClick = onClose) { Icon(Icons.Filled.Close, "Close tab", modifier = Modifier.size(18.dp)) }
        }
        Box(Modifier.fillMaxSize().padding(10.dp), contentAlignment = Alignment.Center) {
            Text(
                if (tab.isNewTab) "New tab" else tab.host.removePrefix("www."),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

// ------------------------------------------------------------ library

@Composable
fun LibraryScreen(activity: BrowserActivity, onDismiss: () -> Unit) {
    var page by remember { mutableIntStateOf(0) }
    val dbVersion by Browser.db.version.collectAsState()
    val tab = Browser.selected
    val dateFormat = remember { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT) }
    FullScreen(onDismiss) {
        Column(Modifier.fillMaxSize()) {
            Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onDismiss) { Icon(Icons.Filled.Close, "Close") }
                TabRow(selectedTabIndex = page, modifier = Modifier.weight(1f)) {
                    listOf("Bookmarks", "History", "Downloads").forEachIndexed { i, label ->
                        M3Tab(selected = page == i, onClick = { page = i }, text = { Text(label) })
                    }
                }
            }
            if (page == 1) {
                TextButton(onClick = { Browser.db.clearHistory() }, modifier = Modifier.padding(start = 8.dp)) { Text("Clear history") }
            }
            LazyColumn(Modifier.fillMaxSize()) {
                when (page) {
                    0 -> {
                        val list = dbVersion.let { Browser.db.bookmarks() }
                        if (list.isEmpty()) item { Empty("No bookmarks yet. Tap the star in the menu to add one.") }
                        items(list, key = { it.url }) { s ->
                            LibraryRow(s.title.ifBlank { s.url }, s.url, onDelete = { Browser.db.removeBookmark(s.url) }) {
                                tab?.let { Browser.load(it, s.url) }
                                onDismiss()
                            }
                        }
                    }
                    1 -> {
                        val list = dbVersion.let { Browser.db.history() }
                        if (list.isEmpty()) item { Empty("No history. Private tabs never appear here.") }
                        items(list, key = { it.url }) { s ->
                            LibraryRow(s.title.ifBlank { s.url }, dateFormat.format(Date(s.time)) + " · " + s.url,
                                onDelete = { Browser.db.deleteHistory(s.url) }) {
                                tab?.let { Browser.load(it, s.url) }
                                onDismiss()
                            }
                        }
                    }
                    else -> {
                        val list = dbVersion.let { Browser.db.downloads() }
                        if (list.isEmpty()) item { Empty("No downloads yet.") }
                        items(list, key = { it.id }) { d ->
                            val p = Downloads.progress[d.id]
                            val status = when (d.status) {
                                0 -> if (p != null && p > 0f) "Downloading… ${(p * 100).toInt()}%" else "Downloading…"
                                1 -> formatSize(d.size)
                                else -> "Failed"
                            }
                            LibraryRow(d.name, dateFormat.format(Date(d.time)) + " · " + status, onDelete = { Browser.db.deleteDownload(d.id) }) {
                                Downloads.open(activity, d)
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun formatSize(b: Long): String = when {
    b >= 1L shl 30 -> String.format("%.1f GB", b / (1L shl 30).toDouble())
    b >= 1L shl 20 -> String.format("%.1f MB", b / (1L shl 20).toDouble())
    b >= 1L shl 10 -> String.format("%.0f KB", b / 1024.0)
    else -> "$b B"
}

@Composable
private fun Empty(text: String) {
    Text(text, Modifier.fillMaxWidth().padding(32.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun LibraryRow(title: String, sub: String, onDelete: () -> Unit, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(vertical = 10.dp)) {
            Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(sub, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        IconButton(onClick = onDelete) { Icon(Icons.Filled.Delete, "Delete") }
    }
}

// ------------------------------------------------------------ settings

@Composable
fun BrowserSettingsScreen(activity: BrowserActivity, onDismiss: () -> Unit) {
    val v by Browser.prefs.version.collectAsState()
    val p = Browser.prefs
    var confirmClear by remember { mutableStateOf(false) }
    FullScreen(onDismiss) {
        Column(Modifier.fillMaxSize()) {
            Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onDismiss) { Icon(Icons.Filled.Close, "Close") }
                Text("Browser settings", style = MaterialTheme.typography.titleLarge)
            }
            Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 32.dp)) {
                Section("Search engine")
                val current = v.let { p.searchEngineId }
                SEARCH_ENGINES.forEach { e ->
                    Row(
                        Modifier.fillMaxWidth().selectable(current == e.id) { p.searchEngineId = e.id },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = current == e.id, onClick = null)
                        Text(e.label, Modifier.padding(start = 8.dp, top = 10.dp, bottom = 10.dp))
                    }
                }
                ToggleRow("Search suggestions", "From DuckDuckGo, never in private tabs", v.let { p.suggestions }) { p.suggestions = it }

                Section("Layout")
                ToggleRow("Address bar at the bottom", "Easier to reach with your thumb", v.let { p.toolbarBottom }) { p.toolbarBottom = it }
                ToggleRow("Hide address bar while scrolling", "More room for the page; scroll up to bring it back", v.let { p.hideToolbarOnScroll }) {
                    p.hideToolbarOnScroll = it
                    if (!it) Browser.toolbarShown = true
                }
                ToggleRow("Swipe the address bar to switch tabs", "Long-press it to copy the link", v.let { p.swipeTabs }) { p.swipeTabs = it }
                val scale = v.let { p.textScale }
                Text("Text size: $scale%", Modifier.padding(top = 8.dp))
                Slider(
                    value = scale.toFloat(),
                    onValueChange = { p.textScale = (it / 10f).roundToInt() * 10 },
                    onValueChangeFinished = { Gecko.apply(p) },
                    valueRange = 50f..200f,
                    steps = 14,
                )
                ToggleRow("Always allow zoom", "Pinch-zoom even on sites that try to block it", v.let { p.forceZoom }) {
                    p.forceZoom = it
                    Gecko.apply(p)
                }

                Section("Privacy")
                ToggleRow("Strict tracker blocking", null, v.let { p.strictTrackers }) { p.strictTrackers = it; Gecko.apply(p) }
                ToggleRow("Block fingerprinting", null, v.let { p.blockFingerprinting }) { p.blockFingerprinting = it; Gecko.apply(p) }
                ToggleRow("Block cross-site cookies", null, v.let { p.blockCrossSiteCookies }) { p.blockCrossSiteCookies = it; Gecko.apply(p) }
                ToggleRow("HTTPS everywhere", null, v.let { p.httpsOnly }) { p.httpsOnly = it; Gecko.apply(p) }
                ToggleRow("Tell sites not to sell my data", "Global Privacy Control", v.let { p.globalPrivacyControl }) {
                    p.globalPrivacyControl = it
                    Gecko.apply(p)
                }
                TextButton(onClick = { confirmClear = true }) { Text("Clear browsing data") }

                Section("Pages and media")
                ToggleRow("Dark mode for sites", "Darkens sites that don't have a dark theme", v.let { p.darkSites }) { Browser.setDarkSites(it) }
                ToggleRow("Background play", "Keep videos and music playing with the screen off or the app closed", v.let { p.backgroundPlay }) {
                    p.backgroundPlay = it
                }

                Section("Blocking")
                ToggleRow(
                    "Hide annoyances",
                    "Cookie notices, \"open in app\" banners and newsletter pop-ups",
                    v.let { p.hideAnnoyances },
                ) {
                    p.hideAnnoyances = it
                    ShieldsBridge.setAnnoyances(it)
                }
                Text(
                    "Websites are filtered by uBlock Origin (built in) plus Firefox's tracking protection. " +
                        "Use the shield in the address bar to switch blocking off for one site.",
                    style = MaterialTheme.typography.bodySmall,
                )
                TextButton(onClick = { openUboDashboard(); onDismiss() }) { Text("Advanced blocking settings (uBlock Origin)") }

                Section("Default browser")
                TextButton(onClick = { makeDefault(activity) }) { Text("Make Tartarus my default browser") }
            }
        }
    }
    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("Clear browsing data?") },
            text = { Text("Deletes history, cookies, site data and the cache. Bookmarks and downloads stay.") },
            confirmButton = {
                TextButton(onClick = {
                    Browser.db.clearHistory()
                    Gecko.runtime.storageController.clearData(StorageController.ClearFlags.ALL)
                    Browser.toast = "Browsing data cleared"
                    confirmClear = false
                }) { Text("Clear") }
            },
            dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("Cancel") } },
        )
    }
}

private fun openUboDashboard() {
    val ext = Gecko.ubo.value ?: run {
        Browser.toast = "uBlock Origin is still loading"
        return
    }
    val url = ext.metaData.optionsPageUrl ?: run {
        Browser.toast = "uBlock Origin settings aren't available"
        return
    }
    Browser.newTab(url, private = false, select = true)
}

private fun makeDefault(activity: BrowserActivity) {
    try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val rm = activity.getSystemService(RoleManager::class.java)
            if (rm.isRoleAvailable(RoleManager.ROLE_BROWSER) && !rm.isRoleHeld(RoleManager.ROLE_BROWSER)) {
                @Suppress("DEPRECATION")
                activity.startActivityForResult(rm.createRequestRoleIntent(RoleManager.ROLE_BROWSER), 7)
                return
            }
        }
        activity.startActivity(Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS))
    } catch (_: Exception) {
        Browser.toast = "Open your phone's Settings > Apps > Default apps"
    }
}

@Composable
private fun Section(title: String) {
    Text(title, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(top = 20.dp, bottom = 4.dp))
}

// ------------------------------------------------------------ context menu

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ContextMenuSheet(activity: BrowserActivity, req: ContextMenuRequest, onDismiss: () -> Unit) {
    val el = req.element
    val link = el.linkUri
    val src = el.srcUri
    val isImage = el.type == GeckoSession.ContentDelegate.ContextElement.TYPE_IMAGE
    if (link == null && src == null) {
        LaunchedEffect(req) { onDismiss() }
        return
    }
    fun copy(text: String) {
        activity.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("link", text))
        Browser.toast = "Copied"
    }
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.padding(bottom = 24.dp)) {
            Text(link ?: src ?: "", Modifier.padding(horizontal = 24.dp, vertical = 8.dp), maxLines = 2,
                overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
            HorizontalDivider()
            if (link != null) {
                MenuItem("Open in new tab") {
                    Browser.newTab(link, private = req.tab.private, select = false, after = req.tab)
                    Browser.toast = "Opened in a new tab"
                    onDismiss()
                }
                MenuItem("Open in private tab") { Browser.newTab(link, private = true, select = true); onDismiss() }
                MenuItem("Copy link") { copy(link); onDismiss() }
                MenuItem("Share link") { share(activity, link); onDismiss() }
                MenuItem("Download link") { Downloads.fetch(activity, link, req.tab.private); onDismiss() }
            }
            val isMedia = el.type == GeckoSession.ContentDelegate.ContextElement.TYPE_VIDEO ||
                el.type == GeckoSession.ContentDelegate.ContextElement.TYPE_AUDIO
            if (src != null && isMedia && VideoDownloader.supported(req.tab.url)) {
                MenuItem("Download video") {
                    if (src.startsWith("http")) {
                        val hls = Regex("\\.m3u8(\\?|$)", RegexOption.IGNORE_CASE).containsMatchIn(src)
                        val item = MediaItem(src, if (hls) "hls" else "file", if (hls) "" else "video/mp4", -1, req.tab.url,
                            req.tab.title.ifBlank { req.tab.host })
                        if (hls) {
                            Browser.toast = "Use the download button in the address bar to pick a quality"
                        } else {
                            VideoDownloader.download(activity, MediaChoice(item, "Video", "", null), req.tab.private)
                        }
                    } else {
                        Browser.toast = "Use the download button in the address bar for this video"
                    }
                    onDismiss()
                }
            }
            if (src != null && isImage) {
                MenuItem("Open image in new tab") { Browser.newTab(src, private = req.tab.private, select = true); onDismiss() }
                MenuItem("Download image") { Downloads.fetch(activity, src, req.tab.private); onDismiss() }
                MenuItem("Copy image address") { copy(src); onDismiss() }
            }
        }
    }
}

// ------------------------------------------------------------ video downloader

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MediaSheet(activity: BrowserActivity, tab: Tab, onDismiss: () -> Unit) {
    var choices by remember { mutableStateOf<List<MediaChoice>?>(null) }
    LaunchedEffect(tab.id, tab.url) {
        choices = null
        if (!VideoDownloader.supported(tab.url)) {
            choices = emptyList()
            return@LaunchedEffect
        }
        val items = withTimeoutOrNull(4000) {
            suspendCancellableCoroutine { c -> Browser.requestMedia(tab) { if (c.isActive) c.resume(it) } }
        } ?: emptyList()
        choices = withContext(Dispatchers.IO) { VideoDownloader.choices(items, tab.private) }
    }
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.padding(horizontal = 24.dp).padding(bottom = 32.dp)) {
            Text("Download video", style = MaterialTheme.typography.titleLarge)
            val list = choices
            when {
                list == null -> Row(Modifier.padding(vertical = 24.dp), verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(24.dp))
                    Spacer(Modifier.width(16.dp))
                    Text("Looking for videos on this page")
                }
                list.isEmpty() -> Text(
                    "No video found yet. Start playing the video, then try again. " +
                        "Videos protected with DRM (Netflix, Disney+ and similar) can't be saved.",
                    Modifier.padding(vertical = 16.dp),
                )
                else -> LazyColumn {
                    items(list) { c ->
                        Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(c.label, fontWeight = FontWeight.Medium)
                                Text(
                                    c.blocked ?: c.detail,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (c.blocked != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                                )
                            }
                            TextButton(
                                enabled = c.blocked == null,
                                onClick = {
                                    VideoDownloader.download(activity, c, tab.private)
                                    onDismiss()
                                },
                            ) { Text("Download") }
                        }
                    }
                }
            }
        }
    }
}

private fun savePdf(activity: BrowserActivity, tab: Tab) {
    val s = tab.session ?: return
    val name = Downloads.safeName(tab.title.ifBlank { tab.host }, "pdf")
    s.saveAsPdf().accept(
        { stream -> if (stream != null) Downloads.saveStream(activity, name, "application/pdf", stream) },
        { Browser.toast = "Couldn't save this page as a PDF" },
    )
}

/** Pins a shortcut to the page on the home screen. */
private fun addToHomeScreen(activity: BrowserActivity, tab: Tab) {
    if (!ShortcutManagerCompat.isRequestPinShortcutSupported(activity)) {
        Browser.toast = "Your home screen doesn't support shortcuts"
        return
    }
    val label = tab.title.ifBlank { tab.host }.take(40)
    val size = 192
    val bmp = android.graphics.Bitmap.createBitmap(size, size, android.graphics.Bitmap.Config.ARGB_8888)
    val canvas = android.graphics.Canvas(bmp)
    val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
    paint.color = 0xFF3B1F6B.toInt()
    canvas.drawCircle(size / 2f, size / 2f, size / 2f, paint)
    paint.color = android.graphics.Color.WHITE
    paint.textSize = size * 0.5f
    paint.textAlign = android.graphics.Paint.Align.CENTER
    paint.typeface = android.graphics.Typeface.DEFAULT_BOLD
    val letter = tab.host.removePrefix("www.").take(1).uppercase().ifBlank { "T" }
    canvas.drawText(letter, size / 2f, size / 2f - (paint.descent() + paint.ascent()) / 2, paint)
    val intent = Intent(Intent.ACTION_VIEW, android.net.Uri.parse(tab.url)).setClass(activity, BrowserActivity::class.java)
    val info = ShortcutInfoCompat.Builder(activity, "page-" + tab.url.hashCode())
        .setShortLabel(label)
        .setIcon(IconCompat.createWithBitmap(bmp))
        .setIntent(intent)
        .build()
    ShortcutManagerCompat.requestPinShortcut(activity, info, null)
}

// ------------------------------------------------------------ helpers

@Composable
fun FullScreen(onDismiss: () -> Unit, content: @Composable () -> Unit) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        Box(
            Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface).windowInsetsPadding(WindowInsets.safeDrawing),
        ) { content() }
    }
}
