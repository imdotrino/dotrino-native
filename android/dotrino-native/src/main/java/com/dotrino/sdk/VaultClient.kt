package com.dotrino.sdk

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * An account this phone approves for natively: which vault, through which proxy, and the
 * paper (`cert`) the vault gave to this device's key. No secret in here — the keys live in
 * the Keystore under [id].
 */
@Serializable
data class Account(
    val id: String,
    val name: String,
    val profileId: String? = null,
    val vault: String,
    val proxy: String,
    val cert: JsonObject,
    val deviceId: String,
    val addedAt: Long = System.currentTimeMillis(),
)

/** A pending request, as the vault lists it. [ctx] is already opened with my key, when it came sealed. */
data class Approval(
    val id: String,
    val ns: String,
    val kind: String,
    val deviceId: String,
    val label: String,
    val exp: Long,
    val ctx: JsonObject?,
    /** Why the context could not be read, when it came but did not open (or was not sealed to me). */
    val ctxError: String?,
)

/**
 * Something that happened and the vault tells its approvers about (vaultd ≥ 0.147.0). Today only
 * `ev = "updated"`: something now runs [version], and ran [from] before. It asks for nothing.
 *
 * WHO updated: the vault itself when [product] is missing or is the vault's own; otherwise a
 * device of the record (an agent from npm), named by [label] / [deviceId].
 */
data class VaultNotice(
    val id: String, val ev: String, val version: String, val from: String, val ts: Long,
    val product: String? = null, val deviceId: String? = null, val label: String? = null,
    /** `log-anchor` only: the vault's log head (`logSeq` + its hash), sealed by the signer. */
    val logSeq: Long? = null, val head: String? = null,
    /** `log-anchor` only (vaultd ≥ 0.199.7): WHICH vault of the account it is (the ID of its master). */
    val vault: String? = null,
    /** `delivered` only (vaultd ≥ 0.190.0): what an unattended device took — `secrets` of drawer [ns], or `passwords`. */
    val ns: String? = null, val kind: String? = null,
    /**
     * `answered` only (vaultd ≥ 0.193.0): a request that was closed — `approved`, `denied`,
     * `blocked`, `ignored`, `withdrawn` or `expired` — and who answered it ([by], a device ID;
     * `null` when nobody did). [kind] is the kind of request, [ns] its drawer.
     */
    val outcome: String? = null, val by: String? = null,
    /** `answered` only: the alias of who answered ([by] is its ID). */
    val byLabel: String? = null,
) {
    /**
     * The device that updated (or, for `delivered`, that took the keys; for `answered`, that asked),
     * as it is shown: ALIAS AND ID, «laptop (AB12-CD34)» (the owner, 2026-11-05: «not only the ID
     * but also the alias»); the one that exists if only one does; `null` when it was the vault itself.
     */
    val device: String?
        get() = if (ev != "delivered" && ev != "answered" && (product.isNullOrBlank() || product == VAULT_PRODUCT)) null
        else named(label, deviceId)

    /** Who answered a closed request (`answered`), alias and ID; `null` when nobody did (it expired). */
    val approver: String? get() = named(byLabel, by)

    companion object {
        const val VAULT_PRODUCT = "@dotrino/vaultd"

        private fun named(label: String?, id: String?): String? {
            val l = label?.takeIf { it.isNotBlank() }; val i = id?.takeIf { it.isNotBlank() }
            return when { l != null && i != null -> "$l ($i)"; else -> l ?: i }
        }

        /**
         * The `notices` of an `approvals` answer. A vault that does not send the field has no
         * notices: that is an older vault, not an error. An entry without `id` or `ev` is dropped.
         */
        fun listFrom(body: JsonObject): List<VaultNotice> =
            (body["notices"] as? JsonArray ?: JsonArray(emptyList())).mapNotNull { e ->
                val o = e as? JsonObject ?: return@mapNotNull null
                fun str(k: String) = (o[k] as? JsonPrimitive)?.takeIf { it.isString }?.content
                VaultNotice(
                    id = str("id") ?: return@mapNotNull null, ev = str("ev") ?: return@mapNotNull null,
                    version = str("version") ?: "", from = str("from") ?: "", ts = (o["ts"] as? JsonPrimitive)?.longOrNull ?: 0,
                    product = str("product"), deviceId = str("deviceId"), label = str("label"),
                    logSeq = (o["logSeq"] as? JsonPrimitive)?.longOrNull, head = str("head"), vault = str("vault"),
                    ns = str("ns"), kind = str("kind"),
                    outcome = str("outcome"), by = str("by"), byLabel = str("byLabel"),
                )
            }
    }
}

