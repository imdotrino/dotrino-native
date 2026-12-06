package com.dotrino.sdk

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.CopyOnWriteArrayList

/**
 * THE BACKUP'S STATE FOR THE BAR (0.53.0): what `store.vault` + `store.vaultSync()` are to the
 * web topbar. The app registers its [VaultSyncRunner] here and [com.dotrino.sdk.ui.DotrinoTopbar]
 * shows, at the top of the profile menu, whether the data is backed up, the error if it failed,
 * and «Sync now». Nothing to wire in the bar: it reads whatever is registered.
 */
object DotrinoSync {
    enum class State { LOCAL, SYNCING, SYNCED, ERROR }

    /** [error]: the code of the last failure (a [VaultBackup.BackupError] code or the exception's class). */
    data class Status(val state: State, val lastSyncAt: Long? = null, val error: String? = null)

    interface Source {
        val status: Status
        fun syncNow()
    }

    private val sources = CopyOnWriteArrayList<Source>()
    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    fun register(s: Source) { if (sources.addIfAbsent(s)) changed() }
    fun unregister(s: Source) { if (sources.remove(s)) changed() }
    /** The app's backup; null = the app registered none (the bar shows nothing). */
    fun current(): Source? = sources.lastOrNull()
    fun onChange(l: () -> Unit): () -> Unit { listeners.add(l); return { listeners.remove(l) } }
    internal fun changed() = listeners.forEach { runCatching { it() } }
}

/**
 * RUNS AN APP'S [VaultBackup]: one reconciliation at a time, [syncSoon] after a write, a pass
 * every [period] ms, and the state for the bar ([DotrinoSync]). Every native app with a backup
 * had this loop written by hand; this is the one copy.
 *
 * [backup] null = the profile has no vault: the bar says «only on this device».
 * [onChanged] gets the threads that changed HERE (to repaint), on a background thread.
 */
class VaultSyncRunner(
    private val backup: VaultBackup?,
    private val period: Long = 5 * 60_000,
    private val onChanged: (Set<String>) -> Unit,
) : DotrinoSync.Source {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Mutex()
    private var pending: Job? = null
    private var loop: Job? = null

    @Volatile override var status: DotrinoSync.Status =
        DotrinoSync.Status(if (backup == null) DotrinoSync.State.LOCAL else DotrinoSync.State.SYNCING)
        private set

    private fun set(s: DotrinoSync.Status) { status = s; DotrinoSync.changed() }

    /** Registers it with the bar and starts the periodic pass. */
    fun start(): VaultSyncRunner {
        DotrinoSync.register(this)
        if (backup != null && loop == null) loop = scope.launch { while (true) { run(); delay(period) } }
        return this
    }

    /** Another profile, or the app is done with it. */
    fun stop() {
        DotrinoSync.unregister(this)
        loop?.cancel(); pending?.cancel(); loop = null; pending = null
    }

    /** After a write: waits [wait] ms (writes in a row go together) and reconciles. */
    fun syncSoon(wait: Long) {
        if (backup == null) return
        pending?.cancel()
        pending = scope.launch { delay(wait); run() }
    }

    override fun syncNow() = syncSoon(0)

    private suspend fun run() {
        val b = backup ?: return
        lock.withLock {
            val before = status
            set(status.copy(state = DotrinoSync.State.SYNCING))
            try {
                val r = b.sync()
                set(DotrinoSync.Status(DotrinoSync.State.SYNCED, lastSyncAt = System.currentTimeMillis()))
                if (r.changed.isNotEmpty()) onChanged(r.changed)
            } catch (e: kotlinx.coroutines.CancellationException) {
                set(before)
                throw e
            } catch (e: Exception) {
                // Said, not swallowed: the bar shows the code, and the log keeps the rest.
                android.util.Log.w("dotrino-sync", "vault backup failed", e)
                val code = (e as? VaultBackup.BackupError)?.code ?: (e.message?.take(80) ?: e.javaClass.simpleName)
                set(status.copy(state = DotrinoSync.State.ERROR, error = code))
            }
        }
    }
}
