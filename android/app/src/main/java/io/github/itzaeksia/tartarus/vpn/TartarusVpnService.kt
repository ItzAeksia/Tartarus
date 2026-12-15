package io.github.itzaeksia.tartarus.vpn

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.os.Build
import android.system.OsConstants
import android.util.Log
import io.github.itzaeksia.tartarus.R
import io.github.itzaeksia.tartarus.TartarusApp
import io.github.itzaeksia.tartarus.core.Native
import io.github.itzaeksia.tartarus.core.TunnelCallbacks
import io.github.itzaeksia.tartarus.core.Verdict
import io.github.itzaeksia.tartarus.core.WgInfo
import io.github.itzaeksia.tartarus.data.LookupEvent
import io.github.itzaeksia.tartarus.ui.MainActivity
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * The local VPN. Packets are handled by the Rust tunnel (core/tartarus-tunnel)
 * in one of three modes:
 *
 * - DNS only (default): only our virtual DNS server is routed in, so lookups
 *   are filtered and all other traffic goes straight to the network.
 * - Firewall: when any app is blocked from Wi-Fi or mobile data, all traffic
 *   is routed in so those apps can be cut off. Android 10+.
 * - WireGuard: everything is filtered, then sent through the user's own VPN.
 */
class TartarusVpnService : VpnService() {
    private val app get() = application as TartarusApp
    private val worker = Executors.newSingleThreadExecutor()

