# dotrino-native

Lo mínimo del ecosistema Dotrino que una app **nativa** (iOS y Android) necesita para hablar
con la bóveda sin WebView: JSON canónico, firma y sobres, el cable del proxio, las cuentas y
el almacén de la identidad. Es un **puerto** de `@dotrino/identity` y `@dotrino/proxy-client`:
si el pilar JS cambia un formato, esto lo sigue.

Diseño y decisiones (perfil compartido entre apps, app de identidad en Android): [`docs/DISENO.md`](docs/DISENO.md).

## Estructura

```
Package.swift, Sources/, Tests/   iOS (Swift Package, CryptoKit, llaves en el Secure Enclave)
android/dotrino-native/           Android (librería Kotlin, llaves en el Android Keystore)
test-vectors/                     vectores de oro y arneses de punta a punta (Node, repos hermanos)
```

Mismas piezas en las dos plataformas (el nombre Kotlin; en Swift es igual salvo `EnclaveKeys`):

| Archivo | Qué es | Original en JS |
|---|---|---|
| `Canonical.kt` | JSON canónico (lo que se firma) | `vault/core.js` `canonicalStringify` |
| `Crypto.kt` | JWK, firma P1363, `openWrap` / `decryptWithCek`; `makeContentKey` / `wrapForMember` / `encryptWithCek` (0.34.0: cerrar un valor a cada aparato, lo que usa el gestor de contraseñas nativo) | `vault/capabilities.js`, `vault/content.js` |
| `Delegation.kt` | `pubkeyId`, `keyLabel`, cuerpo y comprobación del papel | `vault/keyid.js`, `delegationBody` |
| `KeystoreKeys.kt` | las dos llaves de una cuenta en el Android Keystore | — |
| `ProxyConnection.kt` | `connected` / `identify` / `push-subscribe` / mensaje por pubkey / `networkStats` (0.27.0: una conexión suelta también sale en el modal de red del topbar, registrándola en `DotrinoNetwork`) / `NetworkStats.report()` (0.29.0: el modal de red copia las cifras como texto) / `useDirect` + `sendToOrUpgrade` + `enableTurn` (0.28.0: la conexión suelta también sube a WebRTC; `RemoteAgent.Session` habla por token en cuanto conoce el del agente, como el cliente JS. 0.56.0: `enableTurn(source)` usa el TURN del perfil y `sendToOrUpgrade` no manda por el proxio más de 768 KB: `needs-direct-or-config`. 0.57.0: `enableTurn(profile)` arma la fuente sobre la misma conexión, en una línea) | `proxy-client/src/client.js` |
| `VaultClient.kt` | `approvals` / `approve` / `deny` / `block` (0.26.0: un incidente se bloquea o se ignora) / `grants` / `renew` / `transportVars` (0.56.0: el cajón `transport`, comprobado y abierto como lo hace un servicio; lo recibe todo aparato de la cuenta (0.58.0: sin permiso). 0.57.0: `profile.vaultClient(conn)` da el cliente de la bóveda del perfil) | `vault/remote.js` `vaultRpc` |
| `VaultSeal` (Swift/Kotlin) | 0.50.0: lo que se le pide a la bóveda va **sellado** entero a las bóvedas del acta y la respuesta vuelve sellada a una llave de un solo uso (`dotrino-vault/docs/sealed-requests.md`); en claro solo hasta el 2026-12-15 | `@dotrino/identity/vault-seal` |
| `AccountStore.kt` | las cuentas en disco, cifradas con una llave del Keystore | — |
| `DotrinoStore.kt` | el almacén de la app en el aparato: hilos de entradas con id, lápidas, sellado; una caché por app | `@dotrino/store` (el respaldo en la bóveda es `VaultBackup`) |

**Hablar como el perfil del teléfono** (para compartir en vivo y lo que venga):

