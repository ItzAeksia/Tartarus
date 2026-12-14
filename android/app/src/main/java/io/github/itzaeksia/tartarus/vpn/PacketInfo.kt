package io.github.itzaeksia.tartarus.vpn

import java.net.InetAddress
import java.net.InetSocketAddress

/** Reads the UDP endpoints out of a raw IPv4/IPv6 packet. */
object PacketInfo {
    /** Returns (local = source, remote = destination), or null. */
    fun endpoints(p: ByteArray): Pair<InetSocketAddress, InetSocketAddress>? {
        if (p.isEmpty()) return null
        return when ((p[0].toInt() and 0xF0) shr 4) {
            4 -> {
                val ihl = (p[0].toInt() and 0x0F) * 4
                if (p.size < ihl + 8) return null
                val src = InetAddress.getByAddress(p.copyOfRange(12, 16))
                val dst = InetAddress.getByAddress(p.copyOfRange(16, 20))
                InetSocketAddress(src, port(p, ihl)) to InetSocketAddress(dst, port(p, ihl + 2))
            }
            6 -> {
                if (p.size < 48) return null
                val src = InetAddress.getByAddress(p.copyOfRange(8, 24))
                val dst = InetAddress.getByAddress(p.copyOfRange(24, 40))
                InetSocketAddress(src, port(p, 40)) to InetSocketAddress(dst, port(p, 42))
            }
            else -> null
        }
    }

    private fun port(p: ByteArray, i: Int) = ((p[i].toInt() and 0xFF) shl 8) or (p[i + 1].toInt() and 0xFF)
}
