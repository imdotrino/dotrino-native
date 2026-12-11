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
}
