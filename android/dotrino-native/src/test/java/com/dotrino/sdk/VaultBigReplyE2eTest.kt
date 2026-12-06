package com.dotrino.sdk

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * A BIG ANSWER FROM THE VAULT (more than 512 K: it comes in parts) is rejoined and read. Until
 * 0.54.1 every part was dropped and the sync ended in «the vault did not reply» with the vault up
 * (Songbook with 306 songs on Seyacat's tablet, 2026-12-05). Only with `DOTRINO_E2E_STORE` from
 * `E2E_BIG=1 node test-vectors/e2e-store.mjs`.
 */
class VaultBigReplyE2eTest {
    @Test fun aBigThreadComesInPartsAndArrivesWhole() = runBlocking {
        val path = System.getenv("DOTRINO_E2E_STORE")
        assumeTrue("run E2E_BIG=1 test-vectors/e2e-store.mjs and set DOTRINO_E2E_STORE", path != null)
        val f = Json.parseToJsonElement(File(path!!).readText()).jsonObject
        val big = f["big"]?.jsonPrimitive?.content
        assumeTrue("the vault was seeded without E2E_BIG", big != null)
        val base = TestKeys.fromJwk(f.getValue("privateJwk").jsonObject, f.getValue("encPrivateJwk").jsonObject)
        val pub = f.getValue("publickey").jsonPrimitive.content
        val keys = object : DeviceKeys by base { override val publickey = pub }
        val link = Profile.VaultLink(f.getValue("vault").jsonPrimitive.content, f.getValue("proxyUrl").jsonPrimitive.content, f.getValue("cert").jsonObject, f.getValue("deviceId").jsonPrimitive.content)
        val phone = VaultBackup.MemoryThreads()
        VaultBackup(Profile.of(keys, f.getValue("acta").jsonObject, link), phone) { k -> k == big }.sync()
        assertEquals(400, phone.t.list(big!!).size)
    }
}
