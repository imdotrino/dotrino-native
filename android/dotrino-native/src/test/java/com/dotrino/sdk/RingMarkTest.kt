package com.dotrino.sdk

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The mark of a ring: what is inside, who can have made it, and what shows from outside. */
class RingMarkTest {
    private val now = 1_798_000_000_000L
    private fun msg(id: String = "m-1", chat: String = "", ts: Long = now) = RingMark(RingMark.Kind.MESSAGE, chat, id, ts)
    private fun actaOf(vararg devices: Pair<TestKeys, String>) = buildJsonObject {
        put("members", buildJsonArray { devices.forEach { (k, l) -> add(buildJsonObject { put("pub", k.publickey); put("encPub", k.encPub); put("label", l) }) } })
    }
    private suspend fun ring(m: RingMark, from: Profile, to: Profile) = RingMark.seal(m, from, to.encPub).toString()

    @Test fun theVectorOfTheReferenceOpens() = runBlocking<Unit> {
        val v = Json.parseToJsonElement(javaClass.classLoader!!.getResource("ring-mark.json")!!.readText()).jsonObject
        fun s(k: String) = v.getValue(k).jsonPrimitive.content
        val me = Profile.of(TestKeys.withEnc(v.getValue("recipient").jsonObject))
        val (mark, from) = RingMark.open(s("sealed"), me)!!
        assertEquals(RingMark(RingMark.Kind.MESSAGE, "wa:1", "m-42", now), mark)
        assertTrue(Delegation.samePubkey(from, v.getValue("sender").jsonObject.toString()))
        assertNull("sealed by Eve in Ana's name", RingMark.open(s("forged"), me))
    }

    @Test fun nothingInsideShowsAndTwoSendsDoNotLookAlike() = runBlocking<Unit> {
        val ana = Profile.of(TestKeys.fresh()); val me = Profile.of(TestKeys.fresh())
        val all = listOf(msg(), msg("\\".repeat(64), "\"".repeat(64)), RingMark(RingMark.Kind.REQUEST, ts = now), RingMark(RingMark.Kind.NONE, ts = now)).map { ring(it, ana, me) }
        assertEquals("one size", 1, all.map { it.length }.toSet().size)
        assertTrue(all[0].length <= RingMark.SEALED_MAX)
        val x = Json.parseToJsonElement(ana.encPub).jsonObject.getValue("x").jsonPrimitive.content
        for (s in listOf("m-1", "msg", x, Profile.encKeyId(me.encPub))) assertFalse(s, all[0].contains(s))
        val a = Json.parseToJsonElement(ring(msg(), ana, me)).jsonObject; val b = Json.parseToJsonElement(ring(msg(), ana, me)).jsonObject
        for ((part, field) in listOf("wrap" to "epk", "wrap" to "ct", "envelope" to "iv", "envelope" to "ct"))
            assertNotEquals("$part.$field", (a[part] as JsonObject)[field], (b[part] as JsonObject)[field])
    }

    @Test fun aContactIsNamedByMyBookAndAStrangerIsNot() = runBlocking<Unit> {
        val anaKeys = TestKeys.fresh(); val ana = Profile.of(anaKeys); val eve = Profile.of(TestKeys.fresh()); val me = Profile.of(TestKeys.fresh())
        val book = PeerBook(PeerBook.MemoryStorage(), me).also { it.addContact(ana.publickey, "Ana", anaKeys.encPub) }
        assertEquals(RingMark.Reading.Message(ana.publickey, null, "m-1", "Ana"), RingMark.read(ring(msg(), ana, me), me, book, now))
        assertEquals(RingMark.Reading.Unmarked("unknown-sender"), RingMark.read(ring(msg(), eve, me), me, book, now))
        assertEquals("a stranger cannot silence a ring", RingMark.Reading.Unmarked("unknown-sender"), RingMark.read(ring(RingMark(RingMark.Kind.NONE, ts = now), eve, me), me, book, now))
        assertEquals("only my devices speak for others", RingMark.Reading.Unmarked("not-my-device"), RingMark.read(ring(msg(chat = "wa:1"), ana, me), me, book, now))
        assertEquals(RingMark.Reading.Unmarked("not-my-device"), RingMark.read(ring(RingMark(RingMark.Kind.SEEN, message = "m-1", ts = now), ana, me), me, book, now))
        assertEquals(RingMark.Reading.Request, RingMark.read(ring(RingMark(RingMark.Kind.REQUEST, ts = now), eve, me), me, book, now))
        assertEquals(RingMark.Reading.Unmarked("old"), RingMark.read(ring(msg(ts = now - RingMark.MAX_AGE_MS - 1), ana, me), me, book, now))
        assertEquals(RingMark.Reading.Unmarked("no-mark"), RingMark.read(null, me, book, now))
        assertEquals("another account's", RingMark.Reading.Unmarked("not-opened"), RingMark.read(ring(msg(), ana, eve), me, book, now))
        book.setBlocked(ana.publickey, true)
        assertEquals(RingMark.Reading.Silent, RingMark.read(ring(msg(), ana, me), me, book, now))
    }

