package io.github.itzaeksia.tartarus.data

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** An upstream resolver that answers the lookups we don't block. */
data class Upstream(val id: String, val label: String, val servers: List<String>)

val UPSTREAMS = listOf(
    Upstream("quad9", "Quad9 (non-profit, no logging)", listOf("9.9.9.9", "149.112.112.112")),
    Upstream("cloudflare", "Cloudflare", listOf("1.1.1.1", "1.0.0.1")),
    Upstream("mullvad", "Mullvad (no logging)", listOf("194.242.2.2", "193.19.108.2")),
    Upstream("google", "Google", listOf("8.8.8.8", "8.8.4.4")),
)

const val FW_WIFI = 1
const val FW_MOBILE = 2

/** Every user setting, stored on the device only. */
class Settings(context: Context) {
    private val prefs: SharedPreferences = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    /** Bumped on every change so Compose screens can recompose. */
    private val _version = MutableStateFlow(0)
    val version: StateFlow<Int> = _version

    private fun edit(block: SharedPreferences.Editor.() -> Unit) {
        prefs.edit().apply(block).apply()
        _version.value++
    }

    /** Whether the user wants protection on (used for auto-start). */
    var enabled: Boolean
        get() = prefs.getBoolean("enabled", false)
        set(v) = edit { putBoolean("enabled", v) }

    var strict: Boolean
        get() = prefs.getBoolean("strict", false)
        set(v) = edit { putBoolean("strict", v) }

    var upstreamId: String
        get() = prefs.getString("upstream", "quad9") ?: "quad9"
        set(v) = edit { putString("upstream", v) }

    /** Custom resolver IPs, comma-separated. Used when [upstreamId] is "custom". */
    var customUpstream: String
        get() = prefs.getString("custom_upstream", "") ?: ""
        set(v) = edit { putString("custom_upstream", v) }

    val upstreamServers: List<String>
        get() = if (upstreamId == "custom") {
            customUpstream.split(',', ' ', '\n').map { it.trim() }.filter { it.isNotEmpty() }.ifEmpty { UPSTREAMS[0].servers }
        } else {
            (UPSTREAMS.firstOrNull { it.id == upstreamId } ?: UPSTREAMS[0]).servers
        }

    var updateHours: Int
        get() = prefs.getInt("update_hours", 6)
        set(v) = edit { putInt("update_hours", v) }

    var autoStart: Boolean
        get() = prefs.getBoolean("auto_start", true)
        set(v) = edit { putBoolean("auto_start", v) }

    /** Apps that bypass the VPN entirely. */
    var excludedApps: Set<String>
        get() = prefs.getStringSet("excluded_apps", emptySet())!!.toSet()
        set(v) = edit { putStringSet("excluded_apps", v) }

    /** The user's own allowlist (domains). Beats every filter list. */
    var userAllow: Set<String>
        get() = prefs.getStringSet("user_allow", emptySet())!!.toSet()
        set(v) = edit { putStringSet("user_allow", v) }

    /** The user's own blocklist (domains). */
    var userBlock: Set<String>
        get() = prefs.getStringSet("user_block", emptySet())!!.toSet()
        set(v) = edit { putStringSet("user_block", v) }

    /** Per-app exceptions, stored as "package|domain". */
    var appAllow: Set<String>
        get() = prefs.getStringSet("app_allow", emptySet())!!.toSet()
        set(v) = edit { putStringSet("app_allow", v) }

    fun isAllowedForApp(pkg: String, domain: String): Boolean {
        val rules = appAllow
        if (rules.isEmpty()) return false
        var d = domain
        while (true) {
            if ("$pkg|$d" in rules) return true
            val dot = d.indexOf('.')
            if (dot < 0 || d.indexOf('.', dot + 1) < 0) return false
            d = d.substring(dot + 1)
        }
    }

    /**
     * Per-app firewall, stored as "package|flags" where flags is
     * [FW_WIFI] and/or [FW_MOBILE]: the networks the app is cut off from.
     */
    var firewall: Map<String, Int>
        get() = prefs.getStringSet("firewall", emptySet())!!.mapNotNull { e ->
            val i = e.lastIndexOf('|')
            if (i <= 0) null else e.substring(0, i) to (e.substring(i + 1).toIntOrNull() ?: 0)
        }.filter { it.second != 0 }.toMap()
        set(v) = edit { putStringSet("firewall", v.filterValues { it != 0 }.map { "${it.key}|${it.value}" }.toSet()) }

    fun setFirewall(pkg: String, flags: Int) {
        firewall = firewall.toMutableMap().apply { if (flags == 0) remove(pkg) else put(pkg, flags) }
    }

    /** WireGuard config text for routing through the user's own VPN. */
    var wgConfig: String
        get() = prefs.getString("wg_config", "") ?: ""
        set(v) = edit { putString("wg_config", v) }

    var wgEnabled: Boolean
        get() = prefs.getBoolean("wg_enabled", false)
        set(v) = edit { putBoolean("wg_enabled", v) }

    var bundleSha: String
        get() = prefs.getString("bundle_sha", "") ?: ""
        set(v) = edit { putString("bundle_sha", v) }

    var lastUpdateCheck: Long
        get() = prefs.getLong("last_update_check", 0)
        set(v) = edit { putLong("last_update_check", v) }

    var lastUpdateResult: String
        get() = prefs.getString("last_update_result", "") ?: ""
        set(v) = edit { putString("last_update_result", v) }
}
