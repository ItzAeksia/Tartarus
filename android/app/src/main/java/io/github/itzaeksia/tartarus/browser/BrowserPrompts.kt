package io.github.itzaeksia.tartarus.browser

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import org.mozilla.geckoview.GeckoSession.PromptDelegate

/** Shows whatever the page is waiting on: alerts, forms, file pickers, permissions. */
@Composable
fun PromptDialogs(activity: BrowserActivity, p: PendingPrompt) {
    fun done() {
        if (Browser.prompt === p) Browser.prompt = null
    }
    val host = p.tab.host
    when (p) {
        is PendingPrompt.Alert -> AlertDialog(
            onDismissRequest = { p.result.complete(p.prompt.dismiss()); done() },
            title = { Text(p.prompt.title ?: host) },
            text = { Text(p.prompt.message ?: "") },
            confirmButton = { TextButton(onClick = { p.result.complete(p.prompt.dismiss()); done() }) { Text("OK") } },
        )

        is PendingPrompt.Confirm -> AlertDialog(
            onDismissRequest = { p.result.complete(p.prompt.dismiss()); done() },
            title = { Text(p.prompt.title ?: host) },
            text = { Text(p.prompt.message ?: "") },
            confirmButton = {
                TextButton(onClick = {
                    p.result.complete(p.prompt.confirm(PromptDelegate.ButtonPrompt.Type.POSITIVE))
                    done()
                }) { Text("OK") }
            },
            dismissButton = {
                TextButton(onClick = {
                    p.result.complete(p.prompt.confirm(PromptDelegate.ButtonPrompt.Type.NEGATIVE))
                    done()
                }) { Text("Cancel") }
            },
        )

        is PendingPrompt.Text -> {
            var value by remember(p) { mutableStateOf(p.prompt.defaultValue ?: "") }
            AlertDialog(
                onDismissRequest = { p.result.complete(p.prompt.dismiss()); done() },
                title = { Text(p.prompt.title ?: host) },
                text = {
                    Column {
                        p.prompt.message?.let { Text(it, Modifier.padding(bottom = 8.dp)) }
                        OutlinedTextField(value = value, onValueChange = { value = it }, singleLine = true)
                    }
                },
                confirmButton = { TextButton(onClick = { p.result.complete(p.prompt.confirm(value)); done() }) { Text("OK") } },
                dismissButton = { TextButton(onClick = { p.result.complete(p.prompt.dismiss()); done() }) { Text("Cancel") } },
            )
        }

        is PendingPrompt.Auth -> {
            val opts = p.prompt.authOptions
            val passwordOnly = opts.flags and PromptDelegate.AuthPrompt.AuthOptions.Flags.ONLY_PASSWORD != 0
            var user by remember(p) { mutableStateOf(opts.username ?: "") }
            var pass by remember(p) { mutableStateOf(opts.password ?: "") }
            AlertDialog(
                onDismissRequest = { p.result.complete(p.prompt.dismiss()); done() },
                title = { Text(p.prompt.title ?: "Sign in to $host") },
                text = {
                    Column {
                        p.prompt.message?.let { Text(it, Modifier.padding(bottom = 8.dp)) }
                        if (!passwordOnly) {
                            OutlinedTextField(value = user, onValueChange = { user = it }, label = { Text("Username") }, singleLine = true)
                        }
                        OutlinedTextField(
                            value = pass, onValueChange = { pass = it }, label = { Text("Password") }, singleLine = true,
                            visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        )
                    }
                },
                confirmButton = {
                    TextButton(onClick = {
                        p.result.complete(if (passwordOnly) p.prompt.confirm(pass) else p.prompt.confirm(user, pass))
                        done()
                    }) { Text("Sign in") }
                },
                dismissButton = { TextButton(onClick = { p.result.complete(p.prompt.dismiss()); done() }) { Text("Cancel") } },
            )
        }

        is PendingPrompt.Choice -> ChoiceDialog(p) { done() }

        is PendingPrompt.File -> {
            val multiple = p.prompt.type == PromptDelegate.FilePrompt.Type.MULTIPLE
            val single = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
                p.result.complete(if (uri != null) p.prompt.confirm(activity, uri) else p.prompt.dismiss())
                done()
            }
            val many = rememberLauncherForActivityResult(ActivityResultContracts.GetMultipleContents()) { uris: List<Uri> ->
                p.result.complete(if (uris.isNotEmpty()) p.prompt.confirm(activity, uris.toTypedArray()) else p.prompt.dismiss())
                done()
            }
            LaunchedEffect(p) {
                val mime = p.prompt.mimeTypes?.singleOrNull()?.takeIf { it.contains('/') } ?: "*/*"
                if (multiple) many.launch(mime) else single.launch(mime)
            }
        }

        is PendingPrompt.Color -> {
            var value by remember(p) { mutableStateOf(p.prompt.defaultValue ?: "#000000") }
            AlertDialog(
                onDismissRequest = { p.result.complete(p.prompt.dismiss()); done() },
                title = { Text("Pick a colour") },
                text = { OutlinedTextField(value = value, onValueChange = { value = it }, label = { Text("Hex, e.g. #ff8800") }, singleLine = true) },
                confirmButton = { TextButton(onClick = { p.result.complete(p.prompt.confirm(value)); done() }) { Text("OK") } },
                dismissButton = { TextButton(onClick = { p.result.complete(p.prompt.dismiss()); done() }) { Text("Cancel") } },
            )
        }

        is PendingPrompt.DateTime -> {
            var value by remember(p) { mutableStateOf(p.prompt.defaultValue ?: "") }
            AlertDialog(
                onDismissRequest = { p.result.complete(p.prompt.dismiss()); done() },
                title = { Text(p.prompt.title ?: "Enter a date or time") },
                text = {
                    OutlinedTextField(value = value, onValueChange = { value = it },
                        label = { Text("e.g. 2026-12-31 or 14:30") }, singleLine = true)
                },
                confirmButton = { TextButton(onClick = { p.result.complete(p.prompt.confirm(value)); done() }) { Text("OK") } },
                dismissButton = { TextButton(onClick = { p.result.complete(p.prompt.dismiss()); done() }) { Text("Cancel") } },
            )
        }

        is PendingPrompt.Permission -> AlertDialog(
            onDismissRequest = { p.onResult(false); done() },
            title = { Text(p.host) },
            text = { Text("Allow ${p.host} to ${p.what}?") },
            confirmButton = { TextButton(onClick = { p.onResult(true); done() }) { Text("Allow") } },
            dismissButton = { TextButton(onClick = { p.onResult(false); done() }) { Text("Block") } },
        )

        is PendingPrompt.AndroidPermission -> {
            val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
                if (result.values.all { it }) p.callback.grant() else p.callback.reject()
                done()
            }
            LaunchedEffect(p) { launcher.launch(p.permissions) }
        }
    }
}

