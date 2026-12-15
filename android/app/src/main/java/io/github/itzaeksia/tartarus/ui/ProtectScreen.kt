package io.github.itzaeksia.tartarus.ui

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings as AndroidSettings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.itzaeksia.tartarus.R
import io.github.itzaeksia.tartarus.TartarusApp
import io.github.itzaeksia.tartarus.browser.BrowserActivity
import io.github.itzaeksia.tartarus.vpn.TartarusVpnService
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.delay

/** Re-reads every second while visible, so busy stats don't recompose per packet. */
@Composable
fun rememberStatsTick(app: TartarusApp): Long {
    val tick by produceState(0L) {
        while (true) {
            value = app.stats.version.value
            delay(1000)
        }
    }
    return tick
}

@Composable
fun ProtectScreen(app: TartarusApp, modifier: Modifier, onStart: () -> Unit) {
    val context = LocalContext.current
    val running by TartarusVpnService.runningState.collectAsState()
    val settingsVersion by app.settings.version.collectAsState()
    val tick = rememberStatsTick(app)
    val stats = app.stats

    Column(
        modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(20.dp)) {
                Text(
                    stringResource(if (running) R.string.status_on else R.string.status_off),
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                )
                Spacer(Modifier.height(4.dp))
                Text(stringResource(if (running) R.string.status_on_detail else R.string.status_off_detail))
                if (running) {
                    val mode by TartarusVpnService.modeState.collectAsState()
                    Text(
                        stringResource(
                            when (mode) {
                                TartarusVpnService.MODE_WG -> R.string.mode_wg
                                TartarusVpnService.MODE_FIREWALL -> R.string.mode_firewall
                                else -> R.string.mode_dns
                            },
                        ),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                Spacer(Modifier.height(16.dp))
                if (running) {
                    OutlinedButton(onClick = { TartarusVpnService.stop(context) }) { Text(stringResource(R.string.turn_off)) }
                } else {
                    Button(onClick = onStart) { Text(stringResource(R.string.turn_on)) }
                }
            }
        }

        Text(stringResource(R.string.strength), style = MaterialTheme.typography.titleMedium)
        val strict = settingsVersion.let { app.settings.strict }
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            SegmentedButton(
                selected = !strict,
                onClick = { app.settings.strict = false; app.engine.applySettings() },
                shape = SegmentedButtonDefaults.itemShape(0, 2),
            ) { Text(stringResource(R.string.preset_balanced)) }
            SegmentedButton(
                selected = strict,
                onClick = { app.settings.strict = true; app.engine.applySettings() },
                shape = SegmentedButtonDefaults.itemShape(1, 2),
            ) { Text(stringResource(R.string.preset_strict)) }
        }
        Text(
            stringResource(if (strict) R.string.preset_strict_detail else R.string.preset_balanced_detail),
            style = MaterialTheme.typography.bodySmall,
        )

        tick.let {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                StatCard(stringResource(R.string.blocked_today), stats.todayBlocked.toString(), Modifier.weight(1f))
                StatCard(stringResource(R.string.blocked_total), stats.totalBlocked.toString(), Modifier.weight(1f))
            }
            val pct = if (stats.totalQueries > 0) stats.totalBlocked * 100 / stats.totalQueries else 0
            Text(stringResource(R.string.queries_summary, stats.totalQueries, pct), style = MaterialTheme.typography.bodySmall)
        }

        Warnings(context, running)

        FilledTonalButton(
            onClick = { context.startActivity(Intent(context, BrowserActivity::class.java)) },
            modifier = Modifier.fillMaxWidth(),
        ) { Text(stringResource(R.string.open_browser)) }
        Text(stringResource(R.string.browser_hint), style = MaterialTheme.typography.bodySmall)

        val info = settingsVersion.let { app.engine.info() }
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp)) {
                Text(stringResource(R.string.filters), style = MaterialTheme.typography.titleMedium)
                val date = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(info[0] * 1000))
                Text(stringResource(R.string.filters_detail, date, info[1], info[2]), style = MaterialTheme.typography.bodySmall)
                val last = app.settings.lastUpdateResult
                if (last.isNotEmpty()) Text(stringResource(R.string.last_update, last), style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
private fun StatCard(label: String, value: String, modifier: Modifier) {
    Card(modifier) {
        Column(Modifier.padding(16.dp)) {
            Text(value, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
            Text(label, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun Warnings(context: Context, running: Boolean) {
    val pm = context.getSystemService(PowerManager::class.java)
    if (!pm.isIgnoringBatteryOptimizations(context.packageName)) {
        WarningCard(
            stringResource(R.string.warn_battery),
            stringResource(R.string.fix),
        ) {
            context.startActivity(
                Intent(AndroidSettings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${context.packageName}")),
            )
        }
    }
    if (running && privateDnsStrict(context)) {
        WarningCard(stringResource(R.string.warn_private_dns), stringResource(R.string.open_settings)) {
            context.startActivity(Intent(AndroidSettings.ACTION_WIRELESS_SETTINGS))
        }
    }
}

/** Private DNS set to a hostname makes Android skip our DNS entirely. */
@Suppress("DEPRECATION")
private fun privateDnsStrict(context: Context): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return false
    val cm = context.getSystemService(ConnectivityManager::class.java)
    return cm.allNetworks.any { n -> cm.getLinkProperties(n)?.privateDnsServerName != null }
}

@Composable
private fun WarningCard(text: String, action: String, onClick: () -> Unit) {
    Card(
        Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
    ) {
        Column(Modifier.padding(16.dp)) {
            Text(text, color = MaterialTheme.colorScheme.onErrorContainer)
            Spacer(Modifier.height(8.dp))
            OutlinedButton(onClick = onClick) { Text(action) }
        }
    }
}
