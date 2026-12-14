package io.github.itzaeksia.tartarus.ui

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.itzaeksia.tartarus.BuildConfig
import io.github.itzaeksia.tartarus.R
import io.github.itzaeksia.tartarus.TartarusApp
import io.github.itzaeksia.tartarus.data.UPSTREAMS
import io.github.itzaeksia.tartarus.update.FilterUpdateWorker
import io.github.itzaeksia.tartarus.vpn.TartarusVpnService

private val INTERVALS = listOf(1, 3, 6, 12, 24, 48)

@Composable
fun SettingsScreen(app: TartarusApp, modifier: Modifier) {
    val context = LocalContext.current
    val v by app.settings.version.collectAsState()
    val s = app.settings

    Column(
        modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Section(stringResource(R.string.upstream_dns))
        Text(stringResource(R.string.upstream_hint), style = MaterialTheme.typography.bodySmall)
        val current = v.let { s.upstreamId }
        (UPSTREAMS.map { it.id to it.label } + ("custom" to stringResource(R.string.custom))).forEach { (id, label) ->
            Row(
                Modifier.fillMaxWidth().selectable(current == id) {
                    s.upstreamId = id
                    TartarusVpnService.reload(context)
                },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(selected = current == id, onClick = null)
                Text(label, Modifier.padding(start = 8.dp))
            }
        }
        if (current == "custom") {
            var custom by remember { mutableStateOf(s.customUpstream) }
            OutlinedTextField(
                value = custom,
                onValueChange = { custom = it },
                label = { Text(stringResource(R.string.custom_hint)) },
                modifier = Modifier.fillMaxWidth(),
            )
            Button(onClick = { s.customUpstream = custom; TartarusVpnService.reload(context) }) {
                Text(stringResource(R.string.save))
            }
        }

        HorizontalDivider()
        Section(stringResource(R.string.filter_updates))
        val hours = v.let { s.updateHours }
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            INTERVALS.forEach { h ->
                val chosen = h == hours
                val onClick = {
                    s.updateHours = h
                    FilterUpdateWorker.schedule(context, h)
                }
                if (chosen) Button(onClick = onClick) { Text("${h}h") } else OutlinedButton(onClick = onClick) { Text("${h}h") }
            }
        }
        OutlinedButton(onClick = { FilterUpdateWorker.runNow(context) }) { Text(stringResource(R.string.update_now)) }

        HorizontalDivider()
        ToggleRow(stringResource(R.string.auto_start), v.let { s.autoStart }) { s.autoStart = it }

        HorizontalDivider()
        Section(stringResource(R.string.my_rules))
        Text(stringResource(R.string.my_rules_hint), style = MaterialTheme.typography.bodySmall)
        RulesEditor(stringResource(R.string.my_allowlist), v.let { s.userAllow }) {
            s.userAllow = it
            app.engine.applySettings()
        }
        RulesEditor(stringResource(R.string.my_blocklist), v.let { s.userBlock }) {
            s.userBlock = it
            app.engine.applySettings()
        }
        val appRules = v.let { s.appAllow }
        if (appRules.isNotEmpty()) {
            Text(stringResource(R.string.app_exceptions), style = MaterialTheme.typography.titleSmall)
            appRules.sorted().forEach { rule ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(rule.replace("|", " → "), Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                    OutlinedButton(onClick = { s.appAllow = s.appAllow - rule }) { Text(stringResource(R.string.remove)) }
                }
            }
        }

        HorizontalDivider()
        Section(stringResource(R.string.about))
        Text(stringResource(R.string.about_text, BuildConfig.VERSION_NAME), style = MaterialTheme.typography.bodySmall)
        OutlinedButton(onClick = {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/ItzAeksia/Tartarus")))
        }) { Text(stringResource(R.string.source_code)) }
        OutlinedButton(onClick = { app.stats.reset() }) { Text(stringResource(R.string.reset_stats)) }
    }
}

@Composable
private fun Section(title: String) {
    Text(title, style = MaterialTheme.typography.titleMedium)
}

@Composable
private fun ToggleRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

@Composable
private fun RulesEditor(label: String, rules: Set<String>, onSave: (Set<String>) -> Unit) {
    var text by remember(rules) { mutableStateOf(rules.sorted().joinToString("\n")) }
    OutlinedTextField(
        value = text,
        onValueChange = { text = it },
        label = { Text(label) },
        modifier = Modifier.fillMaxWidth().heightIn(min = 100.dp),
    )
    OutlinedButton(onClick = {
        onSave(text.lines().map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet())
    }) { Text(stringResource(R.string.save)) }
}
