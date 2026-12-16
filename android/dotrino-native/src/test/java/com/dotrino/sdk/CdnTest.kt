package com.dotrino.sdk

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The account's CDN (`@dotrino/proxy-client` docs/cdn-de-la-cuenta.md): the fingerprint of a wire
 * has to be the same in JS, Kotlin and Swift, or a device says it lacks what it already has.
 * Vectors: `wireHash` of `@dotrino/proxy-client` 0.66.0.
 */
class CdnTest {
    @Test fun textFingerprintIsTheJsOne() =
        assertEquals("e5d7a959934d77bd6ca3c16ec1c548b2", ProxyConnection.cdnHash("{\"t\":\"x\"}"))

    @Test fun bytesFingerprintIsTheJsOne() =
        assertEquals("a7886f080d29f991b24c56a3f7e64190", ProxyConnection.cdnHash(byteArrayOf(1, 2, 3)))

    /** `encKeyId` of `@dotrino/identity` (= `wrapKeyOf` of proxy-client 0.67.0) for this key. */
    private val key = "{\"kty\":\"EC\",\"crv\":\"P-256\",\"x\":\"f83OJ3D2xF1Bg8vub9tLe1gHMzV76e8Tus9uPHvRVEU\",\"y\":\"x_FEzRu9m36HLN_tue659LNpXW6pCyStikYjKIWI5a0\"}"

    @Test fun wrapKeyIsTheIdentityOne() = assertEquals("a0a232c2f194a535", Cdn.wrapKeyOf(key))

    @Test fun sealedForReadsTheWrap() {
        val env = "{\"app\":\"messenger\",\"sealed\":{\"v\":2,\"iv\":\"i\",\"ct\":\"c\",\"wrap\":{\"a0a232c2f194a535\":{}}},\"from\":\"x\"}"
        assertEquals(setOf("a0a232c2f194a535"), Cdn.sealedFor(env))
        assertEquals(null, Cdn.sealedFor("{\"v\":1,\"sealed\":{\"ct\":\"x\",\"epk\":{}}}"))
        assertEquals(null, Cdn.sealedFor("not json"))
    }

    @Test fun storeKeepsListsAndForgets() {
        val st = Cdn.Store()
        val to = Cdn.recipientKey(key)
        st.put(Cdn.Kept("h1", to, "messenger", System.currentTimeMillis(), "w", null, "PK-ANA"))
        assertEquals(listOf("h1"), st.list(to, "messenger"))
        assertEquals(listOf("h1"), st.list(to, null))
        assertEquals(emptyList<String>(), st.list(to, "chess"))
        assertEquals("PK-ANA", st.get(to, "h1")?.from)
        st.drop(to, listOf("h1"))
        assertEquals(null, st.get(to, "h1"))
    }

    // ON DISK (dueño, 2026-12-15: «al menos entre los miembros del acta»): what the phone keeps for
    // its account's other devices survives closing the app.
    @Test fun storeOnDiskSurvivesAndForgets() {
        val dir = java.nio.file.Files.createTempDirectory("cdn").toFile()
        try {
            val to = Cdn.recipientKey("PK-TABLET")
            val now = System.currentTimeMillis()
            Cdn.Store(dir = dir).apply {
                put(Cdn.Kept("h1", to, "messenger", now, "{\"sealed\":1}", null, "PK-ANA"))
                put(Cdn.Kept("h2", to, "messenger", now, null, byteArrayOf(1, 2, 3), "PK-ANA"))
                put(Cdn.Kept("old", to, "messenger", now - Cdn.KEEP_MS - 1, "x", null, "PK-ANA"))
            }
            val again = Cdn.Store(dir = dir)
            assertEquals(listOf("h1", "h2"), again.list(to, "messenger").sorted())
            assertEquals("{\"sealed\":1}", again.get(to, "h1")?.text)
            assertEquals(listOf<Byte>(1, 2, 3), again.get(to, "h2")?.bytes?.toList())
            again.drop(to, listOf("h1"))
            assertEquals(listOf("h2"), Cdn.Store(dir = dir).list(to, null))
            assertEquals(1, dir.listFiles { f -> f.name.endsWith(".json") }!!.size)
        } finally { dir.deleteRecursively() }
    }
}