| Pieza | Qué es | Original en JS |
|---|---|---|
| `Profile` | la identidad ACTIVA del teléfono leída del almacén de la identidad (`kv:`/`key:`), con su política: firma solo si el acta le da `sign` (si no, `needs-vault-signer`: firmar por la bóveda aún no está portado); `encrypt`/`decrypt` (sobre v2) | `@dotrino/identity` `signData`, `encrypt`, `decrypt` |
| `Profile.openSealed` / `Profile.vaultEncPub` | abrir un valor sellado a este aparato (su envoltura y el sobre) y la llave de cifrado de la bóveda emparejada, sacada del acta (0.34.0) | `openSealedValue`, `vaultEncPub` |
| `Acta` | `memberCan` / `effectiveCaps` (solo leer) | `vault/acta.js` |
| `PhoneIdentity` (Android) / `Profile.fromPhone()` (iOS) | el perfil del teléfono: por la app de identidad en Android, por el almacén compartido del equipo en iOS; y la llave del TRANSPORTE de la app (firma sus canales) | — |
| `ProxyConnection` (+) | el saludo (`helloTo`), canales (`publish`), anunciar y averiguar llaves de cifrado verificadas (`announceEncPub`, `encPubOf`), mandar por token | `proxy-client` |
| `BroadcastHost` | la EMISIÓN de lobby, lado del emisor: sellada a cada espectador y firmada por el perfil; quien mira lo hace en la web | `@dotrino/lobby` `broadcast.js` |
| `BinPack` + `IdentitySealing.openBinary` | LEER BINARIO (0.37.0): la trama binaria del proxio, el paquete con bytes y el sobre sellado en binario (`{ bv: 1, k, iv, ct }`). El saludo dice `speaks: ['binary']`, y desde ahí el pilar JS (≥ 0.36) le manda bytes al teléfono. Los bytes llegan a la app como base64 dentro del JSON. Y MANDA BINARIO (0.42.0): todo mensaje sale como trama binaria con su paquete, y lo sellado como sobre binario (`sealBinary`), también por el canal directo. Solo el saludo y la señalización de WebRTC van en texto, porque el pilar JS solo los lee así. Toda la red habla binario: no se pregunta antes al proxio | `proxy-client` `binpack.js`, `sealing.js` |

Probado de punta a punta contra un proxio real y un espectador que corre `@dotrino/lobby` tal
cual (`test-vectors/e2e-broadcast.mjs` + `BroadcastE2eTest`, también desde iOS por la LAN), y
en el emulador contra la app de identidad real (`PhoneIdentityDeviceTest`). La política del acta,
con actas **reales** de una bóveda desechable (`test-vectors/e2e-acta.mjs` + `ActaE2eTest`): con
`sign` el perfil emite y el espectador lo verifica; tras quitarle `sign`, `needs-vault-signer`.

**El Bluetooth del transporte** (0.43.0; escalón 3: tras WebRTC directo, antes de TURN; contrato en
`dotrino-proxy-client/docs/bluetooth.md`):

| Pieza | Qué es | Original en JS |
|---|---|---|
| `BleWire` | el cable: llave del canal (ECDH efímero + HKDF), registros AES-GCM, trozos con etiqueta, `hello` y `beacon`, y la tarjeta de contacto (`encodeContact` / `decodeContact`, 0.44.0) | `proxy-client/src/ble/wire.js` |
| `BluetoothDirect` | (iOS: producto aparte **`DotrinoNativeBluetooth`** desde 0.49.0, porque Apple exige el motivo de Bluetooth a toda app que enlace CoreBluetooth; el núcleo solo conoce el protocolo `NearbyRadio`) el escalón sobre CoreBluetooth / la pila de Android: periférico y central a la vez, `announce` y `discover` (sin proxio), `start()` / `stop()` (en las dos plataformas desde 0.44.0: nada toca la radio, ni pide el permiso, hasta `start()`) | `proxy-client/src/ble/manager.js` |
| `DirectLadder` | junta WebRTC y Bluetooth en un solo canal directo y elige en el orden de la escalera: `useDirect(DirectLadder(webrtc, bluetooth))` | `client.js` `_directFor` |

La app pone el permiso: `NSBluetoothAlwaysUsageDescription` en iOS; en Android pide
BLUETOOTH_SCAN / CONNECT / ADVERTISE (los declara la librería). En las dos, llama a `start()` cuando lo quiere encendido. Los bytes los
comprueba el vector `ble` de `vectors.json` en las dos plataformas (`BleWireTests`, `BleWireTest`).

