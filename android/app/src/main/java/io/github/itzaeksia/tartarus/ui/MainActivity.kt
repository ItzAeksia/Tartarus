package io.github.itzaeksia.tartarus.ui

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Face
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.core.content.ContextCompat
import io.github.itzaeksia.tartarus.R
import io.github.itzaeksia.tartarus.TartarusApp
import io.github.itzaeksia.tartarus.vpn.TartarusVpnService

class MainActivity : ComponentActivity() {
    /** Set when opened from the "another VPN took over" notification. */
    private val resume = mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        resume.value = intent?.getBooleanExtra(EXTRA_RESUME, false) == true
        setContent { TartarusTheme { MainScreen(application as TartarusApp, resume) } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getBooleanExtra(EXTRA_RESUME, false)) resume.value = true
    }

    companion object {
        const val EXTRA_RESUME = "resume"
    }
}

private data class Tab(val label: Int, val icon: ImageVector)

private val TABS = listOf(
    Tab(R.string.tab_protect, Icons.Filled.Lock),
    Tab(R.string.tab_activity, Icons.Filled.Notifications),
    Tab(R.string.tab_apps, Icons.Filled.Face),
    Tab(R.string.tab_settings, Icons.Filled.Settings),
)

@Composable
private fun MainScreen(app: TartarusApp, resume: MutableState<Boolean>) {
    val context = LocalContext.current
    var tab by rememberSaveable { mutableIntStateOf(0) }

    val notifPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    val vpnPermission = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            app.settings.enabled = true
            TartarusVpnService.start(context)
        }
    }
    val startProtection = {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        val prepare = VpnService.prepare(context)
        if (prepare != null) {
            vpnPermission.launch(prepare)
        } else {
            app.settings.enabled = true
            TartarusVpnService.start(context)
        }
    }

    LaunchedEffect(resume.value) {
        if (resume.value) {
            resume.value = false
            startProtection()
        }
    }

    Scaffold(
        bottomBar = {
            NavigationBar {
                TABS.forEachIndexed { i, t ->
                    NavigationBarItem(
                        selected = tab == i,
                        onClick = { tab = i },
                        icon = { Icon(t.icon, contentDescription = null) },
                        label = { Text(stringResource(t.label)) },
                    )
                }
            }
        },
    ) { padding ->
        val mod = Modifier.padding(padding)
        when (tab) {
            0 -> ProtectScreen(app, mod, onStart = startProtection)
            1 -> ActivityScreen(app, mod)
            2 -> AppsScreen(app, mod)
            else -> SettingsScreen(app, mod)
        }
    }
}

private val Ember = Color(0xFFE0533D)

@Composable
fun TartarusTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val context = LocalContext.current
    val scheme = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        dark -> darkColorScheme(primary = Ember)
        else -> lightColorScheme(primary = Ember)
    }
    MaterialTheme(colorScheme = scheme, content = content)
}
