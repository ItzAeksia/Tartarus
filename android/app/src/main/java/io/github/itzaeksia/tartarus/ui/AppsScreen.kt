package io.github.itzaeksia.tartarus.ui

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.itzaeksia.tartarus.R
import io.github.itzaeksia.tartarus.TartarusApp
import io.github.itzaeksia.tartarus.vpn.TartarusVpnService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private data class AppEntry(val pkg: String, val label: String, val system: Boolean)

@Composable
fun AppsScreen(app: TartarusApp, modifier: Modifier) {
    val context = LocalContext.current
    val settingsVersion by app.settings.version.collectAsState()
    val tick = rememberStatsTick(app)
    var query by remember { mutableStateOf("") }

    val apps by produceState(emptyList<AppEntry>()) {
        value = withContext(Dispatchers.IO) {
            val pm = context.packageManager
            val launchable = pm.queryIntentActivities(
                Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0,
            ).map { it.activityInfo.packageName }.toSet()
            pm.getInstalledApplications(PackageManager.GET_META_DATA)
                .filter { it.packageName != context.packageName }
                .filter { it.packageName in launchable }
                .map { AppEntry(it.packageName, pm.getApplicationLabel(it).toString(), it.flags and ApplicationInfo.FLAG_SYSTEM != 0) }
                .sortedBy { it.label.lowercase() }
        }
    }
    val excluded = remember(settingsVersion) { app.settings.excludedApps }
    val counts = remember(tick) { app.stats.perApp() }
    val shown = remember(apps, query, counts) {
        apps.filter { query.isBlank() || it.label.contains(query, true) || it.pkg.contains(query, true) }
            .sortedByDescending { counts[it.pkg] ?: 0 }
    }

    Column(modifier.fillMaxSize()) {
        Text(
            stringResource(R.string.apps_intro),
            Modifier.padding(16.dp),
            style = MaterialTheme.typography.bodySmall,
        )
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            label = { Text(stringResource(R.string.search_apps)) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
        )
        LazyColumn(Modifier.fillMaxSize()) {
            items(shown, key = { it.pkg }) { a ->
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(a.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            stringResource(R.string.app_blocked_count, counts[a.pkg] ?: 0) +
                                if (a.pkg in excluded) " · " + stringResource(R.string.not_protected) else "",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    Switch(
                        checked = a.pkg !in excluded,
                        onCheckedChange = { protect ->
                            app.settings.excludedApps = if (protect) excluded - a.pkg else excluded + a.pkg
                            TartarusVpnService.reload(context)
                        },
                    )
                }
                HorizontalDivider()
            }
        }
    }
}
