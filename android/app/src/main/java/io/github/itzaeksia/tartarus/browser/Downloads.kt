package io.github.itzaeksia.tartarus.browser

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import android.webkit.URLUtil
import androidx.compose.runtime.mutableStateMapOf
import androidx.core.content.FileProvider
import io.github.itzaeksia.tartarus.R
import java.io.File
import java.io.InputStream
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import org.mozilla.geckoview.GeckoWebExecutor
import org.mozilla.geckoview.WebRequest
import org.mozilla.geckoview.WebResponse

/** Saves downloads to the phone's Downloads folder. */
object Downloads {
    private const val CHANNEL = "downloads"
    val io = Executors.newFixedThreadPool(3)
    private val main = Handler(Looper.getMainLooper())

    /** Progress (0..1) of running downloads, by download id. */
    val progress = mutableStateMapOf<Long, Float>()

    private fun channel(context: Context) {
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Downloads", NotificationManager.IMPORTANCE_LOW),
        )
    }

    /** Downloads a link the user long-pressed. */
    fun fetch(context: Context, url: String, private: Boolean, referer: String? = null) {
        val req = WebRequest.Builder(url).apply { if (referer != null) referrer(referer) }.build()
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
        val total = (response.headers["Content-Length"] ?: response.headers["content-length"])?.toLongOrNull() ?: -1L
        run(context, name, type) { id ->
            store(context, name, type, body) { done -> if (total > 0) report(context, id, name, done.toFloat() / total) }
        }
    }

    /** Saves a page or other stream the app produced itself (PDFs). */
    fun saveStream(context: Context, name: String, mime: String, body: InputStream) {
        run(context, name, mime) { store(context, name, mime, body, null) }
    }

    /**
     * Runs one download job in the background with a notification and a
     * foreground service, so it keeps going when the app is closed. The job
     * returns the saved file (or null on failure) and its size.
     */
    fun run(context: Context, name: String, mime: String, job: (id: Long) -> Pair<Uri?, Long>) {
        val app = context.applicationContext
        Browser.toast = "Downloading $name"
        val id = Browser.db.addDownload(name, mime)
        progress[id] = 0f
        DownloadService.started(app)
        channel(app)
        val nm = app.getSystemService(NotificationManager::class.java)
        nm.notify(id.toInt(), note(app, "Downloading $name", null, ongoing = true, progress = -1f))
        io.execute {
            val (uri, size) = try {
                job(id)
            } catch (e: Exception) {
                android.util.Log.w("TartarusDownloads", "Download failed: $name", e)
                null to 0L
            }
            val ok = uri != null
            Browser.db.finishDownload(id, uri?.toString() ?: "", size, ok)
            val open = uri?.let { openIntent(app, it, mime) }
            nm.notify(id.toInt(), note(app, if (ok) "Downloaded $name" else "Download failed: $name", open, ongoing = false, progress = null))
            main.post {
                progress.remove(id)
                Browser.toast = if (ok) "Downloaded $name" else "Download failed: $name"
            }
            DownloadService.finished(app)
        }
    }

    private val lastReport = HashMap<Long, Long>()

    /** Updates a running download's progress, at most a few times a second. */
    fun report(context: Context, id: Long, name: String, fraction: Float) {
        val now = System.currentTimeMillis()
        synchronized(lastReport) {
            if (now - (lastReport[id] ?: 0) < 400 && fraction < 1f) return
            lastReport[id] = now
        }
        val f = fraction.coerceIn(0f, 1f)
        main.post { if (progress.containsKey(id)) progress[id] = f }
        context.getSystemService(NotificationManager::class.java)
            .notify(id.toInt(), note(context, "Downloading $name", null, ongoing = true, progress = f))
    }

    /** Writes a stream to the Downloads folder. Returns its address and size. */
    fun store(context: Context, name: String, mime: String, body: InputStream, onBytes: ((Long) -> Unit)?): Pair<Uri?, Long> {
        var size = 0L
        val copy: (java.io.OutputStream) -> Unit = { out ->
            body.use { input ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    size += n
                    onBytes?.invoke(size)
                }
            }
        }
        val uri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.MIME_TYPE, mime)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val u = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return null to 0L
            try {
                resolver.openOutputStream(u)!!.use(copy)
                resolver.update(u, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
            } catch (e: Exception) {
                resolver.delete(u, null, null)
                throw e
            }
            u
        } else {
            val dir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir
            val file = File(dir, name)
            file.outputStream().use(copy)
            FileProvider.getUriForFile(context, "${context.packageName}.files", file)
        }
        return uri to size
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

    /** A file name that's safe on every phone. */
    fun safeName(title: String, ext: String): String {
        val base = title.replace(Regex("[^\\p{L}\\p{N} ._-]"), " ").replace(Regex("\\s+"), " ").trim().take(80)
        return (base.ifBlank { "video" }) + "." + ext
    }

    fun note(context: Context, text: String, open: PendingIntent?, ongoing: Boolean, progress: Float?): Notification =
        Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_download)
            .setContentTitle(text)
            .setOngoing(ongoing)
            .setAutoCancel(!ongoing)
            .setOnlyAlertOnce(true)
            .apply { if (open != null) setContentIntent(open) }
            .apply {
                when {
                    progress == null -> {}
                    progress < 0f -> setProgress(0, 0, true)
                    else -> setProgress(1000, (progress * 1000).toInt(), false)
                }
            }
            .build()
}

/** Keeps the app alive while downloads run, even with the browser closed. */
class DownloadService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val n = Notification.Builder(this, "downloads")
            .setSmallIcon(R.drawable.ic_download)
            .setContentTitle("Downloads running")
            .setOngoing(true)
            .build()
        // Android requires startForeground() before the service may stop.
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            } else {
                startForeground(ID, n)
            }
        } catch (_: Exception) {
            // Not allowed right now; downloads still run while the app is open.
        }
        if (running.get() <= 0) stopNow()
        return START_NOT_STICKY
    }

    private fun stopNow() {
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    companion object {
        private const val ID = 0x7a7a
        private val running = AtomicInteger(0)
        private var instance: DownloadService? = null
        private val main = Handler(Looper.getMainLooper())

        fun started(context: Context) {
            if (running.incrementAndGet() == 1) {
                try {
                    context.startForegroundService(Intent(context, DownloadService::class.java))
                } catch (_: Exception) {
                }
            }
        }

        fun finished(context: Context) {
            if (running.decrementAndGet() < 0) running.set(0)
            main.post { if (running.get() == 0) instance?.stopNow() }
        }
    }
}