**Cerca: Bluetooth y red local a la vez** (0.45.0; contrato en `dotrino-proxy-client/docs/lan.md`):

| Pieza | Qué hace | Igual que |
|---|---|---|
| `LanWire` | el TXT del servicio `_dotrino._tcp`: `{kind, data}` en trozos de 200 bytes | `proxy-client/src/lan/mdns.js` |
| `LanDiscovery` | anunciar y buscar en la red local: NSD en Android, Bonjour (`dns_sd` + `NWBrowser`) en iOS. No abre puertos | `announceLan` / `discoverLan` |
| `Nearby` | lo que usan las apps: `announce` y `discover` por los dos medios a la vez (el Bluetooth solo si está encendido) | `announceNearby` / `discoverNearby` |
| `LanCable`, `LanSignals` (0.65.0) | las señales de WebRTC por UDP en la red local entre aparatos del acta, sin el proxio. Las apps llaman `SealedSession.useLanSignals()` (0.66.0; en Android con el `MulticastLock`), que saca los aparatos del acta; sin acta con otro aparato no hace nada. Más abajo, `ProxyConnection.enableLanSignals(keys, members)`. El cable es byte a byte el de JS (vector `lanWire`; Kotlin↔JS probado con `test-vectors/lan-interop.mjs`). Android: la app tiene un `MulticastLock` (`CHANGE_WIFI_MULTICAST_STATE`). **iOS 14+ solo envía multicast con el permiso `com.apple.developer.networking.multicast`, que Apple concede a petición**: sin él, en el iPhone no sale | `src/lan/signals.js` (`updateConfig({ accountMembers })`) |

En iOS la app declara `NSLocalNetworkUsageDescription` y `NSBonjourServices: ["_dotrino._tcp"]`; en
Android no pide nada más. Vector `lan` en `LanWireTests` / `LanWireTest`; en vivo, `LanLiveTests`
(iOS, el simulador usa la red de la Mac) y `LanLiveDeviceTest` (Android).

**Amigos** (0.46.0; el puerto de `@dotrino/profile/friends`, sacado del messenger: cualquier app
añade y acepta amigos, y aparecen en todas porque la libreta es la de la identidad). Mismo cable,
`CONTACT_REQUEST` / `CONTACT_ACCEPT`, y la misma API en las dos plataformas:

| Pieza | Qué hace |
|---|---|
| `Friends` (actor en iOS) | la libreta por cuenta sobre `PeerBook` (a qué aparatos se escribe, quién escribió de verdad, bloqueados, fijos), la bandeja de solicitudes (24 h), tu código de 6 caracteres (`code`, `refreshCode`, `requestByCode`), pedir por llave o enlace (`request`), `accept` / `dismiss`, lo que llega (`receive`: autentica por la llave que selló, descarta bloqueados, atiende las solicitudes y devuelve el resto con quién lo mandó), `send` a TODOS los aparatos de un amigo, y presencia. **Mis otros aparatos** (0.52.0, como `@dotrino/profile/friends` ≥ 0.22.2): `ownDevices()` (los miembros del acta con llave de cifrado, menos este, los servicios y la maestra de la bóveda), `sendOwn` (sellado a la llave que el acta le da) y `Who.own` en lo que llega, sin ser amigo de nadie; el acta la da `ownActa`/`ownRecord` (por defecto la del perfil). Lo de la app entra por ganchos: `onRequest`, `onFriend`, `onMoved`, `onProfile`, `isVouched`, `onChange` |
| `FriendsTransport` + `Kv` (Android) / `KeyValueStore` (iOS) | lo que necesita: la sesión sellada (`SessionTransport` en Android; `SealedSession` ya lo cumple en iOS) y dónde guardar la bandeja. Una interfaz para probarlo sin proxio |
| `FriendLink` (iOS) | el enlace `#to=<llave>&nick=…&card=…` |
| `AddFriendSheet` (`ui/` en Android, `DotrinoNativeUI` en iOS) | la hoja de añadir: por código (teclear, pegar, escanear), mi código con su QR, y «Cerca» con `Nearby` (Bluetooth + red local; sin permiso de Bluetooth, solo la red). En Android la app le pasa el escáner, el permiso de Bluetooth y sus colores (`Palette`); en iOS declara `NSLocalNetworkUsageDescription`, `NSBonjourServices` y `NSBluetoothAlwaysUsageDescription` |

