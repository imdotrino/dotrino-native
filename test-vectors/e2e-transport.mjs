// Arnés del TRANSPORTE DEL PERFIL para `dotrino-native` (`dotrino-proxy-client/docs/transporte-del-perfil.md`):
// levanta un PROXIO y una BÓVEDA de verdad, enrola una llave «del teléfono», le da el permiso
// `transport` y guarda el cajón `transport` (públicas: pedirlo no hace sonar el teléfono). La
// prueba Kotlin (`TransportE2eTest`) pide el cajón por `vault.secrets`, comprueba la respuesta
// como un servicio, lo abre y saca de él las credenciales TURN y las URLs del buzón.
//
// Otro teléfono enrolado SIN el permiso: la bóveda le dice que no (`no-transport-permission`).
//
//   node test-vectors/e2e-transport.mjs <salida.json>
//   E2E_HOST=192.168.x.y node … <salida.json>   (proxio alcanzable desde otra máquina: iOS)
//
// Se cierra solo a los 3 minutos.
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { createRequire } from 'node:module'
import { fileURLToPath } from 'node:url'

const out = process.argv[2]
if (!out) { console.error('usage: e2e-transport.mjs <out.json>'); process.exit(2) }
const here = path.dirname(fileURLToPath(import.meta.url))
const root = path.join(here, '../..')
const require = createRequire(import.meta.url)
const tmp = (n) => fs.mkdtempSync(path.join(os.tmpdir(), n))

process.env.NODE_ENV = 'test'
process.env.PROXY_DB_FILE = ':memory:'

const proxy = require(path.join(root, 'dotrino-proxy/server.js'))
const port = await proxy.start(0)
const proxyUrl = `ws://${process.env.E2E_HOST || '127.0.0.1'}:${port}`

const { startVault } = await import(path.join(root, 'dotrino-vault/src/vault.js'))
const { parseInvite } = await import(path.join(root, 'dotrino-vault/lib/src/invite.js'))
const idv = path.join(root, 'dotrino-identity/vault')
const { makeDeviceKey, makeDeviceEncKey } = await import(path.join(idv, 'capabilities.js'))
const { enrollDevice } = await import(path.join(idv, 'remote.js'))

const vault = await startVault({ dir: tmp('native-transport-'), proxyUrl, log: process.env.VAULT_LOG ? console.error : () => {} })

/** Un teléfono enrolado. Su privada viaja al archivo SOLO porque esto es una prueba. */
async function phone (label) {
  const dev = await makeDeviceKey({ label })
  const enc = await makeDeviceEncKey()
  const priv = await crypto.subtle.importKey('jwk', dev.privateJwk, { name: 'ECDSA', namedCurve: 'P-256' }, false, ['sign'])
  const sign = async (t) => Buffer.from(await crypto.subtle.sign({ name: 'ECDSA', hash: 'SHA-256' }, priv, new TextEncoder().encode(t))).toString('base64')
  const inv = await vault.startPairing({ scope: ['vault:sign'], label, ttlMs: 120_000, account: 'Cuenta E2E' })
  const enrolled = await enrollDevice({
    qr: typeof inv.qr === 'string' ? parseInvite(inv.qr) : inv.qr,
    device: { publickey: dev.publickey, sign }, encPub: enc.encPublickey, label,
    onChallenge: ({ code }) => { vault.approveDevice(code).catch((e) => console.error('approve failed', e)) },
  })
  return { dev, enc, enrolled }
}

const a = await phone('phone-transport')
const b = await phone('phone-no-transport')
// El permiso se da DESPUÉS de enrolar, como en la vida real: el papel de antes no lo lleva, y
// el teléfono tiene que renovarlo una vez.
await vault.setCaps(a.dev.publickey, ['sign', 'transport'])

const vars = {
  TURN_PROVIDER: 'coturn', TURN_URLS: 'turn:t.example.com:3478, turns:t.example.com:5349', TURN_SECRET: 's3cret',
  MAILBOX_BUCKET: 'my-box', MAILBOX_ACCESS_KEY_ID: 'AKIDEXAMPLE', MAILBOX_SECRET_ACCESS_KEY: 'wJalrXUtnFEMI/K7MDENG+bPxRfiCYEXAMPLEKEY',
}
for (const [k, v] of Object.entries(vars)) await vault.setSecret('transport', k, v, true)

const who = (p) => ({ cert: p.enrolled.cert, deviceId: p.enrolled.deviceId, privateJwk: p.dev.privateJwk, encPrivateJwk: p.enc.encPrivateJwk })
fs.writeFileSync(out, JSON.stringify({ proxyUrl, vault: a.enrolled.master, account: a.enrolled.account, vars, transport: who(a), noTransport: who(b) }))
console.log('ready', out)
setTimeout(async () => { try { vault.close() } catch (_) {} ; try { await proxy.stop() } catch (_) {} ; process.exit(0) }, 180_000)