@Composable
private fun ChoiceDialog(p: PendingPrompt.Choice, done: () -> Unit) {
    val prompt = p.prompt
    val multiple = prompt.type == PromptDelegate.ChoicePrompt.Type.MULTIPLE
    // Flatten option groups into one list; group headers aren't selectable.
    val flat = remember(p) {
        val out = ArrayList<Pair<PromptDelegate.ChoicePrompt.Choice, Boolean>>()
        fun add(cs: Array<PromptDelegate.ChoicePrompt.Choice>) {
            for (c in cs) {
                if (c.separator) continue
                val group = c.items
                if (group != null) {
                    out += c to true
                    add(group)
                } else {
                    out += c to false
                }
            }
        }
        add(prompt.choices)
        out
    }
    val chosen = remember(p) { mutableStateListOf<String>().apply { addAll(flat.filter { it.first.selected }.map { it.first.id }) } }
    AlertDialog(
        onDismissRequest = { p.result.complete(prompt.dismiss()); done() },
        title = if (prompt.title != null) {
            { Text(prompt.title ?: "") }
        } else {
            null
        },
        text = {
            LazyColumn(Modifier.heightIn(max = 420.dp)) {
                items(flat) { (c, header) ->
                    if (header) {
                        Text(c.label, style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(top = 8.dp))
                    } else {
                        Row(
                            Modifier.fillMaxWidth().clickable(enabled = !c.disabled) {
                                if (multiple) {
                                    if (c.id in chosen) chosen.remove(c.id) else chosen.add(c.id)
                                } else {
                                    p.result.complete(prompt.confirm(c))
                                    done()
                                }
                            },
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (multiple) {
                                Checkbox(checked = c.id in chosen, onCheckedChange = null)
                            } else {
                                RadioButton(selected = c.selected, onClick = null)
                            }
                            Text(c.label, Modifier.padding(start = 8.dp, top = 10.dp, bottom = 10.dp))
                        }
                    }
                }
            }
        },
        confirmButton = {
            if (multiple) {
                TextButton(onClick = {
                    p.result.complete(prompt.confirm(chosen.toTypedArray()))
                    done()
                }) { Text("OK") }
            }
        },
        dismissButton = { TextButton(onClick = { p.result.complete(prompt.dismiss()); done() }) { Text("Cancel") } },
    )
}