Pruebas: `FriendsTest` (Android) y `FriendsTests` (iOS): dos personas con sellado de verdad sobre un
proxio en memoria.

**Hablar con tus otros aparatos** (lo que usa la terminal nativa, y cualquier app que maneje un
agente — terminal, IA — corriendo en otra máquina de la cuenta):

| Pieza | Qué es | Original en JS |
|---|---|---|
| `RemoteAgent` | el lado del CLIENTE de un agente remoto: `probe` (quién está encendido y qué es, sin encolar ni timbrar), `open` (saludo firmado con el papel del perfil; el ack del agente se juzga contra el acta: lo emitió una selladora, no nombra un acta más nueva, lo FIRMA la máquina pedida y el acta la nombra con `sign` — 0.44.1, igual que `canGreet` de remote-agent 0.24.0) y la `Session` (canal por sesión ECDH P-256 → HKDF → AES-GCM; el proxio solo ve `{ type, sid, env }`) | `@dotrino/remote-agent` `client.js`, `e2e.js`, `discover.js` |
| `ActaSync` | pone al día el acta del teléfono desde la bóveda (`vault.devices` con `sinceSeq`), la adopta eslabón a eslabón con las reglas del pilar (`verifyActa`, `canAdopt`) y la guarda donde la lee la identidad; `RemoteAgent.open(…, catchUp)` la usa una vez ante `stale-record` o `not-in-record` | `@dotrino/identity` `vault/acta.js`, `core.js` (`adoptChain`) |
| `Acta.sealersOf` | quién puede sellar el acta (y por tanto de quién valen los papeles) | `vault/acta.js` `sealersOf` |

Comprobado contra un vector que sella el propio JS (`Tests/…/Resources/remote-agent.json` +
`RemoteAgentTest`) y de punta a punta contra un agente de terminal REAL enrolado en una bóveda
desechable (`test-vectors/e2e-remote-agent.mjs` + `RemoteAgentE2eTest`: lo encuentra, hace el
saludo, abre una consola y ejecuta un comando). Falta el puerto a Swift.

**Hablar con otras personas** (lo que usa el messenger nativo, y cualquier app que mande algo
del usuario por mensaje dirigido — CONVENCIONES §4.1):

