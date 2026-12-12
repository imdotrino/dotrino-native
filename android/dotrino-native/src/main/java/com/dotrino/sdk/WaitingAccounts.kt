package com.dotrino.sdk

import android.content.Context
import android.content.SharedPreferences
import java.util.concurrent.CopyOnWriteArrayList

/**
 * WHICH OF THE PHONE'S ACCOUNTS HAVE SOMETHING UNREAD IN THIS APP, by their local id. An app runs
 * with one account at a time, so what it knows of the others is what it wrote down here: the ring
 * named one (`account`), or it was left with something unread. The bar shows them
 * ([com.dotrino.sdk.ui.DotrinoTopbar.waiting]). Only ids: never who wrote nor what.
 */
class WaitingAccounts(private val prefs: SharedPreferences) {
    constructor(ctx: Context) : this(ctx.applicationContext.getSharedPreferences("dotrino.waiting", Context.MODE_PRIVATE))

    fun all(): Set<String> = prefs.getStringSet(KEY, emptySet()).orEmpty().toSet()

    /** The ring says yes; whoever has the account open says whether something is left. */
    fun set(pid: String, waiting: Boolean) = write { if (waiting) it + pid else it - pid }

    /** Accounts the phone no longer has are forgotten. */
    fun keepOnly(pids: Collection<String>) = write { it.intersect(pids.toSet()) }

    private fun write(f: (Set<String>) -> Set<String>) {
        synchronized(lock) {
            val now = all(); val next = f(now)
            if (next == now) return
            prefs.edit().putStringSet(KEY, next).apply()
        }
        listeners.forEach { it() }
    }

    companion object {
        private const val KEY = "accounts"
        private val lock = Any()
        private val listeners = CopyOnWriteArrayList<() -> Unit>()
        /** They changed (from the ring or from the screen). Returns how to stop listening. */
        fun onChange(l: () -> Unit): () -> Unit { listeners.add(l); return { listeners.remove(l) } }
    }
}
