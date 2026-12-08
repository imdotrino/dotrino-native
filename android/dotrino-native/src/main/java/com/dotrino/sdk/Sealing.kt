package com.dotrino.sdk

import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * `identitySealing` of `@dotrino/proxy-client` (`src/sealing.js`): seal and open a directed
 * message with the IDENTITY's envelope (`encrypt`/`decrypt`, envelope v2), because the
 * encryption private key lives with the profile and not with the transport.
 *
 * The wire shape is `{ app, sealed, from }`:
 *  - `app` marks whose it is — what is not ours is dropped by it;
 *  - `sealed` is the identity envelope, wrapped to EVERY encryption key given (a contact's
 *    devices, from their profile card);
 *  - `from` is my encryption key. Only the holder of its private half could build the
 *    wrap, so it is what says WHO sealed it (the token does not, and the greeting does not
 *    authenticate).
 */
class IdentitySealing(private val profile: Profile, val app: String) {
    class SealingError(message: String, val code: String) : Exception(message)

    /** What arrived, opened, and the encryption key of whoever sealed it. */
    data class Opened(val payload: JsonObject, val senderEncPub: String)

    companion object {
        private val json = Json { ignoreUnknownKeys = true }
        /** Mensajes con la llave abierta guardada: los que pueden estar llegando a la vez, de sobra. */
        private const val MSG_KEYS_MAX = 64
    }

    fun isSealed(m: JsonObject?): Boolean =
        m != null && (m["app"] as? JsonPrimitive)?.content == app && m["sealed"] is JsonObject

    /**
     * Seals [msg] to [recipientEncPubs]. Nothing to seal to = it does not go (`unsealed`):
     * an envelope wrapped for nobody is a lost message that looks sent.
     */
    suspend fun seal(msg: JsonObject, recipientEncPubs: List<String>): JsonObject {
        val keys = recipientEncPubs.filter { it.isNotBlank() }.distinct()
        if (keys.isEmpty()) throw SealingError("no encryption key for the other side", "unsealed")
        val sealed = profile.encrypt(keys, msg.toString())
        if ((sealed["wrap"] as? JsonObject).isNullOrEmpty()) throw SealingError("the envelope was wrapped for nobody", "unsealed")
        return buildJsonObject { put("app", app); put("sealed", sealed); put("from", profile.encPub) }
    }

    /**
     * Seals [msg] as a BINARY sealed envelope (`sealing.js` of proxy-client ≥ 0.35, the way
     * everything leaves this library): a fresh AES-256 message key sealed with [seal] as `k`,
     * and the package of [msg] AES-GCM encrypted with it as `iv`/`ct`.
     */
    suspend fun sealBinary(msg: JsonObject, recipientEncPubs: List<String>): ByteArray =
        sealBinaryPacked(BinPack.pack(msg), recipientEncPubs)

    /** The same with a package already made ([BinPack.pack], with bytes in its area). */
    suspend fun sealBinaryPacked(packed: ByteArray, recipientEncPubs: List<String>): ByteArray {
        val cek = Crypto.randomBytes(32)
        val k = seal(buildJsonObject { put("cek", Crypto.b64(cek)) }, recipientEncPubs)
        val (iv, ct) = Crypto.aesGcmSeal(cek, packed)
        return BinPack.packSealed(k, iv, ct)
    }

    /** Opens what was sealed to me. Throws if it is not mine, not ours, or was tampered with. */
    suspend fun open(env: JsonObject): Opened {
        if (!isSealed(env)) throw SealingError("not a sealed envelope of $app", "not-sealed")
        val from = (env["from"] as? JsonPrimitive)?.content ?: throw SealingError("sealed envelope without sender key", "not-sealed")
        val text = profile.decrypt(from, env["sealed"] as JsonObject)
        val payload = json.parseToJsonElement(text) as? JsonObject ?: throw SealingError("sealed payload is not an object", "bad-payload")
        return Opened(payload, from)
    }

    /**
     * Opens a BINARY sealed envelope (`{ bv: 1, k, iv, ct }`, proxy-client ≥ 0.35): `k` is the
     * usual envelope with the message key inside, and with it the package comes out of `ct`. Its
     * bytes reach the app as base64 ([BinPack.Packed.resolved]).
     */
    suspend fun openBinary(p: BinPack.Packed): Opened {
        val (inner, sender) = openBinaryPacked(p)
        val payload = inner.resolved() as? JsonObject ?: throw SealingError("sealed payload is not an object", "bad-payload")
        return Opened(payload, sender)
    }

    /**
     * The same, but the package as it came out, with its bytes still apart: a PART of a big
     * message ([MessageParts]) is joined as bytes, not as base64.
     */
    /**
     * LA LLAVE DE UN MENSAJE SE ABRE UNA VEZ, no una por parte (`_openMessageKey` de proxy-client).
     * Todas las partes de un archivo llevan el mismo `k`. Abrirlo pide un ECDH a la llave del
     * perfil, y en una app que no es Identidad eso es una llamada a la app Identidad
     * ([RemoteKeys.agree]): un video de 50 MB por el canal directo (48 KiB por parte) eran ~1000
     * llamadas, y varios a la vez atoraban el messenger. Se guarda la apertura en curso, así que
     * las partes que llegan a la vez esperan la misma. Una apertura que falla no se guarda.
     */
    private val msgKeys = object : LinkedHashMap<String, CompletableDeferred<Opened>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CompletableDeferred<Opened>>?) = size > MSG_KEYS_MAX
    }

    private suspend fun openMessageKey(k: JsonObject): Opened {
        val id = k.toString()
        val (d, mine) = synchronized(msgKeys) {
            msgKeys[id]?.let { it to false } ?: (CompletableDeferred<Opened>().also { msgKeys[id] = it } to true)
        }
        if (mine) {
            try { d.complete(open(k)) } catch (e: Throwable) {
                synchronized(msgKeys) { if (msgKeys[id] === d) msgKeys.remove(id) }
                d.completeExceptionally(e)
                throw e
            }
        }
        return d.await()
    }

    suspend fun openBinaryPacked(p: BinPack.Packed): Pair<BinPack.Packed, String> {
        if (!BinPack.isBinSealed(p)) throw SealingError("not a binary sealed envelope", "not-sealed")
        val o = p.json as JsonObject
        val key = openMessageKey(o["k"] as JsonObject)
        val cek = (key.payload["cek"] as? JsonPrimitive)?.content ?: throw SealingError("the sealed key of a message has no key inside", "bad-pack")
        val plain = try { Crypto.aesGcmOpen(Crypto.fromB64(cek), p.bytesOf(o["iv"])!!, p.bytesOf(o["ct"])!!) }
            catch (e: Exception) { throw SealingError("the message does not open with its key: ${e.message}", "undecipherable") }
        return Pair(BinPack.unpack(plain), key.senderEncPub)
    }
}
