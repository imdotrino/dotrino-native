package com.dotrino.sdk

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * THE PROFILE OF THIS PHONE, as the identity (`id.dotrino.com`) keeps it: the port of what an
 * app asks of `@dotrino/identity` — who I am (`me.publickey`), my encryption key, `signData`
 * and `encrypt`/`decrypt` — for NATIVE apps, without a WebView (CONVENCIONES §16.2).
 *
 * It does not create profiles nor keys: it READS the identity's store (the same one the
 * WebView of the Dotrino app writes, `vault/nativeStore.js`) and asks the phone's chip to sign
 * or to agree with the key that store points to. So a native app speaks as the SAME identity
 * as the web: one phone, one device of the acta.
 *
 * And it obeys the same rule as the identity: this device signs for the profile only if its
 * acta says so (`sign`). If not, the identity would ask the vault to sign; that path is not
 * ported yet, and here it stops with `needs-vault-signer` — never signs anyway.
 */
class Profile private constructor(
    /** `me.publickey`: the JWK string exactly as the identity writes it (the acta compares it as is). */
    val publickey: String,
    /** My encryption key (JWK string): what others seal to. */
    val encPub: String,
    /** The profile record as the identity stores it. Internal: the library judges with it (RemoteAgent), apps ask what a member may do. */
    internal val acta: JsonObject?,
    private val renounces: JsonArray,
    private val keys: DeviceKeys,
    /** The id of this profile in the identity's store (`dotrino.identity.current`); null for a profile made in hand. */
    val pid: String? = null,
    /** The last sealed actas (`dotrino.identity.acta.history`): the links of the sealer chain. */
    private val history: JsonArray = JsonArray(emptyList()),
    /** The link with the owner's vault, when this phone is paired (`dotrino.identity.vault.cert`). */
    val vault: VaultLink? = null,
    /** The profile's NAME (`me.nickname`), what the web topbar and the profile list show. */
    val name: String? = null,
    /** The photo the person uploaded (`me.avatar`, a data-URI); null = the identicon of [avatarSeed]. */
    val avatar: String? = null,
    /** What the identicon is drawn from: the key the profile list gives, as the web does. */
    val avatarSeed: String = publickey,
) {
    /** `{ cert, master, proxy, deviceId }`: whom to ask (the vault's key), through which proxy, and my paper. */
    data class VaultLink(val master: String, val proxy: String, val cert: JsonObject, val deviceId: String)
    class ProfileError(message: String, val code: String) : Exception(message)

    companion object {
        private val json = Json { ignoreUnknownKeys = true }
        const val CURRENT = "dotrino.identity.current"
        private fun scoped(pid: String, k: String) = k.replace(Regex("^dotrino\\.identity\\."), "dotrino.identity.p.$pid.")
        /** Where the identity keeps the record of profile [pid] (`kv:` of its store). */
        internal fun actaKey(pid: String) = "kv:" + scoped(pid, "dotrino.identity.acta")

        /**
         * The profile [pid] — without it, the active one — from the identity's store items (`storeLoad`:
         * `kv:…`, `key:…`). Asking for one does NOT make it the active one: the active profile is the
         * whole phone's, and an app that opens another account (a notice of it) opens it only for itself.
         * [keysFor] gives the chip key of a `kid`. Stops with a code when there is none:
         * `no-profile` (the phone has no profile yet) or `no-profile-keys` (a profile whose
         * keys are not in the chip — made in a browser, adopted…).
         */
        suspend fun load(items: Map<String, String>, pid: String? = null, keysFor: suspend (String) -> DeviceKeys): Profile {
            @Suppress("NAME_SHADOWING") val pid = pid ?: items["kv:$CURRENT"] ?: throw ProfileError("this phone has no Dotrino profile yet", "no-profile")
            fun record(name: String): JsonObject? = items["key:" + scoped(pid, name)]?.let { json.parseToJsonElement(it) as? JsonObject }
            val sign = record("dotrino.identity.keypair")
            val enc = record("dotrino.identity.enc-keypair")
            val kid = (sign?.get("external") as? JsonPrimitive)?.content
            if (sign == null || enc == null || kid == null || (enc["external"] as? JsonPrimitive)?.content != kid) {
                throw ProfileError("the active profile has no keys in this phone's chip", "no-profile-keys")
            }
            // The SAME string the identity uses (`JSON.stringify(publicJwk)`): the acta finds
            // its members by exact string.
            val publickey = sign.getValue("publicJwk").jsonObject.toString()
            val encPub = enc.getValue("publicJwk").jsonObject.toString()
            val acta = items["kv:" + scoped(pid, "dotrino.identity.acta")]?.let { json.parseToJsonElement(it) as? JsonObject }
            val renounces = items["kv:" + scoped(pid, "dotrino.identity.renounced")]?.let { json.parseToJsonElement(it) as? JsonArray } ?: JsonArray(emptyList())
            val history = items["kv:" + scoped(pid, "dotrino.identity.acta.history")]?.let { json.parseToJsonElement(it) as? JsonArray } ?: JsonArray(emptyList())
            // WHO IT LOOKS LIKE: the same name and picture as the web topbar (`me` of this profile,
            // and the key of its entry in the profile list for the identicon).
            val me = items["kv:" + scoped(pid, "dotrino.identity.me")]?.let { runCatching { json.parseToJsonElement(it) as? JsonObject }.getOrNull() }
            val entry = items["kv:dotrino.identity.profiles"]?.let { runCatching { json.parseToJsonElement(it) as? JsonArray }.getOrNull() }
                ?.firstOrNull { ((it as? JsonObject)?.get("id") as? JsonPrimitive)?.content == pid } as? JsonObject
            val name = (me?.get("nickname") as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() }
                ?: (entry?.get("name") as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() }
            val avatar = (me?.get("avatar") as? JsonPrimitive)?.content?.takeIf { it.startsWith("data:image/") }
            val seed = (entry?.get("pubkey") as? JsonPrimitive)?.content ?: publickey
            return Profile(publickey, encPub, acta, renounces, keysFor(kid), pid, history, vaultLinkOf(items, pid, publickey), name, avatar, seed)
        }

        /**
         * The vault link, only when the device that talks to the vault IS this profile's key
         * (`useIdentityKey`, what the phone pairs with). An old pairing with a key of its own
         * cannot be used from here, and that is said by leaving the link empty.
         */
        private fun vaultLinkOf(items: Map<String, String>, pid: String, publickey: String): VaultLink? {
            val v = items["kv:" + scoped(pid, "dotrino.identity.vault.cert")]?.let { json.parseToJsonElement(it) as? JsonObject } ?: return null
            val d = items["kv:" + scoped(pid, "dotrino.identity.vault.device")]?.let { json.parseToJsonElement(it) as? JsonObject }
            val sameKey = d == null || (d["useIdentityKey"] as? JsonPrimitive)?.content == "true" ||
                ((d["publickey"] as? JsonPrimitive)?.content == publickey && d["privateJwk"] == null)
            if (!sameKey) return null
            return VaultLink(
                master = (v["master"] as? JsonPrimitive)?.content ?: return null,
                proxy = (v["proxy"] as? JsonPrimitive)?.content ?: return null,
                cert = v["cert"] as? JsonObject ?: return null,
                deviceId = (v["deviceId"] as? JsonPrimitive)?.content ?: "",
            )
        }

        /** For tests and headless tools: a profile from keys in hand. */
        fun of(keys: DeviceKeys, acta: JsonObject? = null, vault: VaultLink? = null) = Profile(keys.publickey, keys.encPub, acta, JsonArray(emptyList()), keys, vault = vault)

        /** `encKeyId` of the identity: the first 16 hex of the key's id. */
        fun encKeyId(encPub: String) = Delegation.pubkeyId(encPub).substring(0, 16)
    }

    /**
     * `profileCard` of the identity: the SIGNED list of this person's devices (their keys),
     * from the acta. Others use it to seal to every device and not just this one. Null for a
     * profile of one device, with no acta.
     */
    val card: JsonObject? get() = acta?.get("card") as? JsonObject

    /** The devices of the acta that have an encryption key: who may pass WebRTC signals with this one over the LAN ([LanSignals]). */
    internal val lanMembers: List<LanSignals.Member> get() = (acta?.get("members") as? JsonArray).orEmpty().mapNotNull { e ->
        val m = e as? JsonObject ?: return@mapNotNull null
        val pub = (m["pub"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        val enc = (m["encPub"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (pub == null || enc == null) null else LanSignals.Member(pub, enc)
    }

    /** What the topbar shows of this profile: its name and its avatar, as the web does. */
    fun topbar() = com.dotrino.sdk.ui.DotrinoTopbar.Profile(name, avatarSeed, avatar, pid)

    /**
     * WHO I AM to others: the `profileId` of the acta (the genesis key, which never changes) —
     * so a rating from the phone and one from the PC are the same person — or, without an
     * acta, my own key.
     */
    val profileId: String get() = (acta?.get("profileId") as? JsonPrimitive)?.content ?: publickey

    /**
     * `sealerChain` of the identity: the actas where the sealer changed, oldest first, with the
     * current one at the end. What proves THIS device speaks for [profileId], without asking
     * anybody. Empty without an acta.
     */
    fun sealerChain(): JsonArray {
        val cur = acta ?: return JsonArray(emptyList())
        fun seq(o: JsonObject?) = (o?.get("seq") as? JsonPrimitive)?.content?.toLongOrNull()
        val bySeq = linkedMapOf<Long, JsonObject>()
        (history.mapNotNull { it as? JsonObject } + cur).forEach { a -> seq(a)?.let { bySeq[it] = a } }
        val links = bySeq.values.filter { (it["sealerChanged"] as? JsonPrimitive)?.content == "true" }.sortedBy { seq(it) }
        return JsonArray(if (links.isNotEmpty() && seq(links.last()) == seq(cur)) links else links + cur)
    }

    /**
     * The whole signing package of the identity's `signData`: `{ signature, publickey,
     * profileId, chain }`. What a registry needs to check that this device signs for the
     * person (`@dotrino/reputation` refuses a bare signature).
     */
    suspend fun signPackage(data: JsonObject): JsonObject {
        val signature = signData(data)
        return kotlinx.serialization.json.buildJsonObject {
            put("signature", JsonPrimitive(signature)); put("publickey", JsonPrimitive(publickey))
            put("profileId", JsonPrimitive(profileId)); put("chain", sealerChain())
        }
    }

    /** This device's key, for the vault client (the phone talks to its vault as the profile's key). */
    internal val deviceKeys: DeviceKeys get() = keys

    /**
     * A client for this profile's vault over [conn] (already identified), or null if this phone is
     * not paired. [id] names the account in logs. The same one the backups and the profile's TURN use.
     */
    fun vaultClient(conn: ProxyConnection, id: String = "app"): VaultClient? {
        val link = vault ?: return null
        val account = Account(id = id, name = "", profileId = profileId, vault = link.master, proxy = link.proxy, cert = link.cert, deviceId = link.deviceId)
        return VaultClient(account, deviceKeys, conn, knownActa = { acta })
    }

    /**
     * `myContentKey` of the identity: the NEWEST generation of the profile's content key that
     * is wrapped to me, from the acta's keyring. Null = this device does not hold it (yet).
     */
    suspend fun contentKey(): Pair<Int, String>? {
        val ring = (acta?.get("keyring") as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
            .sortedByDescending { (it["gen"] as? JsonPrimitive)?.content?.toIntOrNull() ?: 0 }
        for (g in ring) {
            val w = (g["wraps"] as? JsonObject)?.get(publickey) as? JsonObject ?: continue
            val gen = (g["gen"] as? JsonPrimitive)?.content?.toIntOrNull() ?: continue
            return try { gen to Crypto.openWrap(w, keys) } catch (_: Exception) { continue }
        }
        return null
    }

    /**
     * `openSealedValue` of the identity: a value sealed to THIS device — its wrap of the
     * content key, then the envelope. The encryption private key stays where it lives.
     */
    suspend fun openSealed(wrap: JsonObject, envelope: JsonObject): String = Crypto.openSealed(wrap, envelope, keys)

    /**
     * The ENCRYPTION key of the vault this profile is paired with, to seal what is asked of
     * it. It comes from the record, like any member's. Null = not paired, or the vault has
     * not published one yet.
     */
    val vaultEncPub: String? get() {
        val master = vault?.master ?: return null
        val m = (acta?.get("members") as? JsonArray)?.firstOrNull { ((it as? JsonObject)?.get("pub") as? JsonPrimitive)?.content == master } as? JsonObject
        return (m?.get("encPub") as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotEmpty() }
    }

    /** `decryptWithKeyring`: content encrypted with any generation this device holds. */
    suspend fun decryptWithKeyring(envelope: JsonObject): String {
        val gen = (envelope["gen"] as? JsonPrimitive)?.content?.toIntOrNull()
        val g = (acta?.get("keyring") as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
            .firstOrNull { (it["gen"] as? JsonPrimitive)?.content?.toIntOrNull() == gen }
        val w = (g?.get("wraps") as? JsonObject)?.get(publickey) as? JsonObject
            ?: throw ProfileError("this device does not hold the key for that content generation", "no-content-key")
        return Crypto.decryptWithCek(Crypto.openWrap(w, keys), envelope)
    }

    /**
     * Does the record give THIS device the permission [cap] (`passwords`, `approve`…)? Without
     * a record there is no permission to read: a profile of one device has no vault to ask.
     */
    fun can(cap: String): Boolean = Acta.memberCan(acta, publickey, cap, renounces)

    /** May this device sign for the profile? No acta = a profile of one device, which signs. */
    val canSign: Boolean get() = acta == null || Acta.memberCan(acta, publickey, "sign", renounces)

    /**
     * `signData` of the identity: P1363 base64 signature over the canonical text of [data].
     * `identify` is always signed here — it identifies this connection, it is not a
     * signature on your behalf (same rule as the identity).
     */
    suspend fun signData(data: JsonObject): String {
        val op = (data["op"] as? JsonPrimitive)?.content
        if (!canSign && op != "identify") {
            throw ProfileError("this device does not sign for your profile; the vault would have to (not supported in native apps yet)", "needs-vault-signer")
        }
        return keys.sign(Canonical.stringify(data))
    }

    /**
     * A request to MY vault signed as this device (`signWithDevice` of the identity's vault
     * calls): it is not a signature on your behalf, so the acta's `sign` does not apply.
     */
    internal suspend fun signAsDevice(data: JsonObject): String = keys.sign(Canonical.stringify(data))

    /** The `seq` of the record this phone holds, or null without one. */
    val actaSeq: Long? get() = (acta?.get("seq") as? JsonPrimitive)?.content?.toLongOrNull()

    /** The same profile with a newer record, once it was checked to chain from this one ([ActaSync]). */
    internal fun withActa(next: JsonObject) = Profile(publickey, encPub, next, renounces, keys, pid, history, vault, name, avatar, avatarSeed)

    /**
     * `encrypt` of the identity (envelope v2): a fresh AES key for the text, and that key
     * wrapped to each recipient with the ECDH between MY encryption key and theirs, under the
     * id of their key. It is what `decrypt` of any identity opens.
     */
    suspend fun encrypt(recipientEncPubs: List<String>, plaintext: String): JsonObject {
        require(recipientEncPubs.isNotEmpty()) { "recipients required" }
        val k = Crypto.randomBytes(32)
        val (iv, ct) = Crypto.aesGcmSeal(k, plaintext.toByteArray(Charsets.UTF_8))
        val wrap = LinkedHashMap<String, JsonObject>()
        for (encPub in recipientEncPubs.distinct()) {
            val shared = keys.agree(Crypto.publicKeyOf(encPub))
            val (wiv, wct) = Crypto.aesGcmSeal(shared, k)
            wrap[encKeyId(encPub)] = buildJsonObject { put("iv", Crypto.b64(wiv)); put("ct", Crypto.b64(wct)) }
        }
        return buildJsonObject {
            put("v", 2); put("iv", Crypto.b64(iv)); put("ct", Crypto.b64(ct)); put("wrap", JsonObject(wrap))
        }
    }

    /** `decrypt` of the identity: my wrap (by the id of my key), then the text. Throws if not mine. */
    suspend fun decrypt(senderEncPub: String, envelope: JsonObject): String {
        val v = (envelope["v"] as? JsonPrimitive)?.content
        if (v != "1" && v != "2") throw ProfileError("unsupported envelope", "bad-envelope")
        val mine = (envelope["wrap"] as? JsonObject)?.get(encKeyId(encPub)) as? JsonObject
            ?: throw ProfileError("this device is not among the message recipients", "not-for-me")
        val shared = keys.agree(Crypto.publicKeyOf(senderEncPub))
        val k = Crypto.aesGcmOpen(shared, Crypto.fromB64(mine.getValue("iv").jsonPrimitive.content), Crypto.fromB64(mine.getValue("ct").jsonPrimitive.content))
        val pt = Crypto.aesGcmOpen(k, Crypto.fromB64(envelope.getValue("iv").jsonPrimitive.content), Crypto.fromB64(envelope.getValue("ct").jsonPrimitive.content))
        return String(pt, Charsets.UTF_8)
    }
}
