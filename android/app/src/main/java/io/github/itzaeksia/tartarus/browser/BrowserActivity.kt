package io.github.itzaeksia.tartarus.browser

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.view.KeyEvent
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import io.github.itzaeksia.tartarus.core.Native
import org.mozilla.geckoview.AllowOrDeny
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoRuntimeSettings
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoView

/** One Gecko engine per process; GeckoView doesn't allow a second. */
object Gecko {
    private const val TAG = "TartarusGecko"
    private const val UBO_ID = "uBlock0@raymondhill.net"
    private const val UBO_PATH = "resource://android/assets/extensions/ublock/"
    private var runtime: GeckoRuntime? = null

    fun runtime(context: Context): GeckoRuntime {
        runtime?.let { return it }
        val settings = GeckoRuntimeSettings.Builder()
            .consoleOutput(false)
            .build()
        val rt = GeckoRuntime.create(context.applicationContext, settings)
        // uBlock Origin (GPLv3), bundled for full web filtering until our own
        // extension replaces it in Phase 1.
        rt.webExtensionController.ensureBuiltIn(UBO_PATH, UBO_ID).accept(
            { ext -> Log.i(TAG, "uBlock Origin ready: ${ext?.metaData?.version}") },
            { e -> Log.e(TAG, "uBlock Origin failed to load", e) },
        )
        runtime = rt
        return rt
    }
}

/**
 * The built-in privacy browser: Firefox's engine with uBlock Origin built in,
 * so websites get full filtering on phones without root. Links are cleaned
 * of tracking parameters before they load.
 */
class BrowserActivity : ComponentActivity() {
    private lateinit var session: GeckoSession
    private lateinit var urlBar: EditText
    private lateinit var progress: ProgressBar
    private var canGoBack = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val density = resources.displayMetrics.density
        val pad = (8 * density).toInt()

        urlBar = EditText(this).apply {
            setSingleLine()
            hint = "Search or enter address"
            imeOptions = EditorInfo.IME_ACTION_GO
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI
            setSelectAllOnFocus(true)
            setOnEditorActionListener { _, actionId, event ->
                val go = actionId == EditorInfo.IME_ACTION_GO ||
                    (event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
                if (go) {
                    load(toUrl(text.toString()))
                    clearFocus()
                    getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(windowToken, 0)
                }
                go
            }
        }
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            visibility = android.view.View.GONE
        }
        val geckoView = GeckoView(this)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, 0, pad, 0)
            addView(urlBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(progress, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (3 * density).toInt()))
            addView(geckoView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.setPadding(pad, bars.top, pad, bars.bottom)
            insets
        }
        setContentView(root)

        session = GeckoSession()
        session.progressDelegate = object : GeckoSession.ProgressDelegate {
            override fun onPageStart(session: GeckoSession, url: String) {
                if (!urlBar.hasFocus()) urlBar.setText(url)
                progress.visibility = android.view.View.VISIBLE
            }

            override fun onProgressChange(session: GeckoSession, progress: Int) {
                this@BrowserActivity.progress.progress = progress
            }

            override fun onPageStop(session: GeckoSession, success: Boolean) {
                progress.visibility = android.view.View.GONE
            }
        }
        session.navigationDelegate = object : GeckoSession.NavigationDelegate {
            override fun onCanGoBack(session: GeckoSession, canGoBack: Boolean) {
                this@BrowserActivity.canGoBack = canGoBack
            }

            override fun onLoadRequest(
                session: GeckoSession,
                request: GeckoSession.NavigationDelegate.LoadRequest,
            ): GeckoResult<AllowOrDeny>? {
                // Strip tracking parameters and skip redirect wrappers.
                val clean = Native.cleanUrl(request.uri)
                if (clean != request.uri) {
                    session.loadUri(clean)
                    return GeckoResult.fromValue(AllowOrDeny.DENY)
                }
                return null
            }
        }
        session.open(Gecko.runtime(this))
        geckoView.setSession(session)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (canGoBack) session.goBack() else finish()
            }
        })

        val start = intent?.data?.toString() ?: savedInstanceState?.getString("url") ?: HOME
        load(start)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intent.data?.let { load(it.toString()) }
    }

    override fun onDestroy() {
        session.close()
        super.onDestroy()
    }

    private fun load(url: String) {
        session.loadUri(Native.cleanUrl(url))
    }

    private fun toUrl(input: String): String {
        val t = input.trim()
        return when {
            t.startsWith("http://") || t.startsWith("https://") || t.startsWith("about:") -> t
            !t.contains(' ') && t.contains('.') -> "https://$t"
            else -> SEARCH + Uri.encode(t)
        }
    }

    private companion object {
        const val HOME = "about:blank"
        const val SEARCH = "https://duckduckgo.com/?q="
    }
}