| Pieza | Qué es | Original en JS |
|---|---|---|
| `IdentitySealing` | el sobre `{ app, sealed, from }`: sellado con el sobre de la identidad a TODAS las llaves de la persona, y dice quién selló | `proxy-client` `identitySealing` |
| `SealedSession` | una conexión que se mantiene (reconecta, re-identifica, re-anuncia la llave, cambia de proxio tras 3 fallos) y exige el sellado en las dos direcciones; **rearma los mensajes grandes** (`MessageParts`, 0.52.1: lo que pasa de 768 KB llega en partes selladas, como las corta `parts.js`, y se agrupa por la llave que selló); **lo grande no va por el proxio** (0.56.0, `setTransport`): espera hasta 10 s al canal directo o al TURN del perfil, si no va al buzón, y si no hay buzón falla con `needs-direct-or-config`; `useProfileTransport()` (0.61.0) lo enchufa en una línea con el cajón `transport` de la bóveda del perfil; código corto (`requestPairingCode`/`redeemPairingCode`), `whoIs` y `locate` (0.59.0 Android, 0.60.0 iOS: dónde está conectada una llave, solo en vivo y de una app; lo usa «Compartir cerca» del cancionero). Desde 0.60.0 en iOS y 0.62.0 en Android, por canal directo lo que pasa de 48 KB sellado sale en partes binarias (`splitBinParts`), y las señales de WebRTC llegan al canal de la sesión (antes se perdían y nada iba directo) | `WebSocketProxyClient` con `requireSealed` |
| `RingWait` + `Arrivals` (0.80.0, Android) | **para qué era un timbre del proxio**, igual en toda app: el `PushService` despierta, llama `await(rangAt)` y recibe `SHOWN` (lo que llegó ya se anunció), `NOTHING` (lo que timbró se vio y no es para anunciar) o `UNKNOWN` (no se sabe: la app calla y reintenta pronto con `again = true`). Una conexión nueva que no trae nada es `UNKNOWN`, y antes mira en el otro proxio federado; cada timbre se casa por su hora con lo que llegó (`RingArrivals`). `why()` da el motivo para el registro, sin llaves ni textos. No da nada por visto mientras quede un mensaje abriéndose (`SealedSession.opening`) o sin llegar a su chat (`Arrivals.busy`), y si la conexión puede haber muerto con el teléfono dormido abre otra (`SealedSession.reconnect`). La app envuelve su receptor en `Arrivals.track` (con `ack = m.ack`: el proxio guarda el mensaje hasta que está en su chat) y llama `announce` al enseñar algo | — |
| `RingMark` + `RingFlow` + `RingLedger` (0.82.0, Android) | **la marca del timbre**: de qué chat y qué mensaje es, sellada a este aparato en el `sealed` del timbre. `RingMark.read` la abre sin red y solo le cree a un contacto o a un aparato del acta; el nombre sale de la libreta. `RingFlow` decide qué se enseña (perfil y chat al instante, «falta descargarlo», mudo, o reintentar) y `RingLedger` recuerda lo ya avisado. Lo que no se avisa se manda con `quiet` | `proxy-client` `ring-mark.js`, `@dotrino/profile/friends` `ring.js` |
| `ProfileTransport` | **el transporte del perfil** (0.56.0, `dotrino-proxy-client/docs/transporte-del-perfil.md`): credenciales TURN cortas (coturn o Cloudflare) y URLs firmadas del buzón (SigV4, mismos vectores que botocore) sacadas del cajón `transport`; `VaultSource` lo pide a la bóveda y lo guarda 5 min; `Turn` lo pone en el camino directo y lo renueva | `profileTransport.js` |
| `Mailbox` | **el buzón** (0.56.0; 0.58.0: una sola subida): lo que pasa de 768 KB sin canal directo se cifra una vez con una llave nueva y sube al bucket del que envía; a cada aparato le va por el proxio un aviso sellado con la URL, el hash y la llave. El que recibe lo baja, comprueba tamaño y hash, y lo descifra. Mientras baja emite `Arriving` (0.61.0), como las partes, en bloques de 64 KiB: el «recibiendo… %» de la app | `mailbox.js` |
| `VaultDrawer` | abrir un cajón servido por la bóveda: `verifyResponder`, `open` y `sealKeyAt` | `@dotrino/vault/drawer` |
| `PeerBook` | el libro de contactos del perfil (el MISMO registro que la identidad: `peers:peers.<pid>.v1`), tarjetas de perfil, calificaciones firmadas y avales verificados. **La nota privada no sale**: está en `notes` de la ficha (`get`), se escribe con `setPeerNotes` (`""` la borra) y nunca va en lo firmado; `ratingsFor` es lo que se contesta a otro y no la trae (`PrivateNotes`) | `vault/peerStore.js` + `vault/core.js` + `vault/privateNotes.js` |
| `DirectTransport` | el camino directo (escalones 2 y 3): la interfaz; libwebrtc va aparte en **`dotrino-webrtc`** (Android) / **`DotrinoNativeWebRTC`** (iOS) porque pesa ~10 MB por arquitectura | `webrtc.js` |
| `Reputation` | el registro de reputación (`rep.dotrino.com`): calificar por eje firmado con la cadena del acta, releer lo propio y ponderar por la red de confianza. La nota de `rate` se queda en el `PeerBook`: al registro no se manda | `createVaultReputation` |
| `VaultBackup` | el respaldo del almacén en la bóveda: concilia por huella por hilo, solo los hilos de la app, cifrado con la clave de contenido | `@dotrino/store` `vault-sync.js` + `store/core.js` |
| `Compat` | declarar la versión y juzgar la del otro (§14) | `@dotrino/compat` |
| `DotrinoQr` / `QrScanView` · `DotrinoQR` / `DotrinoQRScanner` | mostrar y leer QR, todo en el aparato (Android: ZXing core; iOS: CoreImage + AVFoundation) | `@dotrino/qr` |

