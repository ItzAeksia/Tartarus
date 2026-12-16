package io.github.itzaeksia.tartarus.browser

import android.app.PictureInPictureParams
import android.app.SearchManager
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.util.Rational
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.mutableStateOf
import io.github.itzaeksia.tartarus.ui.TartarusTheme

/**
 * Tartarus Browser: Firefox's engine (GeckoView) with uBlock Origin built in,
 * per-site Shields, tabs and private tabs, bookmarks, history, downloads,
 * reader mode, dark mode for sites and background play.
 */
class BrowserActivity : ComponentActivity() {
    val pip = mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        Browser.init(this)
        if (savedInstanceState == null) handle(intent)
        setContent { TartarusTheme { BrowserScreen(this) } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
    }

    private fun handle(intent: Intent?) {
        val url = when (intent?.action) {
            Intent.ACTION_VIEW -> intent.dataString
            Intent.ACTION_WEB_SEARCH, Intent.ACTION_SEARCH -> intent.getStringExtra(SearchManager.QUERY)?.let { Browser.toUrl(it) }
            Intent.ACTION_SEND -> intent.getStringExtra(Intent.EXTRA_TEXT)?.let { Browser.toUrl(it) }
            else -> null
        } ?: return
        Browser.newTab(url, private = false, select = true)
    }

    override fun onStart() {
        super.onStart()
        Browser.selected?.session?.setActive(true)
    }

    override fun onStop() {
        super.onStop()
        val tab = Browser.selected
        // Keep the page running only if it's playing media in the background.
        if (tab != null && !(tab.mediaPlaying && Browser.prefs.backgroundPlay) && !isChangingConfigurations) {
            tab.session?.setActive(false)
        }
        Browser.save()
    }

    /** Pressing Home during full-screen video shrinks it into a floating window. */
    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        val tab = Browser.selected ?: return
        if (tab.fullscreen && tab.mediaPlaying) {
            try {
                enterPictureInPictureMode(PictureInPictureParams.Builder().setAspectRatio(Rational(16, 9)).build())
            } catch (_: Exception) {
            }
        }
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        pip.value = isInPictureInPictureMode
    }
}
