package io.github.itzaeksia.tartarus.core

import java.nio.ByteBuffer

/** JNI bridge to the Rust core (core/tartarus-jni). */
object Native {
    init {
        System.loadLibrary("tartarus")
    }

    @JvmStatic external fun loadBundle(data: ByteArray, verify: Boolean): Long
    @JvmStatic external fun free(handle: Long)
    @JvmStatic external fun replaceBundle(handle: Long, data: ByteArray, verify: Boolean): Boolean
    @JvmStatic external fun verifyBundle(data: ByteArray): Boolean
    @JvmStatic external fun setStrict(handle: Long, strict: Boolean)
    @JvmStatic external fun setUserRules(handle: Long, allow: String, block: String)
    @JvmStatic external fun check(handle: Long, domain: String): Int
    @JvmStatic external fun bundleInfo(handle: Long): LongArray
    @JvmStatic external fun inbound(handle: Long, packet: ByteArray, len: Int): ByteArray?
    @JvmStatic external fun outbound(handle: Long, query: ByteArray, answer: ByteArray, len: Int): ByteArray?
    @JvmStatic external fun wrap(query: ByteArray, answer: ByteArray, len: Int): ByteArray?
    @JvmStatic external fun cleanUrl(url: String): String
}

enum class Verdict(val blocked: Boolean) {
    PASS(false), ALLOWED(false), BLOCKED(true), BLOCKED_CORE(true), BLOCKED_USER(true);

    companion object {
        fun of(code: Int): Verdict = entries.getOrElse(code) { PASS }
    }
}

/** Decoded result of [Native.inbound]. */
sealed class InboundResult {
    abstract val name: String
    abstract val dns: ByteArray

    class Blocked(override val name: String, val verdict: Verdict, override val dns: ByteArray, val reply: ByteArray) :
        InboundResult()

    class Forward(override val name: String, override val dns: ByteArray) : InboundResult()

    companion object {
        fun decode(raw: ByteArray): InboundResult? {
            val buf = ByteBuffer.wrap(raw)
            val kind = buf.get().toInt()
            val verdict = Verdict.of(buf.get().toInt())
            val name = readString(buf)
            val dnsLen = buf.short.toInt() and 0xFFFF
            val dns = ByteArray(dnsLen).also { buf.get(it) }
            return when (kind) {
                1 -> Blocked(name, verdict, dns, ByteArray(buf.remaining()).also { buf.get(it) })
                2 -> Forward(name, dns)
                else -> null
            }
        }
    }
}

/** Decoded result of [Native.outbound]. */
class OutboundResult(val cloakedBy: String?, val packet: ByteArray) {
    companion object {
        fun decode(raw: ByteArray): OutboundResult {
            val buf = ByteBuffer.wrap(raw)
            val cloaked = buf.get().toInt() == 1
            val name = readString(buf)
            val packet = ByteArray(buf.remaining()).also { buf.get(it) }
            return OutboundResult(if (cloaked) name else null, packet)
        }
    }
}

private fun readString(buf: ByteBuffer): String {
    val len = buf.short.toInt() and 0xFFFF
    val bytes = ByteArray(len).also { buf.get(it) }
    return String(bytes, Charsets.UTF_8)
}