    @Test fun aDeviceOfMineSpeaksForTheChatsItCarries() = runBlocking<Unit> {
        val meKeys = TestKeys.fresh(); val agentKeys = TestKeys.fresh()
        val me = Profile.of(meKeys, actaOf(meKeys to "Teléfono", agentKeys to "whatsapp")); val agent = Profile.of(agentKeys)
        val book = PeerBook(PeerBook.MemoryStorage(), me)
        assertEquals(RingMark.Reading.Message(agent.publickey, "wa:1", "m-1", "whatsapp"), RingMark.read(ring(msg(chat = "wa:1"), agent, me), me, book, now))
        assertEquals(RingMark.Reading.Silent, RingMark.read(ring(RingMark(RingMark.Kind.NONE, ts = now), agent, me), me, book, now))
        assertEquals(RingMark.Reading.Seen("m-1"), RingMark.read(ring(RingMark(RingMark.Kind.SEEN, message = "m-1", ts = now), agent, me), me, book, now))
    }

    @Test fun whatEachMessageDeserves() {
        fun of(text: String) = RingMark.of(Json.parseToJsonElement(text).jsonObject, now)
        assertEquals(msg("a"), of("""{"type":"DM","mid":"a","text":"hola"}"""))
        assertEquals(msg("a", "wa:1"), of("""{"type":"DM","mid":"a","chat":{"id":"wa:1","title":"Ana"}}"""))
        assertNull("an id that cannot travel: no mark", of("""{"type":"DM","mid":"with spaces"}"""))
        assertNull(of("""{"type":"DM"}"""))
        assertEquals(RingMark.Kind.REQUEST, of("""{"type":"CONTACT_REQUEST"}""")!!.kind)
        for (t in listOf("DM_ACK", "DM_COPY", "DM_READ", "HELLO", "CONTACT_ACCEPT", "FILE_ASK")) assertEquals(t, RingMark.Kind.NONE, of("""{"type":"$t"}""")!!.kind)
    }

    @Test fun theLedgerRemembersWhatIsMissingAndWhatWasSaid() {
        var t = now
        val kv = MemoryKv(); val l = RingLedger(kv) { t }
        l.expect("ana", "m-1"); l.announced("ana", "m-1"); l.expect("ana", "m-1")
        val again = RingLedger(kv) { t }   // the process died in between
        assertEquals(listOf("m-1"), again.waiting("ana")); assertTrue(again.wasAnnounced("ana", "m-1")); assertFalse(again.wasAnnounced("beto", "m-1"))
        again.arrived("ana", "m-1")
        assertTrue(l.waiting("ana").isEmpty()); assertTrue(l.hasArrived("ana", "m-1"))
        l.expect("ana", "m-1")
        assertTrue("a repeated mark does not bring it back", l.waiting("ana").isEmpty())
        l.expect("ana", "m-2"); t += RingMark.MAX_AGE_MS
        assertTrue(l.waiting("ana").isEmpty())
        repeat(RingLedger.MAX + 50) { l.expect("ana", "x-$it") }
        assertEquals(RingLedger.MAX, l.waiting("ana").size)
    }
}

/** What each ring does. The first ones are the ghosts of 2026-12-24: notices with neither chat nor profile. */
class RingFlowTest {
    private class Phone(val reading: RingMark.Reading, var canFetch: Boolean = true, var got: RingWait.Result? = RingWait.Result.UNKNOWN) : RingFlow.Port {
        val did = mutableListOf<String>()
        var state = RingFlow.State.MISSING
        var onFetch: () -> Unit = {}
        var arriving: String? = null
        var front: String? = null
        val said = mutableSetOf<String>()
        override suspend fun read() = reading
        override fun chatKey(m: RingMark.Reading.Message) = m.from + (m.chat?.let { "#$it" } ?: "")
        override suspend fun state(chat: String, id: String) = state
        override fun onScreen(chat: String) = front == chat
        override fun wasTold(chat: String, id: String) = id in said
        override suspend fun announce(chat: String, m: RingMark.Reading.Message) { did += "announce $chat" }
        override suspend fun announceArrived(chat: String, id: String) { did += "text $chat" }
        override suspend fun announceMissing(chat: String, m: RingMark.Reading.Message) { did += "missing $chat" }
        override suspend fun announceRequest() { did += "request" }
        override suspend fun withdraw(chat: String) { did += "withdraw $chat" }
        override suspend fun seen(id: String) { did += "seen $id" }
        override suspend fun canFetch() = canFetch
        override suspend fun fetch(): RingWait.Result? { did += "fetch"; onFetch(); return got }
        override suspend fun announceArriving() = arriving?.also { did += "arriving $it" }
        fun run() = runBlocking { RingFlow(this@Phone).run() }
    }
    private val old = RingMark.Reading.Unmarked("no-mark")
    private val ana = RingMark.Reading.Message("ana", null, "m-1", "Ana")

    // ---------- with no mark ----------

