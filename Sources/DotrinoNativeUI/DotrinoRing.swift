import AudioToolbox
import Foundation

/// EL TRINO: el sonido de TODOS los avisos de Dotrino, uno solo (dueño, 2026-09-30). El mismo en Android
/// (`DotrinoRing.kt`).
///
/// Con la app cerrada lo toca iOS: el proxio pone `dotrino-ring.caf` en el aviso y el
/// archivo está en `Library/Sounds` (`DotrinoPush.installRings`). Con la app ABIERTA no llega
/// ningún aviso de Apple —el pedido o el mensaje entra directo por la conexión—, así que lo
/// toca la app con [play]. Respeta el interruptor de silencio, como cualquier aviso.
///
/// Y EL TRINO DE TERMINADO (`playDone`): OTRO trino, para «lo que pediste ya acabó» (una consola de
/// Dotrino Terminal que terminó), distinto del de aviso para que se distingan de oído (dueño,
/// 2026-10-14). Es `sound/trinos/trino-02b.wav` (`dotrino-done-<nivel>.caf`); el mismo en Android y en la web.
///
/// Tiene tres versiones (dueño, 2026-10-17): `high` es el original, y `standard` y `low` van 4,5 y
/// 12,5 dB por debajo (`sound/trinos/trino-02b-<nivel>.wav`). Dotrino Terminal toca la `low`.
public enum DotrinoRing {
    /// El nombre del trino, para un aviso local (`UNNotificationSound(named:)`).
    public static var soundName: String { DotrinoPush.ringName }

    private static let lock = NSLock()
    private static var ids: [String: SystemSoundID] = [:]

    /// Toca el trino ahora.
    public static func play() { play("dotrino-ring") }

    /// The three versions of the "done" trino. `high` is the original.
    public enum Level: String { case low, standard, high }

    /// Toca el trino de TERMINADO (lo que pediste ya acabó).
    public static func playDone(_ level: Level = .high) { play("dotrino-done-\(level.rawValue)") }

    /// UNA TANDA, UN TRINO (dueño, 2026-12-04: «suenan juntos… bastaría con que suenen una sola vez
    /// por un conjunto»). Lo que llega dentro de `burst` segundos desde el último trino de ese mismo
    /// sonido no vuelve a sonar: diez mensajes seguidos son un trino, no diez. El aviso se enseña
    /// igual; solo se calla el sonido. Igual en Android (`DotrinoRing.kt`).
    public static let burst: TimeInterval = 5
    private static var lastPlayed: [String: Date] = [:]

    /// Si al trino de aviso le toca sonar ahora (y, si sí, apunta que sonó). Para un aviso local con
    /// la app de fondo: con `false`, el aviso va sin sonido.
    public static func ringTakesTurn() -> Bool { takesTurn("dotrino-ring") }

    static func takesTurn(_ name: String, now: Date = Date()) -> Bool {
        lock.withLock {
            if let last = lastPlayed[name], now.timeIntervalSince(last) < burst { return false }
            lastPlayed[name] = now
            return true
        }
    }

    private static func play(_ name: String) {
        guard takesTurn(name) else { return }
        let sid: SystemSoundID? = lock.withLock {
            if let id = ids[name] { return id }
            guard let url = Bundle.module.url(forResource: name, withExtension: "caf")
                ?? Bundle.module.url(forResource: name, withExtension: "caf", subdirectory: "Sounds") else { return nil }
            var s: SystemSoundID = 0
            guard AudioServicesCreateSystemSoundID(url as CFURL, &s) == kAudioServicesNoError else { return nil }
            ids[name] = s
            return s
        }
        if let sid { AudioServicesPlaySystemSound(sid) }
    }
}