/** What `approvals` answers: the pending requests, and what the vault has to tell. */
data class ApprovalsAnswer(val items: List<Approval>, val notices: List<VaultNotice>)

data class Grant(val id: String, val ns: String, val deviceId: String, val label: String, val exp: Long, val uses: Long, val ctx: JsonObject?)

class VaultError(message: String, val code: String) : Exception(message)

/**
 * Talks to ONE account's vault over one [ProxyConnection]. Same messages as `vaultRpc` in
 * `@dotrino/identity/vault/remote.js`: `{ type, data: {…, publickey, ts}, signature, cert }`
 * to the vault's key, and the answer comes back to this connection.
 *
 * The vault's answers carry no request id, so calls on one account go ONE AT A TIME (the
 * mutex): with two in flight, the first answer would settle whichever asked first.
 */
class VaultClient(
    account: Account,
    private val keys: DeviceKeys,
    private val conn: ProxyConnection,
    /** The record this phone already holds: the vaults to seal to come from the newer of it and the proxy's. */
    private val knownActa: () -> JsonObject? = { null },
    /** Called with the renewed account so the caller persists the new paper. */
    private val onRenewed: (Account) -> Unit = {},
) {
    companion object {
        const val SECRETS = "vault.secrets"
        const val SECRETS_RESULT = "vault.secrets.result"
        const val RENEW = "vault.renew"
        const val RENEWED = "vault.renewed"
        const val ERROR = "vault.error"
        const val ADMIN_EVENT = "vault.admin.event"
        const val SCOPE_APPROVE = "vault:approve"
        /** What the `transport` permission puts in the paper. */
        const val SCOPE_TRANSPORT = "vault:secrets:transport"
        /** A drawer reply older (or newer) than this is refused: `DRAWER_FRESH_MS` of identity. */
        const val DRAWER_FRESH_MS = 5 * 60 * 1000L
        /** The record does not let this key approve (yet): the owner has to give it `+approve`. */
        const val NO_APPROVE = "no-approve"
        private val json = Json { ignoreUnknownKeys = true }
    }

    @Volatile var account: Account = account; private set
    /** Where a migration line goes (the request or the answer went in the clear). */
    var onWarn: (String) -> Unit = { System.err.println(it) }
    private val lock = Mutex()

    private suspend fun rpc(sendType: String, okType: String, data: JsonObject, timeoutMs: Long = 15_000): JsonObject = lock.withLock {
        // SEALED ([VaultSeal]): the whole request to the account's vaults, the answer to `rek`.
        val replyKey = VaultSeal.ReplyKey()
        val a = account
        // `machine`: where this phone runs, so the vault shows it in its device list (vaultd ≥ 0.155.0).
        val signed = JsonObject(data + mapOf("rek" to JsonPrimitive(replyKey.encPub), "publickey" to JsonPrimitive(keys.publickey), "ts" to JsonPrimitive(System.currentTimeMillis())) + (Machine.current?.let { mapOf("machine" to it) } ?: emptyMap()))
        val answer = CompletableDeferred<JsonObject>()
        // A BIG ANSWER COMES IN PARTS (`sendSealedTo` of proxy-client splits what passes 512 K, each
        // part sealed on its own): they are rejoined here. Before (until 0.54.1) a part opened to
        // `{ __dotrino_part, d }`, had no `type` and was dropped, and the call ended in «the vault did
        // not reply» with the vault up: Songbook with 306 songs on Seyacat's tablet, 2026-12-05.
        val parts = MessageParts()
        val off = conn.onMessage { m ->
            val sealed = VaultSeal.isSealed(m.payload)
            val opened = if (sealed) replyKey.open(m.payload) ?: return@onMessage else m.payload   // sealed to someone else
            val p = if (sealed && MessageParts.isPart(opened)) {
                val whole = try { parts.add(m.from ?: "?", opened) } catch (e: MessageParts.PartError) {
                    answer.completeExceptionally(VaultError("the vault's answer came in parts that did not join: ${e.message}", e.code)); return@onMessage
                } ?: return@onMessage   // more parts to come
                whole as? JsonObject ?: run { answer.completeExceptionally(VaultError("the vault's answer in parts is not an object", "bad-part")); return@onMessage }
            } else opened
            when (p["type"]?.jsonPrimitive?.content) {
                okType -> {
                    // MIGRATION (expires 2026-12-15): an old vault answers in the clear.
                    if (!sealed) {
                        if (!VaultSeal.plainAllowed()) return@onMessage
                        onWarn("[vault] reply $okType arrived UNSEALED from an old vault: tolerated only until 2026-12-15 — update the vault")
                    }
                    answer.complete(p)
                }
                ERROR -> {
                    val msg = p["error"]?.jsonPrimitive?.content ?: "vault error"
                    answer.completeExceptionally(VaultError(msg, codeOf(msg)))
                }
            }
        }
        try {
            // The newer of the record this phone holds and the one the proxy keeps (verified): with
            // only the proxy's, an empty cache left nobody to seal to and the request went in the
            // clear to a single vault (Seyacat's tablet, 2026-12-05).
            val record = VaultSeal.newest(knownActa(), VaultSeal.accountRecord(conn, a.profileId ?: a.vault))
            VaultSeal.send(conn, a.vault, record, buildJsonObject {
                put("type", sendType); put("data", signed)
                put("signature", keys.sign(Canonical.stringify(signed))); put("cert", a.cert)
            }, onWarn)
            try { withTimeout(timeoutMs) { answer.await() } }
            catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                throw VaultError("the vault did not reply (is it running?)", "vault-no-reply")
            }
        } finally { off() }
    }

    /** `unauthorized: <reason>` → the reason, which is what can be acted on. */
    private fun codeOf(msg: String): String = Regex("^unauthorized: ([\\w-]+)").find(msg)?.groupValues?.get(1) ?: "vault-error"

    /**
     * Once, and only for a paper problem: after `+approve` the old paper does not carry
     * `vault:approve`, and after a record change it is behind. A revoked device or one the
     * record no longer lets approve is NOT retried — renewing cannot fix that, and retrying
     * would only hide the reason.
     */
    private suspend fun <T> withPaper(needs: String = SCOPE_APPROVE, block: suspend () -> T): T = try { block() } catch (e: VaultError) {
        if (e.code in setOf("scope", "stale-record", "untrusted-issuer", "expired", "legacy-cert-retired", "no-record")) { renew(needs); block() } else throw e
    }

    /**
     * A new paper for my key. Accepted only if it is from the vault I enrolled with, for my key,
     * and carries [needs] (`vault:approve` by default; `vault:secrets:transport` for the drawer).
     */
    suspend fun renew(needs: String = SCOPE_APPROVE): Account {
        val res = rpc(RENEW, RENEWED, buildJsonObject { put("op", "renew") })
        val cert = res["cert"] as? JsonObject ?: throw VaultError("the vault did not send a paper", "no-cert")
        Delegation.check(cert, account.vault, keys.publickey, needs)?.let {
            // A good paper without `vault:approve` is not a broken paper: the record simply
            // does not let this key approve yet (`+approve` is missing). Said as such, so the
            // screen can tell the owner what to do instead of «invalid renewed paper: scope».
            if (it == "scope" && needs == SCOPE_APPROVE) throw VaultError("the record does not let this device approve", NO_APPROVE)
            if (it == "scope" && needs == SCOPE_TRANSPORT) throw noTransport()
            throw VaultError("invalid renewed paper: $it", it)
        }
        account = account.copy(cert = cert)
        onRenewed(account)
        return account
    }

    /**
     * THE STORE IN THE VAULT (`requestStore` + `vaultStore` of the identity): [method] with
     * [args] ENCRYPTED with the profile's content key — the proxy never sees them — and the
     * answer opened with the keyring. Without the content key it stops (`no-content-key`)
     * instead of sending in the clear.
     */
    suspend fun store(profile: Profile, method: String, args: JsonObject): JsonElement {
        val (gen, cek) = profile.contentKey() ?: throw VaultError("this device does not hold the profile content key yet", "no-content-key")
        val enc = Crypto.encryptWithCek(cek, gen, args.toString())
        val res = rpc("vault.store", "vault.store.result", buildJsonObject { put("op", "store"); put("method", method); put("enc", enc) })
        val sealed = (res["result"] as? JsonObject)?.get("__enc") as? JsonObject
            ?: throw VaultError("the vault replied to the store without encrypting it", "vault-reply-unsealed")
        return json.parseToJsonElement(profile.decryptWithKeyring(sealed))
    }

    private suspend fun secrets(data: JsonObject): JsonObject = withPaper {
        val res = rpc(SECRETS, SECRETS_RESULT, data)
        res["body"] as? JsonObject ?: throw VaultError("the vault answered without a body", "no-body")
    }

    /**
     * THE `transport` DRAWER, OPENED (`dotrino-proxy-client/docs/transporte-del-perfil.md` §3): the
     * port of `requestDrawer` of `@dotrino/identity`. Asked through `vault.secrets` with
     * `publicOnly` (it does not ring the phone), the answer sealed to a fresh key, and checked
     * like a service checks it ([VaultDrawer.verifyResponder]) before anything in it is used.
     * Every device of the account gets it (no permission, 2026-12-07). A vault before 0.202.0
     * still asks the paper for its scope (`unauthorized: scope`), which [withPaper] renews once;
     * refused, `no-transport-permission`.
     */
    suspend fun transportVars(ns: String = ProfileTransport.DRAWER): Map<String, String> = try {
        withPaper(SCOPE_TRANSPORT) {
            val eph = VaultSeal.ReplyKey()
            val res = rpc(SECRETS, SECRETS_RESULT, buildJsonObject {
                put("op", "secrets"); put("ns", ns); put("ek", eph.encPub); put("publicOnly", true)
            }, 20_000)
            val body = res["body"] as? JsonObject
            if (body == null || body["op"]?.jsonPrimitive?.content != "secrets.result" || body["ns"]?.jsonPrimitive?.content != ns)
                throw VaultDrawer.DrawerError("malformed drawer reply", "drawer-malformed")
            val ts = (body["ts"] as? JsonPrimitive)?.longOrNull
            if (ts == null || kotlin.math.abs(System.currentTimeMillis() - ts) > DRAWER_FRESH_MS)
                throw VaultDrawer.DrawerError("stale drawer reply", "drawer-stale")
            // Opened BEFORE checking the signature: the outer envelope is to the fresh key, and the
            // record the signature is checked with travels inside. Nothing is used before that check.
            val payload = (body["enc"] as? JsonObject)?.let { eph.openWrap(it) }
                ?: throw VaultDrawer.DrawerError("the drawer reply does not open with my key", "drawer-malformed")
            val known = knownActa()
            val acta = payload["acta"] as? JsonObject
            VaultDrawer.verifyResponder(body, res["seal"] as? JsonObject, acta, account.vault,
                (known?.get("seq") as? JsonPrimitive)?.longOrNull, known?.let { Acta.sealersOf(it) })
            val sealed = payload["sealed"] as? JsonObject
                ?: throw VaultDrawer.DrawerError("the vault served the drawer without envelopes (it is too old)", "drawer-unsealed")
            VaultDrawer.open(sealed, acta, account.vault, known?.let { Acta.sealersOf(it) }, ns) { w -> Crypto.openWrap(w, keys) }
        }
    } catch (e: VaultError) {
        if (e.code == "scope") throw noTransport() else throw e
    }

    private fun noTransport() = VaultError("the vault did not give this device the transport drawer: it serves it to every device of the account from vaultd 0.202.0", "no-transport-permission")

    /** `notify`: whether this device receives request notifications. The vault records it and, to update itself, only asks for approval when some approver can actually find out (vaultd ≥ 0.145.0). `null` says nothing and changes nothing. */
    suspend fun approvals(notify: Boolean? = null): List<Approval> = approvalsWithNotices(notify).items

    /** The same list, plus the vault's notices (e.g. «I updated myself»): one question, both answers. */
    suspend fun approvalsWithNotices(notify: Boolean? = null): ApprovalsAnswer {
        val body = secrets(buildJsonObject { put("op", "approvals"); if (notify != null) put("notify", notify) })
        val items = (body["items"] as? JsonArray ?: JsonArray(emptyList())).mapNotNull { e -> (e as? JsonObject)?.let { approvalOf(it) } }
        return ApprovalsAnswer(items, VaultNotice.listFrom(body))
    }

    suspend fun approve(id: String) = answer("approve", id)
    suspend fun deny(id: String) = answer("deny", id)
    /** An INCIDENT (kind `incident`) is answered with block or deny (= ignore). Blocking keeps that device out of the vault and of every agent until the vault unblocks it (vaultd ≥ 0.142.0). */
    suspend fun block(id: String) = answer("block", id)

    private suspend fun answer(op: String, id: String) {
        val body = secrets(buildJsonObject { put("op", op); put("id", id) })
        if (body["ok"]?.jsonPrimitive?.booleanOrNull != true) throw VaultError("the vault did not confirm the $op", "not-confirmed")
    }

    suspend fun grants(): List<Grant> {
        val body = secrets(buildJsonObject { put("op", "grants") })
        return (body["items"] as? JsonArray ?: JsonArray(emptyList())).mapNotNull { e ->
            val o = e as? JsonObject ?: return@mapNotNull null
            Grant(
                id = o.str("id") ?: return@mapNotNull null, ns = o.str("ns") ?: "", deviceId = o.str("deviceId") ?: "",
                label = o.str("label") ?: "", exp = o.long("exp") ?: 0, uses = o.long("uses") ?: 0, ctx = openCtx(o).first,
            )
        }
    }

    suspend fun revokeGrant(id: String) {
        val body = secrets(buildJsonObject { put("op", "grant-revoke"); put("id", id) })
        if (body["ok"]?.jsonPrimitive?.booleanOrNull != true) throw VaultError("that approval was no longer active", "not-found")
    }

    private suspend fun approvalOf(o: JsonObject): Approval? {
        val (ctx, err) = openCtx(o)
        return Approval(
            id = o.str("id") ?: return null, ns = o.str("ns") ?: "", kind = o.str("kind") ?: "read",
            deviceId = o.str("deviceId") ?: "", label = o.str("label") ?: "", exp = o.long("exp") ?: 0,
            ctx = ctx, ctxError = err,
        )
    }

    /** The context comes sealed to MY encryption key; open it here. Not opening is said, never hidden. */
    private suspend fun openCtx(o: JsonObject): Pair<JsonObject?, String?> {
        (o["ctx"] as? JsonObject)?.let { return it to null }
        val wrap = o["ctxWrap"] as? JsonObject
        val env = o["ctxEnvelope"] as? JsonObject
        if (wrap != null && env != null) {
            return try { (json.parseToJsonElement(Crypto.openSealed(wrap, env, keys)) as JsonObject) to null }
            catch (e: Exception) { null to "cannot-open" }
        }
        if (o["ctxSealed"]?.jsonPrimitive?.booleanOrNull == false) return null to (o.str("ctxReason") ?: "not-sealed")
        return null to null
    }

    private fun JsonObject.str(k: String) = (this[k] as? JsonPrimitive)?.takeIf { it.isString }?.content
    private fun JsonObject.long(k: String) = (this[k] as? JsonPrimitive)?.longOrNull
}
