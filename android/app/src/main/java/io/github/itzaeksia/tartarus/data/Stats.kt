package io.github.itzaeksia.tartarus.data

import android.content.Context
import io.github.itzaeksia.tartarus.core.Verdict
import java.time.LocalDate
import java.util.ArrayDeque
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** One DNS lookup seen by the VPN. */
data class LookupEvent(
    val time: Long,
    val domain: String,
    val verdict: Verdict,
    /** Package that made the lookup, when Android can tell us (Android 10+). */
    val pkg: String?,
    /** Set when the lookup was blocked because its CNAME pointed at a blocked domain. */
    val cloakedBy: String? = null,
    /** Set when a blocked lookup was let through by a per-app exception. */
    val appException: Boolean = false,
) {
    val blocked: Boolean get() = (verdict.blocked || cloakedBy != null) && !appException
}

/** Blocked counts and a short log of recent lookups. Stored on the device only. */
class Stats(context: Context) {
    private val prefs = context.getSharedPreferences("stats", Context.MODE_PRIVATE)
    private val recent = ArrayDeque<LookupEvent>()
    private val perApp = HashMap<String, Int>()
    private var unsaved = 0

    private val _version = MutableStateFlow(0L)
    /** Changes whenever the stats change, for the UI. */
    val version: StateFlow<Long> = _version

    var totalQueries: Long = prefs.getLong("queries", 0); private set
    var totalBlocked: Long = prefs.getLong("blocked", 0); private set
    var todayBlocked: Long = prefs.getLong("today_blocked", 0); private set
    private var today: String = prefs.getString("today", "") ?: ""

    init {
        prefs.getString("per_app", "")?.split('\n')?.forEach { line ->
            val i = line.lastIndexOf('=')
            if (i > 0) line.substring(i + 1).toIntOrNull()?.let { perApp[line.substring(0, i)] = it }
        }
    }

    @Synchronized
    fun record(e: LookupEvent) {
        val date = LocalDate.now().toString()
        if (date != today) {
            today = date
            todayBlocked = 0
        }
        totalQueries++
        if (e.blocked) {
            totalBlocked++
            todayBlocked++
            e.pkg?.let { perApp[it] = (perApp[it] ?: 0) + 1 }
        }
        recent.addFirst(e)
        while (recent.size > MAX_RECENT) recent.removeLast()
        if (++unsaved >= 50) save()
        _version.value = _version.value + 1
    }

    @Synchronized
    fun recent(): List<LookupEvent> = recent.toList()

    @Synchronized
    fun perApp(): Map<String, Int> = HashMap(perApp)

    @Synchronized
    fun save() {
        unsaved = 0
        prefs.edit()
            .putLong("queries", totalQueries)
            .putLong("blocked", totalBlocked)
            .putLong("today_blocked", todayBlocked)
            .putString("today", today)
            .putString("per_app", perApp.entries.joinToString("\n") { "${it.key}=${it.value}" })
            .apply()
    }

    @Synchronized
    fun reset() {
        recent.clear()
        perApp.clear()
        totalQueries = 0
        totalBlocked = 0
        todayBlocked = 0
        save()
        _version.value = _version.value + 1
    }

    companion object {
        const val MAX_RECENT = 500
    }
}
