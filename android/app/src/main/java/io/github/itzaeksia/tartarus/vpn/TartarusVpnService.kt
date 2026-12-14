package io.github.itzaeksia.tartarus.vpn

import android.app.Notification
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
import android.os.ParcelFileDescriptor
import android.system.OsConstants
import android.util.Log
import io.github.itzaeksia.tartarus.R
import io.github.itzaeksia.tartarus.TartarusApp
import io.github.itzaeksia.tartarus.core.InboundResult
import io.github.itzaeksia.tartarus.core.Native
import io.github.itzaeksia.tartarus.core.OutboundResult
import io.github.itzaeksia.tartarus.core.Verdict
import io.github.itzaeksia.tartarus.data.LookupEvent
import io.github.itzaeksia.tartarus.ui.MainActivity
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * L1 DNS filtering through a local VPN.
 *
 * Only our virtual DNS server addresses are routed into the tun device, so
 * all other traffic goes straight to the network untouched. Each DNS query is
 * checked by the Rust core; blocked lookups get an instant null answer, and
 * the rest are forwarded to the upstream resolver through a protected socket.
 * Upstream answers are checked again for CNAME cloaking before they go back.
 */
class TartarusVpnService : VpnService() {
    private val app get() = application as TartarusApp

    @Volatile private var tun: ParcelFileDescriptor? = null
    @Volatile private var running = false
    @Volatile private var captivePortal = false
    private var reader: Thread? = null
    private var workers: ExecutorService? = null
    private var output: FileOutputStream? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var lastNotified = 0L

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                app.settings.enabled = false
                shutdown()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_RELOAD -> if (running) {
                restartTunnel()
                return START_STICKY
            }
        }
        // A null intent means the system restarted us (or always-on VPN started us).
        startForegroundCompat()
        if (!running) start()
        return START_STICKY
    }

    override fun onRevoke() {
        // Another VPN took over, or the user revoked permission.
        app.settings.enabled = false
        shutdown()
        stopSelf()
    }

    override fun onDestroy() {
        shutdown()
        super.onDestroy()
    }

    private fun start() {
        val pfd = try {
            buildTunnel()
        } catch (e: Exception) {
            Log.e(TAG, "Couldn't establish the VPN", e)
            null
        }
        if (pfd == null) {
            // prepare() wasn't granted, or another app holds always-on VPN.
            _running.value = false
            stopSelf()
            return
        }
        app.engine.handle() // load the bundle before the first packet
        tun = pfd
        output = FileOutputStream(pfd.fileDescriptor)
        workers = Executors.newFixedThreadPool(WORKERS)
        running = true
        _running.value = true
        watchNetwork()
        reader = Thread({ readLoop(pfd) }, "tartarus-tun").also { it.start() }
    }

    private fun restartTunnel() {
        shutdown()
        startForegroundCompat()
        start()
    }

    private fun buildTunnel(): ParcelFileDescriptor? {
        val b = Builder()
            .setSession(getString(R.string.app_name))
            .addAddress(TUN_V4, 24)
            .addDnsServer(DNS_V4)
            .addRoute(DNS_V4, 32)
            .addAddress(TUN_V6, 64)
            .addDnsServer(DNS_V6)
            .addRoute(DNS_V6, 128)
            .setBlocking(true)
            .setMtu(1500)
            .setConfigureIntent(
                PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE),
            )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) b.setMetered(false)
        for (pkg in app.settings.excludedApps) {
            try {
                b.addDisallowedApplication(pkg)
            } catch (_: PackageManager.NameNotFoundException) {
            }
        }
        return b.establish()
    }

    private fun readLoop(pfd: ParcelFileDescriptor) {
        val input = FileInputStream(pfd.fileDescriptor)
        val buf = ByteArray(32767)
        while (running) {
            val n = try {
                input.read(buf)
            } catch (e: IOException) {
                if (running) Log.w(TAG, "tun read failed", e)
                break
            }
            if (n <= 0) continue
            val packet = buf.copyOf(n)
            try {
                workers?.execute { handle(packet) }
            } catch (_: Exception) {
                break // executor shut down
            }
        }
    }

    private fun handle(packet: ByteArray) {
        val handle = app.engine.handle()
        val raw = Native.inbound(handle, packet, packet.size) ?: return
        val result = InboundResult.decode(raw) ?: return
        when (result) {
            is InboundResult.Blocked -> {
                if (captivePortal) {
                    forward(packet, result, filter = false, pkg = null)
                    return
                }
                val pkg = ownerOf(packet)
                if (pkg != null && app.settings.isAllowedForApp(pkg, result.name)) {
                    forward(packet, result, filter = false, pkg = pkg, appException = true, verdict = result.verdict)
                } else {
                    write(result.reply)
                    record(LookupEvent(System.currentTimeMillis(), result.name, result.verdict, pkg))
                }
            }
            is InboundResult.Forward -> forward(packet, result, filter = !captivePortal, pkg = null)
        }
    }

    private fun forward(
        packet: ByteArray,
        query: InboundResult,
        filter: Boolean,
        pkg: String?,
        appException: Boolean = false,
        verdict: Verdict = Verdict.PASS,
    ) {
        val answer = ByteArray(4096)
        for (server in app.settings.upstreamServers) {
            try {
                DatagramSocket().use { socket ->
                    protect(socket)
                    socket.soTimeout = UPSTREAM_TIMEOUT_MS
                    val addr = InetSocketAddress(InetAddress.getByName(server), 53)
                    socket.send(DatagramPacket(query.dns, query.dns.size, addr))
                    val reply = DatagramPacket(answer, answer.size)
                    socket.receive(reply)
                    val len = reply.length
                    if (filter) {
                        val raw = Native.outbound(app.engine.handle(), packet, answer, len) ?: return
                        val out = OutboundResult.decode(raw)
                        write(out.packet)
                        val owner = if (out.cloakedBy != null) ownerOf(packet) else pkg
                        record(LookupEvent(System.currentTimeMillis(), query.name, verdict, owner, out.cloakedBy))
                    } else {
                        Native.wrap(packet, answer, len)?.let { write(it) }
                        record(LookupEvent(System.currentTimeMillis(), query.name, verdict, pkg, appException = appException))
                    }
                }
                return
            } catch (e: IOException) {
                Log.d(TAG, "upstream $server failed for ${query.name}: ${e.message}")
            }
        }
    }

    /** Which app made this lookup (Android 10+). */
    private fun ownerOf(packet: ByteArray): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        val ends = PacketInfo.endpoints(packet) ?: return null
        return try {
            val cm = getSystemService(ConnectivityManager::class.java)
            val uid = cm.getConnectionOwnerUid(OsConstants.IPPROTO_UDP, ends.first, ends.second)
            if (uid < 0) null else packageManager.getPackagesForUid(uid)?.firstOrNull()
        } catch (_: Exception) {
            null
        }
    }

    private fun write(packet: ByteArray) {
        val out = output ?: return
        synchronized(out) {
            try {
                out.write(packet)
            } catch (e: IOException) {
                if (running) Log.w(TAG, "tun write failed", e)
            }
        }
    }

    private fun record(e: LookupEvent) {
        app.stats.record(e)
        val now = System.currentTimeMillis()
        if (e.blocked && now - lastNotified > 15_000) {
            lastNotified = now
            getSystemService(android.app.NotificationManager::class.java).notify(NOTIFICATION_ID, notification())
        }
    }

    /** Pauses filtering while the underlying network is behind a login page. */
    private fun watchNetwork() {
        val cm = getSystemService(ConnectivityManager::class.java)
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                captivePortal = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)
            }

            override fun onLost(network: Network) {
                captivePortal = false
            }
        }
        // The default request excludes VPNs, so this watches the real network.
        val request = NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build()
        try {
            cm.registerNetworkCallback(request, cb)
            networkCallback = cb
        } catch (e: Exception) {
            Log.w(TAG, "network callback failed", e)
        }
    }

    private fun shutdown() {
        running = false
        _running.value = false
        networkCallback?.let {
            try {
                getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(it)
            } catch (_: Exception) {
            }
        }
        networkCallback = null
        workers?.shutdownNow()
        workers?.awaitTermination(1, TimeUnit.SECONDS)
        workers = null
        try {
            tun?.close()
        } catch (_: IOException) {
        }
        tun = null
        output = null
        reader?.interrupt()
        reader = null
        app.stats.save()
    }

    private fun notification(): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(
            this, 1, Intent(this, TartarusVpnService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE,
        )
        val stats = app.stats
        return Notification.Builder(this, TartarusApp.CHANNEL_STATUS)
            .setSmallIcon(R.drawable.ic_shield)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(getString(R.string.notif_text, stats.todayBlocked))
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(Notification.Action.Builder(null, getString(R.string.stop), stop).build())
            .build()
    }

    private fun startForegroundCompat() {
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
        private const val NOTIFICATION_ID = 1
        private const val WORKERS = 8
        private const val UPSTREAM_TIMEOUT_MS = 4000

        const val TUN_V4 = "10.111.222.1"
        const val DNS_V4 = "10.111.222.53"
        const val TUN_V6 = "fd00:7a7a:7a7a::1"
        const val DNS_V6 = "fd00:7a7a:7a7a::53"

        private val _running = MutableStateFlow(false)
        val runningState: StateFlow<Boolean> = _running

        fun start(context: Context) {
            context.startForegroundService(Intent(context, TartarusVpnService::class.java).setAction(ACTION_START))
        }

        fun stop(context: Context) {
            context.startService(Intent(context, TartarusVpnService::class.java).setAction(ACTION_STOP))
        }

        /** Re-creates the tunnel, e.g. after the excluded-app list changes. */
        fun reload(context: Context) {
            if (_running.value) {
                context.startService(Intent(context, TartarusVpnService::class.java).setAction(ACTION_RELOAD))
            }
        }
    }
}
