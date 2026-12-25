package com.dotrino.sdk

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * THE MARK OF A RING (dueño, 2026-12-24: «la notificación debería llegar con algo para que la app lo
 * marque antes de buscarlo en la red»). Whoever sends puts it next to the message, the proxy copies it
 * into the ring as its sealed subject without being able to open it, and the phone opens it with no
 * network: which chat, which message, and whether it is something to announce at all.
 *
 * Two layers: inside, the identity's envelope, which proves WHO sent it; outside, the subject of a
 * ring as the vault makes it ([VaultRing]), with an ephemeral key, so that neither Google nor the
 * proxy see from whom or for whom. Always the same size, and different on every send.
 */
data class RingMark(val kind: Kind, val chat: String = "", val message: String = "", val ts: Long = System.currentTimeMillis()) {
    enum class Kind(val wire: String) {
        MESSAGE("msg"), REQUEST("req"),
        /** Nothing to announce: an ack, a copy between my devices. */
        NONE("none"),
        /** Read already on another device of mine: its notice goes. */
        SEEN("seen"),
    }

    companion object {
        /** The plaintext, always this many bytes. */
        const val PAD = 352
        /** The most the proxy copies into a ring (`RING_SEALED_MAX`). */
        const val SEALED_MAX = 2048
        const val MAX_AGE_MS = 48 * 60 * 60 * 1000L
        const val MAX_AHEAD_MS = 10 * 60 * 1000L
        private val TEXT = Regex("^[\\x21-\\x7e]{1,64}$")
        private val json = Json { ignoreUnknownKeys = true }

        private fun JsonObject.str(k: String) = (this[k] as? JsonPrimitive)?.takeIf { it.isString }?.content

        /** What the messages of the friends' protocol and the messenger deserve; null = no mark (an id that cannot travel). */
        fun of(payload: JsonObject, now: Long = System.currentTimeMillis()): RingMark? = when (payload.str("type")) {
            "DM" -> {
                val mid = payload.str("mid") ?: ""
                val chat = if (payload["chat"] == null) "" else (payload["chat"] as? JsonObject)?.str("id") ?: return null
                if (!TEXT.matches(mid) || (chat.isNotEmpty() && !TEXT.matches(chat))) null else RingMark(Kind.MESSAGE, chat, mid, now)
            }
            Friends.REQUEST -> RingMark(Kind.REQUEST, ts = now)
            else -> RingMark(Kind.NONE, ts = now)
        }

        internal fun decode(text: String): RingMark? {
            val o = json.parseToJsonElement(text) as? JsonObject ?: return null
            if ((o["v"] as? JsonPrimitive)?.intOrNull != 1) return null
            val kind = Kind.entries.firstOrNull { it.wire == o.str("k") } ?: return null
            val chat = o.str("c") ?: return null; val message = o.str("m") ?: return null
            if (chat.isNotEmpty() && !TEXT.matches(chat)) return null
            if (message.isNotEmpty() && !TEXT.matches(message)) return null
            if ((kind == Kind.MESSAGE || kind == Kind.SEEN) && message.isEmpty()) return null
            return RingMark(kind, chat, message, (o["t"] as? JsonPrimitive)?.longOrNull ?: return null)
        }

        /** The `ring` of `sendByPubkey`: [mark] sealed by [from] to ONE device. */
        suspend fun seal(mark: RingMark, from: Profile, recipientEncPub: String): JsonObject {
            val sealed = from.encrypt(listOf(recipientEncPub), mark.padded())
            val me = json.parseToJsonElement(from.encPub) as JsonObject
            val inner = buildJsonObject { put("from", me.str("x")!! + "." + me.str("y")!!); put("sealed", sealed) }
            val cek = Crypto.makeContentKey()
            return buildJsonObject { put("wrap", Crypto.wrapForMember(cek, recipientEncPub)); put("envelope", Crypto.encryptWithCek(cek, 0, inner.toString())) }
        }

        /** The mark and the encryption key that proves who made it. Null: not for [me], not a mark, or tampered with. */
        suspend fun open(sealed: String, me: Profile): Pair<RingMark, String>? {
            if (sealed.length > SEALED_MAX) return null
            return try {
                val inner = VaultRing.open(sealed, me.deviceKeys) ?: return null
                val xy = inner.str("from")?.split('.')?.takeIf { it.size == 2 } ?: return null
                val from = buildJsonObject { put("kty", "EC"); put("crv", "P-256"); put("x", xy[0]); put("y", xy[1]) }.toString()
                val mark = decode(me.decrypt(from, inner["sealed"] as? JsonObject ?: return null)) ?: return null
                mark to from
            } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { null }
        }

        /**
         * What the ring says, once checked WHO says it. The name a notice shows comes from the address
         * book or the record, never from the mark: a forged one speaks for nobody.
         */
        suspend fun read(sealed: String?, me: Profile, peers: PeerBook, now: Long = System.currentTimeMillis()): Reading {
            if (sealed.isNullOrEmpty()) return Reading.Unmarked("no-mark")
            val (mark, encPub) = open(sealed, me) ?: return Reading.Unmarked("not-opened")
            if (now - mark.ts > MAX_AGE_MS || mark.ts - now > MAX_AHEAD_MS) return Reading.Unmarked("old")
            val own = Friends.ownDevicesOf(me.acta, me.publickey).firstOrNull { Delegation.samePubkey(it.encPub, encPub) }
            val peer = if (own == null) peers.sealedBy(encPub) else null
            if ((peer?.get("blocked") as? JsonPrimitive)?.content == "true") return Reading.Silent
            val contact = peer?.takeIf { (it["isContact"] as? JsonPrimitive)?.content == "true" }?.str("publickey")
            val from = own?.pub ?: contact
            return when (mark.kind) {
                Kind.REQUEST -> if (from != null) Reading.Unmarked("already-a-contact") else Reading.Request
                Kind.NONE -> if (from != null) Reading.Silent else Reading.Unmarked("unknown-sender")
                Kind.SEEN -> if (own != null) Reading.Seen(mark.message) else Reading.Unmarked("not-my-device")
                Kind.MESSAGE -> when {
                    from == null -> Reading.Unmarked("unknown-sender")
                    mark.chat.isNotEmpty() && own == null -> Reading.Unmarked("not-my-device")
                    else -> Reading.Message(from, mark.chat.ifEmpty { null }, mark.message, own?.let { it.label ?: it.pub.take(8) } ?: peer?.str("nickname") ?: "")
                }
            }
        }
    }

