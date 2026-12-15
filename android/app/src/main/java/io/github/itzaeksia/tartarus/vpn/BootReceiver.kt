package io.github.itzaeksia.tartarus.vpn

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.VpnService
import io.github.itzaeksia.tartarus.TartarusApp

/** Restarts protection after a reboot or an app update, if it was on. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val settings = (context.applicationContext as TartarusApp).settings
        if (!settings.enabled || !settings.autoStart) return
        // prepare() returns null when VPN permission is already granted.
        if (VpnService.prepare(context) == null) TartarusVpnService.start(context)
    }
}