El camino directo se probó contra el pilar JS real (`test-vectors/e2e-direct.mjs` +
`DirectE2eTest` en el emulador y `DirectE2eTests` en el simulador): el primer mensaje sale por
el proxio, el canal se abre por debajo y el siguiente va por WebRTC, sellado igual.
Desde 0.46.1 el canal se abre también cuando el que quiere ir directo es el del token menor:
le pide el canal al otro con `kind: 'start'`, como el pilar JS ≥ 0.38.4. Antes esa mitad de las
parejas se quedaba en el proxio.

El respaldo se probó contra una bóveda de verdad (`test-vectors/e2e-store.mjs` +
`VaultBackupE2eTest`/`VaultBackupE2eTests`), y sus reglas contra el propio pilar (huella y plan en
`vectors.json`). La barra nativa lleva el **botón de perfil** (§6.1): abre la app Dotrino, que es
donde el teléfono administra sus perfiles.

**Pantalla** (CONVENCIONES §16.2: los componentes del ecosistema existen UNA vez, aquí):
Android en `com.dotrino.sdk.ui` (vistas nativas: `DotrinoTopbar` con `brand` y `actions`,
`DotrinoLocale`, `DotrinoApps`, `DotrinoSheet` —el modal del ecosistema— e `IdentityRequired`:
si falta la app de identidad, primero un modal que lo explica y después Play); iOS en el producto aparte **`DotrinoNativeUI`** (SwiftUI:
`DotrinoTopbar`, `DotrinoLang`), para que el núcleo no dependa de SwiftUI.

**Avisos y cómo se ven** (2026-09-30):

| Pieza | Qué es | Original en JS |
|---|---|---|
| `DotrinoPush` (iOS, `DotrinoNativeUI`) | pide permiso, registra el teléfono en APNs y da el `PushToken` (entorno sandbox/producción leído del perfil de firma); `SealedSession.setPushToken` lo sube al proxio tras cada `identify`. El proxio (≥ 1.3.0) timbra por **APNs directo**, sin Firebase, con `loc-key` (`DOTRINO_RING_TITLE`/`BODY` en el `Localizable.strings` de la app) | `push-subscribe` de `proxy-client` |
| `DotrinoRing` | **el trino**: UN sonido para todos los avisos del ecosistema (`sound/trinos/trino-01a.wav`, convertido solo de formato). iOS: `DotrinoPush` lo copia a `Library/Sounds` y el proxio lo pone en cada aviso (`dotrino-ring.caf`); con la app abierta lo toca `DotrinoRing.play()`. Android: canales MUDOS (`DotrinoRing.channel`) y `play()` al avisar, al 45 %, respetando silencio y «No molestar» | — |
| `Presence` | **«¿eres tú?»** (0.24.0): el aviso del propio teléfono —huella o cara, o el código de bloqueo— justo antes de una acción que pesa (aprobar un pedido, ver un secreto, cambiar permisos). **Apagado por defecto**: la persona lo enciende donde quiera (`turn` / `isOn`, que también confirman antes de apagarlo) y la app pregunta con `confirmIfOn`. `Presence.confirm(…)` contesta confirmado, cancelado, **no disponible** (el teléfono no tiene bloqueo: la acción NO se hace) o el fallo del sistema. Es una comprobación en la app, antes de la llamada: no ata la llave del chip. iOS pide `NSFaceIDUsageDescription` en el Info.plist de la app | — (en la web no existe todavía) |
| `DotrinoAvatar` + `DotrinoAvatarView` | el avatar del perfil: la foto (`me.avatar`) o el identicon de `@dotrino/identity/avatar`, el MISMO (vectores de la web en `AvatarTest`/`AvatarTests`). `Profile.name`/`avatar`/`avatarSeed` salen del almacén de la identidad; `Profile.topbar` lo da a la barra | `vault/avatar.js` |
| `DotrinoTopbar(showProfile:)` | `false` para una pantalla de TODOS los perfiles (Pedidos de la app Dotrino) | — |
| `TrafficStats` + `DotrinoNetwork` + el botón ⇅ de `DotrinoTopbar` | **estadísticas de red** (0.20.0): cada `SealedSession` cuenta lo que entra y sale por conexión y por camino (proxy, WebRTC directo, WebRTC por TURN; la ruta sale del par ICE de `getStats`) y se apunta en `DotrinoNetwork` al arrancar. La barra enseña el botón solo si hay una sesión viva y abre una hoja que se refresca cada segundo. La app no cablea nada | `stats.js` de `proxy-client` 0.28 + el modal de `@dotrino/topbar` 0.14 |

