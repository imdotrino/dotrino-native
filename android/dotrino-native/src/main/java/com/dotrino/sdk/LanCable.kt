package com.dotrino.sdk

import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * THE LOCAL-NETWORK CABLE (`dotrino-proxy-client/docs/senales-locales.md`), byte for byte what
 * `src/lan/signals.js` and `src/lan/invite.js` put on UDP (golden vector `lanWire`). Pure: no
 * sockets here.
 *
 * A packet is a list of entries `tag(8) ‖ len(2) ‖ iv(12) ‖ AES-256-GCM(json)`, the tag is the
 * first 8 bytes of `HMAC(macKey, "w<window>")` with 10-minute windows, and it is also the GCM
 * additional data. Two kinds of keys, both one per direction:
 * - between two members of the record: ECDH of their encryption keys, HKDF with
 *   `dotrino-local-{aes,tag}|<from>><to>` (the identity public keys as text);
 * - for the invitation channel (pairing): HKDF of the invitation `sn`, salt
 *   `dotrino-lan-invite-v1`, info `{aes,tag}|{host,guest}`.
 */
object LanCable {
    const val GROUP = "239.255.77.68"
    const val SIGNALS_PORT = 47768
    const val INVITE_PORT = 47769
    const val WINDOW_MS = 10 * 60_000L
    const val TAG = 8
    const val MAX_PACKET = 60_000

    /** The keys of one direction. */
    class Keys(val aes: ByteArray, val mac: ByteArray)

    /** Both directions with a member: `send` is mine to them, `recv` theirs to me. */
    class Pair(val send: Keys, val recv: Keys)

    /** One entry of a packet. */
    class Entry(val tag: ByteArray, val iv: ByteArray, val ct: ByteArray)

    private val rnd = SecureRandom()

    private fun hmac(key: ByteArray, data: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }.doFinal(data)

    /** HKDF-SHA256 for 32 bytes (one block). An empty salt is HashLen zeros, as in RFC 5869 and WebCrypto. */
    fun hkdf(ikm: ByteArray, salt: ByteArray, info: String): ByteArray {
        val prk = hmac(if (salt.isEmpty()) ByteArray(32) else salt, ikm)
        return hmac(prk, info.toByteArray(Charsets.UTF_8) + byteArrayOf(1))
    }

    /** The pair keys with a member, from the raw ECDH secret (`DeviceKeys.agree`). */
    fun pairKeys(sharedSecret: ByteArray, myPub: String, theirPub: String): Pair {
        fun dir(from: String, to: String) = Keys(
            hkdf(sharedSecret, ByteArray(0), "dotrino-local-aes|$from>$to"),
            hkdf(sharedSecret, ByteArray(0), "dotrino-local-tag|$from>$to")
        )
        return Pair(dir(myPub, theirPub), dir(theirPub, myPub))
    }

    /** The invitation channel keys: `host` is the vault's direction, `guest` the device's. */
    fun inviteKeys(sn: String): kotlin.Pair<Keys, Keys> {
        val ikm = sn.toByteArray(Charsets.UTF_8)
        val salt = "dotrino-lan-invite-v1".toByteArray(Charsets.UTF_8)
        fun dir(from: String) = Keys(hkdf(ikm, salt, "aes|$from"), hkdf(ikm, salt, "tag|$from"))
        return dir("host") to dir("guest")
    }

    fun window(nowMs: Long = System.currentTimeMillis()): Long = Math.floorDiv(nowMs, WINDOW_MS)

    fun tagFor(mac: ByteArray, window: Long): ByteArray =
        hmac(mac, "w$window".toByteArray(Charsets.UTF_8)).copyOf(TAG)

    /** One sealed entry carrying [json]. */
    fun seal(keys: Keys, json: String, nowMs: Long = System.currentTimeMillis()): ByteArray {
        val tag = tagFor(keys.mac, window(nowMs))
        val iv = ByteArray(12).also(rnd::nextBytes)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keys.aes, "AES"), GCMParameterSpec(128, iv))
        c.updateAAD(tag)
        val ct = c.doFinal(json.toByteArray(Charsets.UTF_8))
        val len = iv.size + ct.size
        return tag + byteArrayOf((len shr 8).toByte(), (len and 0xff).toByte()) + iv + ct
    }

    /** The entries of a packet; what does not have the shape ends the list (someone else's noise). */
    fun unpack(buf: ByteArray): List<Entry> {
        val out = ArrayList<Entry>()
        var off = 0
        while (off + TAG + 2 <= buf.size) {
            val len = ((buf[off + TAG].toInt() and 0xff) shl 8) or (buf[off + TAG + 1].toInt() and 0xff)
            if (len < 12 + 16 || off + TAG + 2 + len > buf.size) break
            val body = off + TAG + 2
            out += Entry(buf.copyOfRange(off, off + TAG), buf.copyOfRange(body, body + 12), buf.copyOfRange(body + 12, body + len))
            off += TAG + 2 + len
        }
        return out
    }

    /** Whether [e] carries one of the tags of [keys] (this window or the previous one: a clock a bit behind). */
    fun isFor(keys: Keys, e: Entry, nowMs: Long = System.currentTimeMillis()): Boolean {
        val w = window(nowMs)
        return e.tag.contentEquals(tagFor(keys.mac, w)) || e.tag.contentEquals(tagFor(keys.mac, w - 1))
    }

    /** The JSON text of an entry, or null when [keys] did not seal it. */
    fun open(keys: Keys, e: Entry): String? = try {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, SecretKeySpec(keys.aes, "AES"), GCMParameterSpec(128, e.iv))
        c.updateAAD(e.tag)
        String(c.doFinal(e.ct), Charsets.UTF_8)
    } catch (_: Exception) { null }

    /**
     * ANTI-REPLAY WITH A WINDOW (proxy-client 0.60.1): UDP reorders, and demanding a growing `n`
     * dropped good packets. A number counts if it was not seen and is not too old.
     */
    class Replay(private val window: Long = 4096) {
        private var last = 0L
        private val seen = HashSet<Long>()
        @Synchronized fun accept(n: Long): Boolean {
            if (n <= last - window || !seen.add(n)) return false
            if (n > last) {
                last = n
                if (seen.size > window) seen.removeAll { it <= last - window }
            }
            return true
        }
    }
}
