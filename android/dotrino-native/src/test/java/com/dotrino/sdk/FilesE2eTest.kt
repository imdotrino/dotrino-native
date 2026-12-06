package com.dotrino.sdk

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.security.MessageDigest
import java.security.PublicKey
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * VARIOS ARCHIVOS A LA VEZ, por un proxio de verdad (dueño, 2026-12-06: el messenger de Android se
 * atoraba cuando la terminal le mandaba varios videos). El pilar JS manda seis archivos de 5 MB,
 * tres a la vez por token y tres a la vez por pubkey; cada uno va en 7 partes y se cruzan.
 *
 * Cada uno tiene que llegar entero, y la llave del perfil se pide UNA vez por archivo. En el
 * messenger esa llave vive en la app Identidad ([RemoteKeys]) y cada petición es una llamada entre
 * apps: aquí cuesta 20 ms, para que pedirla por parte se note también en el tiempo.
 *
 *   node test-vectors/e2e-files.mjs /tmp/files.json
 *   DOTRINO_E2E_FILES=/tmp/files.json ./gradlew :dotrino-native:testDebugUnitTest --tests '*FilesE2eTest*'
 */
class FilesE2eTest {
    @Test fun sixBigFilesAtOnceArriveWholeWithOneKeyOpenEach() = runBlocking {
        val path = System.getenv("DOTRINO_E2E_FILES")
        assumeTrue("DOTRINO_E2E_FILES not set: start test-vectors/e2e-files.mjs to run this", path != null && File(path).exists())
        val f = Json.parseToJsonElement(File(path!!).readText()).jsonObject
        val inner = TestKeys.fromJwk(f.getValue("sign").jsonObject, f.getValue("enc").jsonObject)
        val agrees = AtomicInteger()
        val slow = object : DeviceKeys by inner {
            override suspend fun agree(peer: PublicKey): ByteArray { agrees.incrementAndGet(); delay(20); return inner.agree(peer) }
        }
        val s = SealedSession(listOf(f.getValue("proxyUrl").jsonPrimitive.content), Profile.of(slow), "messenger")
        val got = ConcurrentHashMap<String, String>()
        val all = CompletableDeferred<Unit>()
        s.onMessage { m ->
            val file = m.payload["file"]?.jsonObject ?: return@onMessage
            val bytes = Crypto.fromB64(file.getValue("data").jsonPrimitive.content)
            got[file.getValue("name").jsonPrimitive.content] = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
            if (got.size >= 6) all.complete(Unit)
        }
        try {
            s.start()
            assert(s.awaitOnline()) { "phone offline: ${s.status}" }
            s.whoIs(f.getValue("jsToken").jsonPrimitive.content)   // el saludo: dice que entiende binario y partes
            val sentFile = File("$path.sent")
            val t0 = System.currentTimeMillis()
            withTimeout(60_000) { while (!sentFile.exists()) delay(100) }
            val sent = Json.parseToJsonElement(sentFile.readText()).jsonObject
            assertNull("the JS could not send: ${sent["error"]}", sent["error"])
            withTimeout(60_000) { all.await() }
            println("FilesE2eTest: 6 files in ${System.currentTimeMillis() - t0} ms, ${agrees.get()} key opens")
            val want = sent.getValue("files").jsonObject.mapValues { it.value.jsonPrimitive.content }
            assertEquals("every file arrives whole", want, got.toMap())
            assertEquals("one key open per file, not one per part", 6, agrees.get())
        } finally {
            s.close()
            File(path).delete()
        }
    }
}
