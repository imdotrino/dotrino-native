package com.dotrino.sdk

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * A DRAWER THIS DEVICE MAY READ, as the vault serves it: today `transport`, given out by the
 * permission of the same name. The port of `openDrawer` / `verifyResponder` of
 * `@dotrino/vault/drawer` and `sealKeyAt` of `@dotrino/identity/acta`: the same checks a
 * service makes.
 */
object VaultDrawer {
    class DrawerError(message: String, val code: String) : Exception(message)

    private fun str(o: JsonObject?, k: String) = (o?.get(k) as? JsonPrimitive)?.takeIf { it.isString }?.content
    private fun num(o: JsonObject?, k: String) = (o?.get(k) as? JsonPrimitive)?.longOrNull

    /**
     * `sealKeyAt`: the key that signed envelopes when the record was at [seq]. With [vault], the
     * sealing key of THAT vault (it must still be allowed to seal). Null if there was none, or if
     * [seq] is from the future.
     */
    fun sealKeyAt(acta: JsonObject?, seq: Long?, vault: String? = null): String? {
        if (acta == null || seq == null || seq < 1 || seq > (num(acta, "seq") ?: 0)) return null
        val sealKeys = (acta["sealKeys"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
        if (vault != null) {
            val m = (acta["members"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
                .firstOrNull { str(it, "pub")?.let { p -> Delegation.samePubkey(p, vault) } == true } ?: return null
            val pub = str(m, "pub")!!
            if (!Acta.memberCan(acta, pub, "sealer")) return null
            val sealPub = str(m, "sealPub")
            if (sealPub != null && seq >= (num(m, "sealSince") ?: Long.MAX_VALUE)) return sealPub
            for (k in sealKeys) {
                val by = str(k, "by") ?: continue
                if (Delegation.samePubkey(by, pub) && seq >= (num(k, "from") ?: Long.MAX_VALUE) && seq <= (num(k, "to") ?: -1)) return str(k, "pub")
            }
            return null
        }
        val sealPub = str(acta, "sealPub")
        if (sealPub != null && seq >= (num(acta, "sealSince") ?: Long.MAX_VALUE)) return sealPub
        for (k in sealKeys) if (str(k, "by") == null && seq >= (num(k, "from") ?: Long.MAX_VALUE) && seq <= (num(k, "to") ?: -1)) return str(k, "pub")
        return null
    }

    /**
     * WHO ANSWERED, AND MAY IT? The record says which key signs what: the record has to be sealed
     * by the master this device knows (or a sealer the last accepted record named), it never goes
     * back, and the body's signature checks out against the sealing key the record names for
     * that `seq` — or, from a replica (`seal.by`), against a member with `replica`, and only for a
     * device that already knows the account. The sealer chain of a vault this device has not
     * seen is not fetched here: that answer is refused (`unknown-sealer`).
     */
    fun verifyResponder(body: JsonObject, seal: JsonObject?, acta: JsonObject?, master: String, knownSeq: Long?, knownSealers: List<String>?) {
        val sig = str(seal, "sig") ?: throw DrawerError("the reply carries no sealing signature: this vault is too old to serve (update it)", "no-seal")
        if (acta == null) throw DrawerError("the reply carries no record: cannot tell which key was allowed to sign it", "no-record")
        val sealedBy = str(acta, "sealedBy")
        val known = sealedBy != null && (Delegation.samePubkey(sealedBy, master) || knownSealers.orEmpty().any { Delegation.samePubkey(it, sealedBy) })
        if (!known) throw DrawerError("the record was not sealed by a vault this device knows: refusing the reply", "unknown-sealer")
        Acta.verify(acta)?.let { throw DrawerError("the record does not verify ($it)", "bad-record") }
        val seq = num(acta, "seq")
        if (knownSeq != null && seq != null && seq < knownSeq) throw DrawerError("the record went backwards (#$seq after #$knownSeq): refusing the reply", "stale-record")
        val by = str(seal, "by")
        if (by != null) {
            if (knownSeq == null) throw DrawerError("a replica answered, and this device has never seen the account: ask the vault itself the first time", "replica-unknown-account")
            if (!Acta.memberCan(acta, by, "replica")) throw DrawerError("the reply comes from a device the record does not allow to serve as a replica", "not-replica")
            if (!Crypto.verify(by, body, sig)) throw DrawerError("the replica signature does not check out", "bad-signature")
            return
        }
        val sealSeq = num(seal, "seq") ?: throw DrawerError("the reply carries no sealing signature: this vault is too old to serve (update it)", "no-seal")
        val pub = sealKeyAt(acta, sealSeq, str(seal, "vault")) ?: throw DrawerError("the record names no sealing key for #$sealSeq", "no-seal-key")
        if (!Crypto.verify(pub, body, sig)) throw DrawerError("the reply signature does not check out against the key the record names", "bad-signature")
    }

    /**
     * `openDrawer`: every value of the served bundle, opened with this device's encryption key.
     * One key per generation (the bundle brings every wrapping for this device); each envelope's
     * signature is checked against the sealing key the record names. A value in the clear, or one
     * this device has no wrapping for, stops it with a code: neither is fixed by retrying.
     */
    suspend fun open(sealed: JsonObject, acta: JsonObject?, master: String, sealers: List<String>?, ns: String, openWrap: suspend (JsonObject) -> String): Map<String, String> {
        val byGen = mapOf("ns" to HashMap<Long, JsonObject>(), "dev" to HashMap<Long, JsonObject>())
        fun add(which: String, info: JsonObject?) { val w = info?.get("wrap") as? JsonObject ?: return; byGen.getValue(which)[num(info, "gen") ?: 0] = w }
        add("ns", sealed["ns"] as? JsonObject); add("dev", sealed["dev"] as? JsonObject)
        val wraps = sealed["wraps"] as? JsonObject
        for (which in listOf("ns", "dev")) for (i in (wraps?.get(which) as? JsonArray).orEmpty()) add(which, i as? JsonObject)
        val opened = mapOf("ns" to HashMap<Long, String>(), "dev" to HashMap<Long, String>())
        suspend fun cekFrom(which: String, gen: Long): String? {
            opened.getValue(which)[gen]?.let { return it }
            val m = byGen.getValue(which)
            val wrap = m[gen] ?: (if (m.size == 1) m.values.first() else null) ?: return null
            return openWrap(wrap).also { opened.getValue(which)[gen] = it }
        }
        // The envelopes' provenance: only against a record sealed by a vault this device knows.
        val sealedBy = str(acta, "sealedBy")
        val checkable = acta != null && sealedBy != null &&
            (Delegation.samePubkey(sealedBy, master) || sealers.orEmpty().any { Delegation.samePubkey(it, sealedBy) }) && Acta.verify(acta) == null
        val out = LinkedHashMap<String, String>()
        for ((key, el) in (sealed["entries"] as? JsonObject).orEmpty()) {
            val e = el as? JsonObject ?: continue
            val env = e["e"] as? JsonObject
            if (env == null) {
                if (str(e, "v") == null) throw DrawerError("$key: the entry has no envelope", "bad-entry")
                throw DrawerError("$key arrived in the clear: since 2026-09-02 every variable travels sealed — rewrite it in the vault (dotrino-vault unlock, then secret set $ns $key …) or remove it", "plaintext-var")
            }
            val ownerRaw = str(e, "owner")
            val owner = ownerRaw.orEmpty()
            val which = if (owner.startsWith("dev:")) "dev" else "ns"
            val gen = num(e, "gen") ?: num(env, "gen") ?: 0
            val seal = e["seal"] as? JsonObject
            if (checkable && seal != null && str(seal, "sig") != null) {
                val pub = sealKeyAt(acta, num(seal, "seq"), str(seal, "vault"))
                    ?: throw DrawerError("$key: the record has no sealing key for #${num(seal, "seq")} (the envelope claims a record that does not exist)", "no-seal-key")
                val data = buildJsonObject { if (ownerRaw != null) put("owner", ownerRaw); put("key", key); put("gen", gen); put("iv", str(env, "iv")); put("ct", str(env, "ct")) }
                if (!Crypto.verify(pub, data, str(seal, "sig")!!)) throw DrawerError("$key: the envelope signature does not check out — it did not come from this vault", "bad-envelope")
            }
            val cek = cekFrom(which, gen)
                ?: throw DrawerError("no key to open $key: this device has no wrapping in its drawer — open the vault (dotrino-vault unlock) so it hands it the key", "no-wrapping")
            out[key] = Crypto.decryptWithCek(cek, env)
        }
        return out
    }
}
