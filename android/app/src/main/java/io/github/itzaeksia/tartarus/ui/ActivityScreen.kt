package io.github.itzaeksia.tartarus.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.itzaeksia.tartarus.R
import io.github.itzaeksia.tartarus.TartarusApp
import io.github.itzaeksia.tartarus.core.Verdict
import io.github.itzaeksia.tartarus.data.LookupEvent
import java.text.DateFormat
import java.util.Date

/** Looks up an app's display name, caching results. */
class AppLabels(private val pm: PackageManager) {
    private val cache = HashMap<String, String>()
    fun label(pkg: String?): String? {
        if (pkg == null) return null
        return cache.getOrPut(pkg) {
            try {
                pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
            } catch (_: PackageManager.NameNotFoundException) {
                pkg
            }
        }
    }
}

@Composable
fun ActivityScreen(app: TartarusApp, modifier: Modifier) {
    val context = LocalContext.current
    val tick = rememberStatsTick(app)
    var blockedOnly by rememberSaveable { mutableStateOf(true) }
    var selected by remember { mutableStateOf<LookupEvent?>(null) }
    val labels = remember { AppLabels(context.packageManager) }
    val events = remember(tick, blockedOnly) {
        app.stats.recent().filter { !blockedOnly || it.blocked }
    }
    val timeFormat = remember { DateFormat.getTimeInstance(DateFormat.MEDIUM) }

    Column(modifier.fillMaxSize()) {
        Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(blockedOnly, { blockedOnly = true }, label = { Text(stringResource(R.string.blocked_only)) })
            FilterChip(!blockedOnly, { blockedOnly = false }, label = { Text(stringResource(R.string.all_lookups)) })
        }
        if (events.isEmpty()) {
            Text(stringResource(R.string.no_activity), Modifier.padding(16.dp))
        }
        LazyColumn(Modifier.fillMaxSize()) {
            items(events) { e ->
                Column(
                    Modifier.fillMaxWidth().clickable { selected = e }.padding(horizontal = 16.dp, vertical = 10.dp),
                ) {
                    Text(e.domain, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    val who = labels.label(e.pkg) ?: stringResource(R.string.unknown_app)
                    Text(
                        "${timeFormat.format(Date(e.time))} · $who · ${reason(e)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = if (e.blocked) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                HorizontalDivider()
            }
        }
    }

    selected?.let { e ->
        val appLabel = labels.label(e.pkg)
        AlertDialog(
            onDismissRequest = { selected = null },
            title = { Text(e.domain) },
            text = {
                Column {
                    Text(reason(e))
                    if (e.blocked) Text(stringResource(R.string.repair_hint), style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = {
                Column(horizontalAlignment = androidx.compose.ui.Alignment.End) {
                    if (e.blocked && e.pkg != null) {
                        TextButton(onClick = {
                            app.settings.appAllow = app.settings.appAllow + "${e.pkg}|${e.domain}"
                            selected = null
                        }) { Text(stringResource(R.string.allow_for_app, appLabel ?: e.pkg)) }
                    }
                    if (e.blocked) {
                        TextButton(onClick = {
                            app.settings.userAllow = app.settings.userAllow + e.domain
                            app.engine.applySettings()
                            selected = null
                        }) { Text(stringResource(R.string.allow_everywhere)) }
                    } else {
                        TextButton(onClick = {
                            app.settings.userBlock = app.settings.userBlock + e.domain
                            app.engine.applySettings()
                            selected = null
                        }) { Text(stringResource(R.string.block_everywhere)) }
                    }
                    TextButton(onClick = {
                        copy(context, e.domain)
                        selected = null
                    }) { Text(stringResource(R.string.copy)) }
                }
            },
            dismissButton = { TextButton(onClick = { selected = null }) { Text(stringResource(R.string.close)) } },
        )
    }
}

@Composable
private fun reason(e: LookupEvent): String = when {
    e.appException -> stringResource(R.string.reason_app_exception)
    e.cloakedBy != null -> stringResource(R.string.reason_cname, e.cloakedBy)
    e.verdict == Verdict.BLOCKED_CORE -> stringResource(R.string.reason_core)
    e.verdict == Verdict.BLOCKED_USER -> stringResource(R.string.reason_user)
    e.verdict == Verdict.BLOCKED -> stringResource(R.string.reason_list)
    e.verdict == Verdict.ALLOWED -> stringResource(R.string.reason_allowed)
    else -> stringResource(R.string.reason_pass)
}

private fun copy(context: Context, text: String) {
    context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("domain", text))
}
