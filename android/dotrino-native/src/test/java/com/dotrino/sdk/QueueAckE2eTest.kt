package com.dotrino.sdk

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * THE QUEUE'S ACKNOWLEDGEMENT against a REAL proxy (websocket-proxy ≥ 1.16.0; dueño, 2026-12-15):
 * what comes from the queue stays in the proxy until it is acknowledged, and a connection that dies
 * holding it hands it to the next one.
 *
 *   (cd dotrino-proxy && PORT=4999 PROXY_DB_FILE=/tmp/qa.db node server.js) &
 *   DOTRINO_E2E_PROXY=ws://127.0.0.1:4999 ./gradlew :dotrino-native:testDebugUnitTest --tests '*QueueAckE2eTest'
 */
class QueueAckE2eTest {
    private fun url(): String {
        val u = System.getenv("DOTRINO_E2E_PROXY")
        assumeTrue("DOTRINO_E2E_PROXY not set: start a websocket-proxy to run this", u != null)
        return u!!
    }

    private suspend fun connect(url: String, keys: TestKeys): ProxyConnection =
        ProxyConnection(url, "messenger").also { it.connect(); it.identify(keys) }

    @Test fun whatDiesUnacknowledgedComesBack() = runBlocking {
        val url = url()
        val phone = TestKeys.fresh(); val friend = TestKeys.fresh()
        val sender = connect(url, friend)
        sender.sendByPubkey(phone.publickey, buildJsonObject { put("text", "hola") }, toApp = "messenger")
        delay(400)
        sender.close()

        // The app dies before keeping it: it holds the acknowledgement and never lets it go.
        val first = CompletableDeferred<ProxyConnection.Incoming>()
        val a = ProxyConnection(url, "messenger")
        a.connect()
        a.onMessage { inc -> inc.ack?.hold(); first.complete(inc) }
        a.identify(phone)
        val got = withTimeout(5_000) { first.await() }
        assertEquals("hola", got.payload["text"]!!.jsonPrimitive.content)
        assertNotNull("it came from the queue with its acknowledgement", got.ack)
        a.close()
        delay(400)

        // The next one gets it again, and this time it reaches the app (released after the listeners).
        val again = CompletableDeferred<ProxyConnection.Incoming>()
        val b = ProxyConnection(url, "messenger")
        b.connect()
        b.onMessage { inc -> again.complete(inc) }
        b.identify(phone)
        assertEquals("hola", withTimeout(5_000) { again.await() }.payload["text"]!!.jsonPrimitive.content)
        delay(400)   // the acknowledgement goes in a batch
        b.close()
        delay(400)

        // Acknowledged: gone.
        var none: ProxyConnection.Incoming? = null
        val c = ProxyConnection(url, "messenger")
        c.connect()
        c.onMessage { inc -> none = inc }
        c.identify(phone)
        delay(800)
        assertNull("an acknowledged message came back", none)
        c.close()
    }
}