    internal fun padded(): String {
        fun text(p: String) = buildJsonObject { put("v", 1); put("k", kind.wire); put("c", chat); put("m", message); put("t", ts); put("p", p) }.toString()
        val room = PAD - text("").toByteArray(Charsets.UTF_8).size
        require(room >= 0) { "ring mark: too long" }
        return text(" ".repeat(room))
    }

    sealed interface Reading {
        /** Nothing it can trust: the queue is read, as with a sender from before the marks. */
        data class Unmarked(val why: String) : Reading
        data object Silent : Reading
        data class Seen(val message: String) : Reading
        data object Request : Reading
        /** [from]: the contact, or my device. [chat]: whom that device of mine speaks for. [name]: as I have them. */
        data class Message(val from: String, val chat: String?, val message: String, val name: String) : Reading
    }
}

/**
 * WHAT THE RINGS SAID AND THE CHAT DOES NOT HAVE YET, per profile and kept on disk: the chat says a
 * message is missing until it lands, a repeated mark announces nothing, and the real message does not
 * sound again after its first notice.
 */
class RingLedger(private val kv: Kv, private val now: () -> Long = System::currentTimeMillis) {
    private data class Entry(val chat: String, val id: String, val at: Long, val here: Boolean, val announced: Boolean)

    companion object {
        private const val KEY = "ringMarks"
        const val MAX = 200
        // The ring and the app write to the same values from two instances.
        private val lock = Any()
        private val json = Json { ignoreUnknownKeys = true }
    }

    private fun read(): List<Entry> {
        val list = kv.get(KEY)?.let { json.parseToJsonElement(it) as? JsonArray } ?: return emptyList()
        return list.mapNotNull { e ->
            val o = e as? JsonObject ?: return@mapNotNull null
            fun s(k: String) = (o[k] as? JsonPrimitive)?.content
            Entry(s("c") ?: return@mapNotNull null, s("m") ?: return@mapNotNull null, s("at")?.toLongOrNull() ?: return@mapNotNull null, s("here") == "true", s("said") == "true")
        }.filter { now() - it.at < RingMark.MAX_AGE_MS }
    }

    private fun write(l: List<Entry>) = kv.set(KEY, buildJsonArray {
        l.takeLast(MAX).forEach { e -> add(buildJsonObject { put("c", e.chat); put("m", e.id); put("at", e.at); put("here", e.here); put("said", e.announced) }) }
    }.toString())

    private fun change(chat: String, id: String, f: (Entry) -> Entry) = synchronized(lock) {
        val l = read()
        val e = l.firstOrNull { it.id == id && it.chat == chat }
        write(if (e != null) l.map { if (it === e) f(it) else it } else l + f(Entry(chat, id, now(), here = false, announced = false)))
    }