    @Volatile private var tunnel = 0L
    @Volatile private var mode = MODE_DNS
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private val networks = ConcurrentHashMap<Network, NetworkCapabilities>()
    private val uidPackages = ConcurrentHashMap<Int, String>()
    @Volatile private var lastNotified = 0L

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                app.settings.enabled = false
                worker.execute { shutdown() }
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_FIREWALL -> {
                worker.execute { firewallChanged() }
                return START_STICKY
            }
        }
        // ACTION_START, ACTION_RELOAD, or a restart by the system / always-on VPN.
        startForegroundCompat()
        worker.execute {
            shutdown()
            start()
        }
        return START_STICKY
    }

    override fun onRevoke() {
        // Another VPN took over, or the user revoked permission.
        app.settings.enabled = false
        worker.execute { shutdown() }
        notifyPaused()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        worker.execute { shutdown() }
        worker.shutdown()
        super.onDestroy()
    }

    // ------------------------------------------------------------ tunnel setup

    private fun start() {
        val settings = app.settings
        val engine = app.engine.handle()
        var wgConf = ""
        var wgEndpoint = ""
        var wg: WgInfo? = null
        mode = when {
            settings.wgEnabled && settings.wgConfig.isNotBlank() -> MODE_WG
            settings.firewall.isNotEmpty() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> MODE_FIREWALL
            else -> MODE_DNS
        }
        if (mode == MODE_WG) {
            wg = WgInfo.parse(settings.wgConfig)
            val endpoint = wg.takeIf { it.ok }?.let { resolve(it.host, it.port) }
            if (endpoint == null) {
                Log.w(TAG, "WireGuard config unusable (${wg.error ?: "endpoint not found"}); filtering without it")
                notifyError(getString(R.string.wg_failed, wg.error ?: getString(R.string.wg_endpoint_unreachable)))
                mode = if (settings.firewall.isNotEmpty() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) MODE_FIREWALL else MODE_DNS
                wg = null
            } else {
                wgConf = settings.wgConfig
                wgEndpoint = endpoint
            }
        }

        val pfd = try {
            buildTunnel(wg)
        } catch (e: Exception) {
            Log.e(TAG, "Couldn't establish the VPN", e)
            null
        }
        if (pfd == null) {
            _running.value = false
            stopSelf()
            return
        }
        val upstreams = settings.upstreamServers.joinToString(",")
        val handle = Native.tunnelStart(engine, pfd.detachFd(), mode, upstreams, wgConf, wgEndpoint, callbacks)
        if (handle == 0L) {
            Log.e(TAG, "Tunnel failed to start")
            _running.value = false
            stopSelf()
            return
        }
        tunnel = handle
        _running.value = true
        _mode.value = mode
        pushFirewall()
        watchNetwork()
    }

    private fun resolve(host: String, port: Int): String? = try {
        val ip = InetAddress.getAllByName(host).let { all -> all.firstOrNull { it !is Inet6Address } ?: all.first() }
        if (ip is Inet6Address) "[${ip.hostAddress?.substringBefore('%')}]:$port" else "${ip.hostAddress}:$port"
    } catch (e: Exception) {
        null
    }

    private fun buildTunnel(wg: WgInfo?): android.os.ParcelFileDescriptor? {
        val b = Builder()
            .setSession(getString(R.string.app_name))
            .setConfigureIntent(
                PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE),
            )
        if (wg != null) {
            var hasV6 = false
            for ((ip, len) in wg.addresses) {
                b.addAddress(ip, len)
                if (ip.contains(':')) hasV6 = true
            }
            // A private IPv6 address lets IPv6 traffic enter the tunnel even if
            // the provider has none, so it can't leak around the VPN.
            if (!hasV6) b.addAddress(TUN_V6, 64)
            for ((ip, len) in wg.routes) b.addRoute(ip, len)
            b.setMtu(if (wg.mtu > 0) wg.mtu else WG_MTU)
        } else {
            b.addAddress(TUN_V4, 24).addAddress(TUN_V6, 64).setMtu(1500)
            if (mode == MODE_FIREWALL) {
                b.addRoute("0.0.0.0", 0).addRoute("::", 0)
            }
        }
        b.addDnsServer(DNS_V4).addRoute(DNS_V4, 32)
        b.addDnsServer(DNS_V6).addRoute(DNS_V6, 128)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) b.setMetered(false)
        for (pkg in app.settings.excludedApps) {
            try {
                b.addDisallowedApplication(pkg)
            } catch (_: PackageManager.NameNotFoundException) {
            }
        }
        return b.establish()
    }

    private fun shutdown() {
        networkCallback?.let {
            try {
                getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(it)
            } catch (_: Exception) {
            }
        }
        networkCallback = null
        networks.clear()
        val h = tunnel
        tunnel = 0L
        if (h != 0L) Native.tunnelStop(h)
        _running.value = false
        app.stats.save()
    }

    // ------------------------------------------------------------ firewall

    private fun firewallChanged() {
        val wantsFirewall = app.settings.firewall.isNotEmpty() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
        val needsRestart = mode != MODE_WG && wantsFirewall != (mode == MODE_FIREWALL)
        if (needsRestart && tunnel != 0L) {
            shutdown()
            start()
        } else {
            pushFirewall()
        }
    }

    private fun pushFirewall() {
        val h = tunnel
        if (h == 0L) return
        val rules = app.settings.firewall.mapNotNull { (pkg, flags) ->
            try {
                packageManager.getApplicationInfo(pkg, 0).uid to flags
            } catch (_: PackageManager.NameNotFoundException) {
                null
            }
        }
        Native.tunnelSetFirewall(h, rules.map { it.first }.toIntArray(), rules.map { it.second }.toIntArray())
    }

    /** Tracks the real network: Wi-Fi vs mobile data for the firewall, and login pages. */
    private fun watchNetwork() {
        val cm = getSystemService(ConnectivityManager::class.java)
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                networks[network] = caps
                pushNetwork()
            }

            override fun onLost(network: Network) {
                networks.remove(network)
                pushNetwork()
            }
        }
        // A plain request excludes VPNs, so this sees the real networks only.
        val request = NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build()
        try {
            cm.registerNetworkCallback(request, cb)
            networkCallback = cb
        } catch (e: Exception) {
            Log.w(TAG, "network callback failed", e)
        }
    }

    private fun pushNetwork() {
        val h = tunnel
        if (h == 0L) return
        val all = networks.values
        // Android prefers Wi-Fi whenever it's connected.
        val net = when {
            all.any { it.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) } -> 1
            all.any { it.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) } -> 2
            else -> 0
        }
        Native.tunnelSetNetwork(h, net)
        Native.tunnelSetCaptive(h, all.any { it.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL) })
    }

    // ------------------------------------------------------------ callbacks from Rust

    private fun packageOf(uid: Int): String? {
        if (uid < 0) return null
        uidPackages[uid]?.let { return it }
        val pkg = packageManager.getPackagesForUid(uid)?.firstOrNull() ?: return null
        uidPackages[uid] = pkg
        return pkg
    }

    private val callbacks = object : TunnelCallbacks {
        override fun protect(fd: Int): Boolean = this@TartarusVpnService.protect(fd)

        override fun ownerUid(tcp: Boolean, srcIp: ByteArray, srcPort: Int, dstIp: ByteArray, dstPort: Int): Int {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return -1
            return try {
                getSystemService(ConnectivityManager::class.java).getConnectionOwnerUid(
                    if (tcp) OsConstants.IPPROTO_TCP else OsConstants.IPPROTO_UDP,
                    InetSocketAddress(InetAddress.getByAddress(srcIp), srcPort),
                    InetSocketAddress(InetAddress.getByAddress(dstIp), dstPort),
                )
            } catch (_: Exception) {
                -1
            }
        }

        override fun allowBlocked(uid: Int, domain: String): Boolean {
            if (uid < 0) return false
            val pkgs = packageManager.getPackagesForUid(uid) ?: return false
            return pkgs.any { app.settings.isAllowedForApp(it, domain) }
        }

        override fun onLookup(name: String, verdict: Int, uid: Int, cloakedBy: String?, appException: Boolean) {
            val e = LookupEvent(System.currentTimeMillis(), name, Verdict.of(verdict), packageOf(uid), cloakedBy, appException)
            app.stats.record(e)
            val now = System.currentTimeMillis()
            if (e.blocked && now - lastNotified > 15_000) {
                lastNotified = now
                getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification())
            }
        }
    }

    // ------------------------------------------------------------ notifications

    private fun notification(): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(
            this, 1, Intent(this, TartarusVpnService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE,
        )
        val text = getString(R.string.notif_text, app.stats.todayBlocked) +
            if (mode == MODE_WG) " · " + getString(R.string.notif_via_vpn) else ""
        return Notification.Builder(this, TartarusApp.CHANNEL_STATUS)
            .setSmallIcon(R.drawable.ic_shield)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(Notification.Action.Builder(null, getString(R.string.stop), stop).build())
            .build()
    }

    /** Tells the user another VPN took over, with a one-tap way back. */
    private fun notifyPaused() {
        val resume = PendingIntent.getActivity(
            this, 2,
            Intent(this, MainActivity::class.java).putExtra(MainActivity.EXTRA_RESUME, true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val n = Notification.Builder(this, TartarusApp.CHANNEL_STATUS)
            .setSmallIcon(R.drawable.ic_shield)
            .setContentTitle(getString(R.string.paused_title))
            .setContentText(getString(R.string.paused_text))
            .setStyle(Notification.BigTextStyle().bigText(getString(R.string.paused_text)))
            .setContentIntent(resume)
            .setAutoCancel(true)
            .addAction(Notification.Action.Builder(null, getString(R.string.resume), resume).build())
            .build()
        getSystemService(NotificationManager::class.java).notify(PAUSED_ID, n)
    }

    private fun notifyError(text: String) {
        val n = Notification.Builder(this, TartarusApp.CHANNEL_STATUS)
            .setSmallIcon(R.drawable.ic_shield)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .build()
        getSystemService(NotificationManager::class.java).notify(ERROR_ID, n)
    }

    private fun startForegroundCompat() {
        getSystemService(NotificationManager::class.java).cancel(PAUSED_ID)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification())
        }
    }

    companion object {
        private const val TAG = "TartarusVpn"
        const val ACTION_START = "io.github.itzaeksia.tartarus.START"
        const val ACTION_STOP = "io.github.itzaeksia.tartarus.STOP"
        const val ACTION_RELOAD = "io.github.itzaeksia.tartarus.RELOAD"
        const val ACTION_FIREWALL = "io.github.itzaeksia.tartarus.FIREWALL"
        private const val NOTIFICATION_ID = 1
        private const val PAUSED_ID = 2
        private const val ERROR_ID = 3
        private const val WG_MTU = 1280

        const val MODE_DNS = 0
        const val MODE_FIREWALL = 1
        const val MODE_WG = 2

        const val TUN_V4 = "10.111.222.1"
        const val DNS_V4 = "10.111.222.53"
        const val TUN_V6 = "fd00:7a7a:7a7a::1"
        const val DNS_V6 = "fd00:7a7a:7a7a::53"

        private val _running = MutableStateFlow(false)
        val runningState: StateFlow<Boolean> = _running

        private val _mode = MutableStateFlow(MODE_DNS)
        val modeState: StateFlow<Int> = _mode

        fun start(context: Context) {
            context.startForegroundService(Intent(context, TartarusVpnService::class.java).setAction(ACTION_START))
        }

        fun stop(context: Context) {
            context.startService(Intent(context, TartarusVpnService::class.java).setAction(ACTION_STOP))
        }

        /** Re-creates the tunnel, e.g. after excluded apps or the upstream change. */
        fun reload(context: Context) {
            if (_running.value) {
                context.startService(Intent(context, TartarusVpnService::class.java).setAction(ACTION_RELOAD))
            }
        }

        /** Applies firewall changes, switching mode if needed. */
        fun firewallChanged(context: Context) {
            if (_running.value) {
                context.startService(Intent(context, TartarusVpnService::class.java).setAction(ACTION_FIREWALL))
            }
        }
    }
}
