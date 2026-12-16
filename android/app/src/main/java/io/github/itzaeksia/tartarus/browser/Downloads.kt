package io.github.itzaeksia.tartarus.browser

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import android.webkit.URLUtil
import androidx.core.content.FileProvider
import io.github.itzaeksia.tartarus.R
import java.io.File
import java.io.InputStream
import java.util.concurrent.Executors
import org.mozilla.geckoview.GeckoWebExecutor
import org.mozilla.geckoview.WebRequest
import org.mozilla.geckoview.WebResponse

/** Saves downloads to the phone's Downloads folder. */
object Downloads {
    private const val CHANNEL = "downloads"
    private val io = Executors.newFixedThreadPool(2)
    private val main = Handler(Looper.getMainLooper())

    private fun channel(context: Context) {
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Downloads", NotificationManager.IMPORTANCE_LOW),
        )
    }

    /** Downloads a link the user long-pressed. */
    fun fetch(context: Context, url: String, private: Boolean) {
        val req = WebRequest.Builder(url).build()
        val flags = if (private) GeckoWebExecutor.FETCH_FLAGS_PRIVATE else GeckoWebExecutor.FETCH_FLAGS_NONE
        GeckoWebExecutor(Gecko.runtime).fetch(req, flags).accept(
            { resp -> if (resp != null) save(context, resp) },
            { main.post { Browser.toast = "Download failed" } },
        )
    }

    fun save(context: Context, response: WebResponse) {
        val body = response.body ?: run {
            Browser.toast = "Nothing to download"
            return
        }
        val disposition = response.headers["Content-Disposition"] ?: response.headers["content-disposition"]
        val mime = (response.headers["Content-Type"] ?: response.headers["content-type"])?.substringBefore(';')?.trim()
        var name = URLUtil.guessFileName(response.uri, disposition, mime)
        if (!name.contains('.') && mime != null) {
            MimeTypeMap.getSingleton().getExtensionFromMimeType(mime)?.let { name += ".$it" }
        }
        val type = mime ?: MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "")) ?: "application/octet-stream"
        Browser.toast = "Downloading $name"
        val id = Browser.db.addDownload(name, type)
        io.execute { write(context.applicationContext, id, name, type, body) }
    }

    private fun write(context: Context, id: Long, name: String, mime: String, body: InputStream) {
        channel(context)
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.notify(id.toInt(), note(context, "Downloading $name", null, ongoing = true))
        var uri: Uri? = null
        var size = 0L
        val ok = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, name)
                    put(MediaStore.Downloads.MIME_TYPE, mime)
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val resolver = context.contentResolver
                uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: throw IllegalStateException("no uri")
                resolver.openOutputStream(uri)!!.use { out -> size = body.use { it.copyTo(out) } }
                resolver.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
            } else {
                val dir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir
                val file = File(dir, name)
                file.outputStream().use { out -> size = body.use { it.copyTo(out) } }
                uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
            }
            true
        } catch (e: Exception) {
            false
        }
        Browser.db.finishDownload(id, uri?.toString() ?: "", size, ok)
        val open = uri?.let { openIntent(context, it, mime) }
        nm.notify(id.toInt(), note(context, if (ok) "Downloaded $name" else "Download failed: $name", open, ongoing = false))
        main.post { Browser.toast = if (ok) "Downloaded $name" else "Download failed" }
    }

    fun openIntent(context: Context, uri: Uri, mime: String): PendingIntent {
        val intent = Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        return PendingIntent.getActivity(context, uri.hashCode(), intent, PendingIntent.FLAG_IMMUTABLE)
    }

    fun open(context: Context, item: DownloadItem) {
        if (item.uri.isEmpty()) return
        val intent = Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse(item.uri), item.mime)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            context.startActivity(Intent.createChooser(intent, item.name).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Exception) {
            Browser.toast = "No app can open this file"
        }
    }

    private fun note(context: Context, text: String, open: PendingIntent?, ongoing: Boolean): Notification =
        Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_download)
            .setContentTitle(text)
            .setOngoing(ongoing)
            .setAutoCancel(!ongoing)
            .apply { if (open != null) setContentIntent(open) }
            .apply { if (ongoing) setProgress(0, 0, true) }
            .build()
}
