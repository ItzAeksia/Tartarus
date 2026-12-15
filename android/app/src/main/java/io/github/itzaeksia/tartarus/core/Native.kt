package io.github.itzaeksia.tartarus.core

/** JNI bridge to the Rust core (core/tartarus-jni). */
object Native {
    init {
        System.loadLibrary("tartarus")
    }

    // Filter engine
    @JvmStatic external fun loadBundle(data: ByteArray, verify: Boolean): Long
    @JvmStatic external fun replaceBundle(handle: Long, data: ByteArray, verify: Boolean): Boolean
    @JvmStatic external fun verifyBundle(data: ByteArray): Boolean
    @JvmStatic external fun setStrict(handle: Long, strict: Boolean)
    @JvmStatic external fun setUserRules(handle: Long, allow: String, block: String)
    @JvmStatic external fun check(handle: Long, domain: String): Int
    @JvmStatic external fun bundleInfo(handle: Long): LongArray
    @JvmStatic external fun cleanUrl(url: String): String

    /** Parses a WireGuard config into key=value lines (see [WgInfo]). */
    @JvmStatic external fun wgParse(conf: String): String

    // Packet engine. Mode: 0 DNS only, 1 firewall (all traffic), 2 WireGuard.
    @JvmStatic external fun tunnelStart(
        engine: Long,
        fd: Int,
        mode: Int,
        upstreams: String,
        wgConf: String,
        wgEndpoint: String,
        callbacks: TunnelCallbacks,
    ): Long
    @JvmStatic external fun tunnelStop(handle: Long)
    @JvmStatic external fun tunnelSetUpstreams(handle: Long, upstreams: String)
    @JvmStatic external fun tunnelSetFirewall(handle: Long, uids: IntArray, flags: IntArray)
    @JvmStatic external fun tunnelSetNetwork(handle: Long, network: Int)
    @JvmStatic external fun tunnelSetCaptive(handle: Long, captive: Boolean)
}

/** Called from the Rust tunnel's threads. Method names and signatures are looked up by JNI. */
interface TunnelCallbacks {
    fun protect(fd: Int): Boolean
    fun ownerUid(tcp: Boolean, srcIp: ByteArray, srcPort: Int, dstIp: ByteArray, dstPort: Int): Int
    fun allowBlocked(uid: Int, domain: String): Boolean
    fun onLookup(name: String, verdict: Int, uid: Int, cloakedBy: String?, appException: Boolean)
}

enum class Verdict(val blocked: Boolean) {
    PASS(false), ALLOWED(false), BLOCKED(true), BLOCKED_CORE(true), BLOCKED_USER(true);

    companion object {
        fun of(code: Int): Verdict = entries.getOrElse(code) { PASS }
    }
}

/** A parsed WireGuard config, or the reason it couldn't be read. */
class WgInfo private constructor(
    val error: String?,
    val host: String,
    val port: Int,
    val mtu: Int,
    val addresses: List<Pair<String, Int>>,
    val routes: List<Pair<String, Int>>,
) {
    val ok: Boolean get() = error == null

    companion object {
        fun parse(conf: String): WgInfo {
            var error: String? = null
            var host = ""
            var port = 0
            var mtu = 0
            val addresses = mutableListOf<Pair<String, Int>>()
            val routes = mutableListOf<Pair<String, Int>>()
            for (line in Native.wgParse(conf).lines()) {
                val i = line.indexOf('=')
                if (i < 0) continue
                val k = line.substring(0, i)
                val v = line.substring(i + 1)
                fun cidr(): Pair<String, Int>? {
                    val s = v.lastIndexOf('/')
                    return if (s < 0) null else v.substring(0, s) to (v.substring(s + 1).toIntOrNull() ?: return null)
                }
                when (k) {
                    "error" -> error = v
                    "host" -> host = v
                    "port" -> port = v.toIntOrNull() ?: 0
                    "mtu" -> mtu = v.toIntOrNull() ?: 0
                    "address" -> cidr()?.let { addresses += it }
                    "route" -> cidr()?.let { routes += it }
                }
            }
            return WgInfo(error, host, port, mtu, addresses, routes)
        }
    }
}
