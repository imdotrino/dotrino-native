package com.dotrino.sdk

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer

/**
 * EL TRINO: el sonido de TODOS los avisos de Dotrino, uno solo para todo el ecosistema (dueño, 2026-09-30). El mismo en iOS
 * (`DotrinoRing.swift`; el proxio lo pone en cada aviso de APNs).
 *
 * En Android el sonido de un canal es fijo, así que los canales de Dotrino se crean MUDOS y el
 * trino lo toca [play] al mostrar el aviso. Eso cubre también lo que no pasa por el sistema:
 * con la app abierta un pedido o un mensaje entra directo por la conexión, no llega ningún
 * aviso de Google, y es la app la que tiene que sonar.
 *
 * EL SONIDO ES EL ORIGINAL (`sound/trinos/trino-01a.wav` en la raíz del ecosistema), ya con
 * su volumen. Aquí y en iOS solo se CAMBIA EL FORMATO, sin filtros ni ganancia (dueño,
 * 2026-09-30: si hay que subirlos, se editan los originales):
 *
 *     ffmpeg -i trino-01a.wav -c:a libvorbis -q:a 6 dotrino_ring.ogg     # Android
 *     ffmpeg -i trino-01a.wav -c:a adpcm_ima_qt -f caf dotrino-ring.caf  # iOS
 *
 * Y EL TRINO DE TERMINADO ([playDone]): OTRO trino, para «lo que pediste ya acabó» (una consola
 * de Dotrino Terminal que terminó), distinto del de aviso para que se distingan de oído (dueño,
 * 2026-10-14). Es `sound/trinos/trino-02b.wav`, convertido igual (`dotrino_done_<nivel>.ogg` /
 * `dotrino-done-<nivel>.caf`); en la web, `playDone` de `@dotrino/notifications/ring`.
 *
 * Tiene tres versiones (dueño, 2026-10-17), las mismas de la app de escritorio del terminal:
 * `high` es el original, y `standard` y `low` van 4,5 y 12,5 dB por debajo
 * (`sound/trinos/trino-02b-<nivel>.wav`). Dotrino Terminal toca la `low`: junto a una terminal el
 * original sonaba muy fuerte.
 */
object DotrinoRing {

    // Los que están sonando. Sin una referencia fuerte, el recolector se lleva el MediaPlayer a
    // media reproducción («finalized without being released») y el trino se corta.
    private val playing = java.util.Collections.synchronizedSet(HashSet<MediaPlayer>())

    /** How loud the trino plays, over the notification volume the person set (0…1). */
    const val VOLUME = 0.45f

    private val attrs = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_NOTIFICATION)
        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
        .build()

    /**
     * Un canal de avisos sin sonido propio (el trino lo pone [play]). El sonido de un canal no
     * se puede cambiar después de crearlo: por eso los canales mudos llevan un id nuevo, y
     * [replaces] borra el viejo que sonaba con el tono del sistema.
     */
    fun channel(ctx: Context, id: String, name: String, replaces: String? = null) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        if (replaces != null && nm.getNotificationChannel(replaces) != null) nm.deleteNotificationChannel(replaces)
        if (nm.getNotificationChannel(id) != null) return
        nm.createNotificationChannel(NotificationChannel(id, name, NotificationManager.IMPORTANCE_HIGH).apply {
            setSound(null, null)
            enableVibration(true)
        })
    }

    /**
     * Toca el trino, si el teléfono deja sonar: en silencio, en vibración o con «No
     * molestar», no suena (lo mismo que haría el sistema con un aviso).
     */
    fun play(ctx: Context) = play(ctx, R.raw.dotrino_ring)

    /** The three versions of the "done" trino. [HIGH] is the original. */
    enum class Level(internal val res: Int) {
        LOW(R.raw.dotrino_done_low), STANDARD(R.raw.dotrino_done_standard), HIGH(R.raw.dotrino_done_high)
    }

    /** Toca el trino de TERMINADO (lo que pediste ya acabó), con las mismas reglas que [play]. */
    fun playDone(ctx: Context, level: Level = Level.HIGH) = play(ctx, level.res)

    private fun play(ctx: Context, res: Int) {
        if (!RingBurst.takesTurn(res)) return
        val am = ctx.getSystemService(AudioManager::class.java)
        val nm = ctx.getSystemService(NotificationManager::class.java)
        if (am.ringerMode != AudioManager.RINGER_MODE_NORMAL) return
        if (nm.currentInterruptionFilter > NotificationManager.INTERRUPTION_FILTER_ALL) return
        val mp = MediaPlayer.create(ctx, res, attrs, am.generateAudioSessionId()) ?: return
        // Softer than the stream's full level (dueño, 2026-09-30: «muy fuerte en Android»): on
        // Android the notification stream plays it at the phone's level, where iOS is gentler.
        mp.setVolume(VOLUME, VOLUME)
        playing.add(mp)
        mp.setOnCompletionListener { playing.remove(it); it.release() }
        mp.setOnErrorListener { p, _, _ -> playing.remove(p); p.release(); true }
        mp.start()
    }
}

/**
 * UNA TANDA, UN TRINO (dueño, 2026-12-04: «suenan juntos… bastaría con que suenen una sola vez por
 * un conjunto»). Lo que llega dentro de [BURST_MS] desde el último trino de ese mismo sonido no
 * vuelve a sonar: diez mensajes seguidos son un trino, no diez. El aviso se enseña igual; solo se
 * calla el sonido. Aparte de [DotrinoRing] para poder probarlo sin Android.
 */
internal object RingBurst {
    const val BURST_MS = 5000L
    private val lastPlayed = HashMap<Int, Long>()

    /** Si a este sonido le toca sonar ahora (y, si sí, apunta que sonó). */
    @Synchronized
    fun takesTurn(res: Int, now: Long = android.os.SystemClock.elapsedRealtime()): Boolean {
        val last = lastPlayed[res]
        if (last != null && now - last < BURST_MS) return false
        lastPlayed[res] = now
        return true
    }
}
