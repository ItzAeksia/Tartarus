package io.github.itzaeksia.tartarus.browser

import org.mozilla.geckoview.AllowOrDeny
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoSession.PermissionDelegate
import org.mozilla.geckoview.GeckoSession.PromptDelegate
import org.mozilla.geckoview.GeckoSession.PromptDelegate.PromptResponse

/** Something a page is waiting on the user for. Shown by BrowserScreen. */
sealed class PendingPrompt(val tab: Tab) {
    class Alert(tab: Tab, val prompt: PromptDelegate.AlertPrompt, val result: GeckoResult<PromptResponse>) : PendingPrompt(tab)
    class Confirm(tab: Tab, val prompt: PromptDelegate.ButtonPrompt, val result: GeckoResult<PromptResponse>) : PendingPrompt(tab)
    class Text(tab: Tab, val prompt: PromptDelegate.TextPrompt, val result: GeckoResult<PromptResponse>) : PendingPrompt(tab)
    class Auth(tab: Tab, val prompt: PromptDelegate.AuthPrompt, val result: GeckoResult<PromptResponse>) : PendingPrompt(tab)
    class Choice(tab: Tab, val prompt: PromptDelegate.ChoicePrompt, val result: GeckoResult<PromptResponse>) : PendingPrompt(tab)
    class File(tab: Tab, val prompt: PromptDelegate.FilePrompt, val result: GeckoResult<PromptResponse>) : PendingPrompt(tab)
    class Color(tab: Tab, val prompt: PromptDelegate.ColorPrompt, val result: GeckoResult<PromptResponse>) : PendingPrompt(tab)
    class DateTime(tab: Tab, val prompt: PromptDelegate.DateTimePrompt, val result: GeckoResult<PromptResponse>) : PendingPrompt(tab)

    /** A site asking for location, notifications, protected media, camera or mic. */
    class Permission(
        tab: Tab,
        val host: String,
        val what: String,
        val onResult: (Boolean) -> Unit,
    ) : PendingPrompt(tab)

    /** Android needs to grant the app a permission first (camera, mic, location). */
    class AndroidPermission(tab: Tab, val permissions: Array<String>, val callback: PermissionDelegate.Callback) : PendingPrompt(tab)
}

private fun ask(make: (GeckoResult<PromptResponse>) -> PendingPrompt): GeckoResult<PromptResponse> {
    val r = GeckoResult<PromptResponse>()
    Browser.prompt = make(r)
    return r
}

class Prompts(private val tab: Tab) : PromptDelegate {
    override fun onAlertPrompt(session: GeckoSession, prompt: PromptDelegate.AlertPrompt): GeckoResult<PromptResponse> =
        ask { PendingPrompt.Alert(tab, prompt, it) }

    override fun onButtonPrompt(session: GeckoSession, prompt: PromptDelegate.ButtonPrompt): GeckoResult<PromptResponse> =
        ask { PendingPrompt.Confirm(tab, prompt, it) }

    override fun onTextPrompt(session: GeckoSession, prompt: PromptDelegate.TextPrompt): GeckoResult<PromptResponse> =
        ask { PendingPrompt.Text(tab, prompt, it) }

    override fun onAuthPrompt(session: GeckoSession, prompt: PromptDelegate.AuthPrompt): GeckoResult<PromptResponse> =
        ask { PendingPrompt.Auth(tab, prompt, it) }

    override fun onChoicePrompt(session: GeckoSession, prompt: PromptDelegate.ChoicePrompt): GeckoResult<PromptResponse> =
        ask { PendingPrompt.Choice(tab, prompt, it) }

    override fun onFilePrompt(session: GeckoSession, prompt: PromptDelegate.FilePrompt): GeckoResult<PromptResponse> =
        ask { PendingPrompt.File(tab, prompt, it) }

    override fun onColorPrompt(session: GeckoSession, prompt: PromptDelegate.ColorPrompt): GeckoResult<PromptResponse> =
        ask { PendingPrompt.Color(tab, prompt, it) }

    override fun onDateTimePrompt(session: GeckoSession, prompt: PromptDelegate.DateTimePrompt): GeckoResult<PromptResponse> =
        ask { PendingPrompt.DateTime(tab, prompt, it) }

    // Pop-ups opened by a click are allowed; others are blocked by the engine.
    override fun onPopupPrompt(session: GeckoSession, prompt: PromptDelegate.PopupPrompt): GeckoResult<PromptResponse> =
        GeckoResult.fromValue(prompt.confirm(AllowOrDeny.DENY))

    override fun onBeforeUnloadPrompt(session: GeckoSession, prompt: PromptDelegate.BeforeUnloadPrompt): GeckoResult<PromptResponse> =
        GeckoResult.fromValue(prompt.confirm(AllowOrDeny.ALLOW))

    override fun onRepostConfirmPrompt(session: GeckoSession, prompt: PromptDelegate.RepostConfirmPrompt): GeckoResult<PromptResponse> =
        GeckoResult.fromValue(prompt.confirm(AllowOrDeny.ALLOW))
}

class Permissions(private val tab: Tab) : PermissionDelegate {
    override fun onAndroidPermissionsRequest(
        session: GeckoSession,
        permissions: Array<out String>?,
        callback: PermissionDelegate.Callback,
    ) {
        if (permissions.isNullOrEmpty()) {
            callback.grant()
            return
        }
        Browser.prompt = PendingPrompt.AndroidPermission(tab, permissions.map { it }.toTypedArray(), callback)
    }

    override fun onContentPermissionRequest(
        session: GeckoSession,
        perm: PermissionDelegate.ContentPermission,
    ): GeckoResult<Int> {
        val allow = PermissionDelegate.ContentPermission.VALUE_ALLOW
        val deny = PermissionDelegate.ContentPermission.VALUE_DENY
        val what = when (perm.permission) {
            PermissionDelegate.PERMISSION_GEOLOCATION -> "know your location"
            PermissionDelegate.PERMISSION_DESKTOP_NOTIFICATION -> "send you notifications"
            PermissionDelegate.PERMISSION_MEDIA_KEY_SYSTEM_ACCESS -> "play protected (DRM) media"
            PermissionDelegate.PERMISSION_PERSISTENT_STORAGE,
            PermissionDelegate.PERMISSION_AUTOPLAY_INAUDIBLE,
            PermissionDelegate.PERMISSION_AUTOPLAY_AUDIBLE,
            PermissionDelegate.PERMISSION_STORAGE_ACCESS,
            -> return GeckoResult.fromValue(allow)
            else -> return GeckoResult.fromValue(deny)
        }
        val result = GeckoResult<Int>()
        val host = android.net.Uri.parse(perm.uri).host ?: perm.uri
        Browser.prompt = PendingPrompt.Permission(tab, host, what) { ok -> result.complete(if (ok) allow else deny) }
        return result
    }

    override fun onMediaPermissionRequest(
        session: GeckoSession,
        uri: String,
        video: Array<out PermissionDelegate.MediaSource>?,
        audio: Array<out PermissionDelegate.MediaSource>?,
        callback: PermissionDelegate.MediaCallback,
    ) {
        val what = when {
            video != null && audio != null -> "use your camera and microphone"
            video != null -> "use your camera"
            else -> "use your microphone"
        }
        val host = android.net.Uri.parse(uri).host ?: uri
        Browser.prompt = PendingPrompt.Permission(tab, host, what) { ok ->
            if (ok) callback.grant(video?.firstOrNull(), audio?.firstOrNull()) else callback.reject()
        }
    }
}
