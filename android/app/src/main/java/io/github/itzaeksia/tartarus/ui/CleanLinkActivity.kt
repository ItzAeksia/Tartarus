package io.github.itzaeksia.tartarus.ui

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import io.github.itzaeksia.tartarus.R
import io.github.itzaeksia.tartarus.core.Native

/**
 * Share target: "Clean link" strips tracking parameters and unwraps redirect
 * links, then copies the clean link to the clipboard.
 */
class CleanLinkActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val text = intent?.takeIf { it.action == Intent.ACTION_SEND }?.getStringExtra(Intent.EXTRA_TEXT)
        if (text.isNullOrBlank()) {
            finish()
            return
        }
        val cleaned = URL_REGEX.replace(text) { Native.cleanUrl(it.value) }
        getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("link", cleaned))
        val msg = if (cleaned == text) R.string.link_already_clean else R.string.link_cleaned
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        finish()
    }

    private companion object {
        val URL_REGEX = Regex("""https?://[^\s<>"]+""")
    }
}