**Un token muerto no se traga el mensaje:** `sendSealed(toToken:…, peerPubkey:)` escucha el
`message_sent.failed` del proxio y, si el token ya no existe, manda el MISMO sobre por pubkey
(`sendToOrElse`), como `proxy-client` 0.26.

**Android, entre apps en trozos:** Identidad ↔ Dotrino/Messenger pasan por Binder, que no
admite más de ~512 KB por mensaje (y un String viaja en UTF-16). Petición y respuesta se parten en
trozos de 100 000 caracteres (`IdentityClient.split` + `Joiner`, Identidad ≥ 0.2.4): el almacén
de la identidad con fotos de perfil pasaba de ese tope y las páginas se quedaban sin perfiles.

**El asunto del timbre** (0.48.0): `VaultRing` abre el `sealed` que trae el timbre de FCM/APNs
(vaultd ≥ 0.190.0, websocket-proxy ≥ 1.11.0): quién pide qué, cifrado a la llave del teléfono que
aprueba, sin red. `VaultRing.approval` / `VaultRing.notice` lo convierten en el pedido o el aviso que
anuncia; la lista firmada (`approvals`) sigue mandando. `VaultNotice` suma `ns` y `kind` para el aviso
`delivered` (un aparato con `unattended` se llevó claves o una contraseña sin pedir).

**El ancla de la bitácora** (0.47.0): `LogAnchor.compare` es lo que decide el aprobador con el
aviso `log-anchor` que la bóveda (≥ 0.104.0) manda callado cada pocas horas: la cabeza de su
bitácora sellada por el signer. Un `logSeq` menor que el guardado, o el mismo con otra cabeza,
es que cortaron o reescribieron el final. Guardar la última por cuenta es de la app. Original
en JS: `compareAnchor` de `@dotrino/vault` (`lib/src/core/logAnchor.js`).

**No hace el emparejamiento.** El alta la hace el pilar JS de siempre (la consola, con
`enrollDevice` y un firmador externo), firmando con la llave del chip.

## Versiones

Las apps nativas usan este repo como submódulo en `../native`, por tag (`vX.Y.Z`). No es un
paquete de npm: `dotrino.json` declara que sus tags no publican nada, y la forja solo comprueba
la firma del tag.

## Pruebas

```sh
node test-vectors/gen.mjs            # regenera Tests/DotrinoNativeTests/Resources/vectors.json desde el pilar JS
cd android && ./gradlew :dotrino-native:testDebugUnitTest          # Android (JVM)
xcodebuild -scheme DotrinoNative -destination 'platform=iOS Simulator,name=iPhone 16' test   # iOS (en una Mac)
# El llavero y el Secure Enclave se prueban ALOJADOS en una app (el simulador exige el
# entitlement): esas pruebas viven en la app que usa la librería (dotrino-app, KeysAndStoreTests).

# contra un proxio y una bóveda REALES (repos hermanos dotrino-proxy, dotrino-vault, dotrino-identity):
node test-vectors/e2e-vault.mjs /tmp/e2e.json &
DOTRINO_E2E=/tmp/e2e.json ./gradlew :dotrino-native:testDebugUnitTest

# un cliente del pilar le manda archivos en binario al teléfono (por token y por pubkey), y el
# teléfono contesta en binario (sellado por token, sellado por pubkey y un paquete sin sellar):
node test-vectors/e2e-binary.mjs /tmp/bin.json &
DOTRINO_E2E_BIN=/tmp/bin.json ./gradlew :dotrino-native:testDebugUnitTest --tests '*BinaryE2eTest*'
```

MIT.