    @Test fun nothingArrivedAfterReconnectingLeavesNoNoticeAndIsTriedAgain() {
        val p = Phone(old, got = RingWait.Result.UNKNOWN)
        assertEquals(RingFlow.Outcome.RETRY, p.run()); assertEquals(listOf("fetch"), p.did)
    }

    @Test fun runningOutOfTimeLeavesNoNoticeAndIsTriedAgain() {
        val p = Phone(old, got = null)
        assertEquals(RingFlow.Outcome.RETRY, p.run()); assertEquals(listOf("fetch"), p.did)
    }

    @Test fun anotherProfileOnScreenLeavesNoNoticeAndIsTriedAgain() {
        val p = Phone(old, canFetch = false)
        assertEquals(RingFlow.Outcome.RETRY, p.run()); assertTrue(p.did.isEmpty())
    }

    @Test fun anAckThatRangLeavesNothingAndIsNotTriedAgain() {
        val p = Phone(old, got = RingWait.Result.NOTHING)
        assertEquals(RingFlow.Outcome.DONE, p.run()); assertEquals(listOf("fetch"), p.did)
    }

    @Test fun aFileStillComingDownSaysWhoSendsIt() {
        val p = Phone(old, got = null).apply { arriving = "ana" }
        assertEquals(RingFlow.Outcome.RETRY, p.run()); assertEquals(listOf("fetch", "arriving ana"), p.did)
    }

    // ---------- with a mark ----------

    @Test fun theChatIsSaidBeforeTheNetworkAndTheMessageReplacesIt() {
        val p = Phone(ana, got = RingWait.Result.SHOWN).apply { onFetch = { state = RingFlow.State.UNREAD } }
        assertEquals(RingFlow.Outcome.DONE, p.run()); assertEquals(listOf("announce ana", "fetch", "text ana"), p.did)
    }

    @Test fun aRingForWhatAlreadyArrivedLiveSaysNothingAgain() {
        val p = Phone(ana).apply { state = RingFlow.State.UNREAD; said += "m-1" }
        assertEquals(RingFlow.Outcome.DONE, p.run()); assertTrue(p.did.isEmpty())
    }

    @Test fun aMarkedMessageThatDoesNotComeKeepsItsNoticeAndIsTriedAgain() {
        for (got in listOf(null, RingWait.Result.UNKNOWN, RingWait.Result.NOTHING, RingWait.Result.SHOWN)) {
            val p = Phone(ana, got = got)
            assertEquals("$got", RingFlow.Outcome.RETRY, p.run()); assertEquals(listOf("announce ana", "fetch", "missing ana"), p.did)
        }
    }

    @Test fun anotherProfileOnScreenStillSaysTheChat() {
        val p = Phone(RingMark.Reading.Message("agent", "wa:1", "m-1", "whatsapp"), canFetch = false)
        assertEquals(RingFlow.Outcome.RETRY, p.run()); assertEquals(listOf("announce agent#wa:1"), p.did)
    }

    @Test fun whatIsNotForAnnouncingDoesNotEvenWakeTheApp() {
        val p = Phone(RingMark.Reading.Silent)
        assertEquals(RingFlow.Outcome.DONE, p.run()); assertTrue(p.did.isEmpty())
    }

    @Test fun readOnAnotherDeviceWithdrawsTheNotice() {
        val p = Phone(RingMark.Reading.Seen("m-1"))
        assertEquals(RingFlow.Outcome.DONE, p.run()); assertEquals(listOf("seen m-1"), p.did)
        val q = Phone(ana).apply { state = RingFlow.State.READ }
        assertEquals(RingFlow.Outcome.DONE, q.run()); assertEquals(listOf("withdraw ana"), q.did)
        val r = Phone(ana, got = RingWait.Result.NOTHING).apply { onFetch = { state = RingFlow.State.READ } }
        assertEquals(RingFlow.Outcome.DONE, r.run()); assertEquals(listOf("announce ana", "fetch", "withdraw ana"), r.did)
    }

    @Test fun theChatInFrontOfThePersonIsNotAnnounced() {
        val p = Phone(ana, got = RingWait.Result.SHOWN).apply { front = "ana"; onFetch = { state = RingFlow.State.READ } }
        assertEquals(RingFlow.Outcome.DONE, p.run()); assertEquals(listOf("fetch", "withdraw ana"), p.did)
    }

    @Test fun aRequestIsSaidWhenItArrivesOrWhenItCannotBeLookedAt() {
        val here = Phone(RingMark.Reading.Request, got = RingWait.Result.SHOWN)
        assertEquals(RingFlow.Outcome.DONE, here.run()); assertEquals(listOf("fetch"), here.did)
        val fake = Phone(RingMark.Reading.Request, got = RingWait.Result.NOTHING)
        assertEquals(RingFlow.Outcome.DONE, fake.run()); assertEquals("a false one says nothing", listOf("fetch"), fake.did)
        val other = Phone(RingMark.Reading.Request, canFetch = false)
        assertEquals(RingFlow.Outcome.DONE, other.run()); assertEquals(listOf("request"), other.did)
    }
}
