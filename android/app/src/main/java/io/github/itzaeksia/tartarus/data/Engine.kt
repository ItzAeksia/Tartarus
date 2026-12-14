package io.github.itzaeksia.tartarus.data

import android.content.Context
import android.util.Log
import io.github.itzaeksia.tartarus.core.Native
import io.github.itzaeksia.tartarus.core.Verdict
import java.io.File

/**
 * Owns the native engine. The bundle shipped inside the APK is trusted (the
 * APK is signed); a downloaded bundle in [downloadedFile] must pass signature
 * verification before it's used.
 */
class Engine(private val context: Context, private val settings: Settings) {
    @Volatile
    private var handle: Long = 0

    val downloadedFile: File get() = File(context.filesDir, "tartarus.bundle")

    @Synchronized
    fun handle(): Long {
        if (handle == 0L) {
            handle = load()
            applySettings()
        }
        return handle
    }

    private fun load(): Long {
        val file = downloadedFile
        if (file.exists()) {
            val h = Native.loadBundle(file.readBytes(), true)
            if (h != 0L) return h
            Log.w(TAG, "Downloaded bundle failed verification; using the built-in one")
            file.delete()
            settings.bundleSha = ""
        }
        val builtIn = try {
            context.assets.open(ASSET).use { it.readBytes() }
        } catch (e: java.io.IOException) {
            // Local builds without scripts/fetch-lists.sh: run with no lists
            // until the first update arrives.
            Log.w(TAG, "No built-in bundle in the APK", e)
            EMPTY_BUNDLE
        }
        return Native.loadBundle(builtIn, false)
    }

    /** Pushes preset and user rules into the engine. */
    fun applySettings() {
        val h = handle
        if (h == 0L) return
        Native.setStrict(h, settings.strict)
        Native.setUserRules(h, settings.userAllow.joinToString("\n"), settings.userBlock.joinToString("\n"))
    }

    /** Swaps in a newly downloaded, signed bundle. */
    @Synchronized
    fun replace(signed: ByteArray): Boolean {
        val h = handle()
        return h != 0L && Native.replaceBundle(h, signed, true)
    }

    fun check(domain: String): Verdict = Verdict.of(Native.check(handle(), domain))

    /** created, balanced, strict, allow, never-allow */
    fun info(): LongArray = Native.bundleInfo(handle())

    companion object {
        private const val TAG = "TartarusEngine"
        const val ASSET = "tartarus.bundle"

        /** "TRTB", format 1, created 0, no sets. */
        private val EMPTY_BUNDLE = byteArrayOf(
            0x54, 0x52, 0x54, 0x42, 1, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
        )
    }
}
