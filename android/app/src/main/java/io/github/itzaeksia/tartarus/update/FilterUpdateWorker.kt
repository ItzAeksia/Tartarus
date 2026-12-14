package io.github.itzaeksia.tartarus.update

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import io.github.itzaeksia.tartarus.TartarusApp
import io.github.itzaeksia.tartarus.core.Native
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Fetches the signed filter bundle from GitHub Releases. Checks the small
 * .sha256 file first, so an unchanged bundle costs a few bytes, not 8 MB.
 * The bundle is only used if its signature verifies.
 */
class FilterUpdateWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val app = applicationContext as TartarusApp
        val settings = app.settings
        settings.lastUpdateCheck = System.currentTimeMillis()
        try {
            val remoteSha = fetch(SHA_URL).toString(Charsets.UTF_8).trim().take(64)
            if (remoteSha.length != 64) throw IllegalStateException("bad checksum file")
            if (remoteSha == settings.bundleSha && app.engine.downloadedFile.exists()) {
                settings.lastUpdateResult = "up to date"
                return@withContext Result.success()
            }
            val data = fetch(BUNDLE_URL)
            if (sha256(data) != remoteSha) throw IllegalStateException("checksum mismatch")
            if (!Native.verifyBundle(data)) throw IllegalStateException("signature check failed")
            val tmp = File(app.filesDir, "tartarus.bundle.tmp")
            tmp.writeBytes(data)
            tmp.renameTo(app.engine.downloadedFile)
            app.engine.replace(data)
            app.engine.applySettings()
            settings.bundleSha = remoteSha
            settings.lastUpdateResult = "updated"
            Result.success()
        } catch (e: Exception) {
            settings.lastUpdateResult = "failed: ${e.message}"
            Result.retry()
        }
    }

    private fun fetch(url: String): ByteArray {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 15_000
        conn.readTimeout = 60_000
        conn.instanceFollowRedirects = true
        conn.setRequestProperty("User-Agent", "Tartarus")
        try {
            if (conn.responseCode != 200) throw IllegalStateException("HTTP ${conn.responseCode}")
            return conn.inputStream.use { it.readBytes() }
        } finally {
            conn.disconnect()
        }
    }

    private fun sha256(data: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }

    companion object {
        private const val BASE = "https://github.com/ItzAeksia/Tartarus/releases/download/filters"
        const val BUNDLE_URL = "$BASE/tartarus.bundle"
        const val SHA_URL = "$BASE/tartarus.bundle.sha256"
        private const val PERIODIC = "filter-update"
        private const val NOW = "filter-update-now"

        private val constraints = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

        fun schedule(context: Context, hours: Int) {
            val req = PeriodicWorkRequestBuilder<FilterUpdateWorker>(hours.coerceIn(1, 48).toLong(), TimeUnit.HOURS)
                .setConstraints(constraints)
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(PERIODIC, ExistingPeriodicWorkPolicy.UPDATE, req)
        }

        fun runNow(context: Context) {
            val req = OneTimeWorkRequestBuilder<FilterUpdateWorker>().setConstraints(constraints).build()
            WorkManager.getInstance(context).enqueueUniqueWork(NOW, ExistingWorkPolicy.REPLACE, req)
        }
    }
}