    /** A ring said [id] is for [chat] and it is not here. */
    fun expect(chat: String, id: String) = change(chat, id) { it }
    /** The notice of [id] is up (and it sounded). */
    fun announced(chat: String, id: String) = change(chat, id) { it.copy(announced = true) }
    fun wasAnnounced(chat: String, id: String): Boolean = synchronized(lock) { read().any { it.id == id && it.chat == chat && it.announced } }
    /** [id] landed in [chat]: nothing is missing, and a repeat of its mark says nothing. */
    fun arrived(chat: String, id: String) = synchronized(lock) { if (read().any { it.id == id && it.chat == chat && !it.here }) change(chat, id) { it.copy(here = true) } }
    fun hasArrived(chat: String, id: String): Boolean = synchronized(lock) { read().any { it.id == id && it.chat == chat && it.here } }
    /** What is still to come to [chat], oldest first. */
    fun waiting(chat: String): List<String> = synchronized(lock) { read().filter { it.chat == chat && !it.here }.map { it.id } }
    fun waitingChats(): Set<String> = synchronized(lock) { read().filter { !it.here }.map { it.chat }.toSet() }
    /** The chat of [id], if a ring or a notice spoke of it. */
    fun chatOf(id: String): String? = synchronized(lock) { read().firstOrNull { it.id == id }?.chat }
}

/**
 * WHAT A RING DOES, the same for every app: announce at once when the mark says which chat, look for
 * the message, and never leave a notice that says neither chat nor profile. What could not be read is
 * not lost: [Outcome.RETRY] asks the app to try again later, in the background.
 */
class RingFlow(private val port: Port) {
    enum class State { MISSING, UNREAD, READ }
    enum class Outcome { DONE, RETRY }

    interface Port {
        /** The mark, opened and checked; with its own time limit ([RingMark.Reading.Unmarked] past it). */
        suspend fun read(): RingMark.Reading
        /** The app's name for the chat of a mark. */
        fun chatKey(m: RingMark.Reading.Message): String
        suspend fun state(chat: String, id: String): State
        /** That chat is in front of the person now. */
        fun onScreen(chat: String): Boolean
        /** The app already said [id] with its text (it arrived live, and then the ring came). */
        fun wasTold(chat: String, id: String): Boolean
        /** The notice with the profile and the chat, before the network. Sounds only the first time. */
        suspend fun announce(chat: String, m: RingMark.Reading.Message)
        /** It is here and nobody was told (it came by the backup): the notice with its text. */
        suspend fun announceArrived(chat: String, id: String)
        /** It did not come: the notice stays, saying what is missing. */
        suspend fun announceMissing(chat: String, m: RingMark.Reading.Message)
        /** A request that cannot be looked at now: the notice says the profile. */
        suspend fun announceRequest()
        suspend fun withdraw(chat: String)
        suspend fun seen(id: String)
        /** Can the queue of the ring's profile be read from here? */
        suspend fun canFetch(): Boolean
        /** Null = not in time, or it failed. */
        suspend fun fetch(): RingWait.Result?
        /** A chat with a file coming down, already with its notice; null if none. */
        suspend fun announceArriving(): String?
    }

    suspend fun run(): Outcome {
        val r = port.read()
        when (r) {
            RingMark.Reading.Silent -> return Outcome.DONE
            is RingMark.Reading.Seen -> { port.seen(r.message); return Outcome.DONE }
            else -> {}
        }
        val m = r as? RingMark.Reading.Message
        val chat = m?.let { port.chatKey(it) }
        if (m != null && chat != null) {
            if (settled(chat, m.message)) return Outcome.DONE
            if (!port.onScreen(chat)) port.announce(chat, m)
        }
        if (!port.canFetch()) {
            if (r is RingMark.Reading.Request) { port.announceRequest(); return Outcome.DONE }
            return Outcome.RETRY
        }
        val got = port.fetch()
        if (m != null && chat != null) {
            if (settled(chat, m.message)) return Outcome.DONE
            if (port.announceArriving() != chat && !port.onScreen(chat)) port.announceMissing(chat, m)
            return Outcome.RETRY
        }
        if (got == RingWait.Result.SHOWN || got == RingWait.Result.NOTHING) return Outcome.DONE
        port.announceArriving()
        return Outcome.RETRY
    }

    /** It is in its chat: read, its notice goes; unread and never said, it is said now. */
    private suspend fun settled(chat: String, id: String): Boolean {
        when (port.state(chat, id)) {
            State.MISSING -> return false
            State.READ -> port.withdraw(chat)
            State.UNREAD -> if (!port.onScreen(chat) && !port.wasTold(chat, id)) port.announceArrived(chat, id)
        }
        return true
    }
}
