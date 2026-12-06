// Arnés de punta a punta de VARIOS ARCHIVOS A LA VEZ (dueño, 2026-12-06: el messenger de Android
// se atoraba cuando la terminal le mandaba varios videos). Un proxio de verdad (repo hermano) y un
// cliente del pilar (`@dotrino/proxy-client`, el de la terminal y la PWA) que le manda al
// «teléfono» tres archivos grandes a la vez por token (en vivo) y otros tres a la vez por pubkey
// (la cola). Cada uno sale en varias partes, y las partes de los tres se cruzan en el cable.
//
//   node test-vectors/e2e-files.mjs <salida.json>
//   DOTRINO_E2E_FILES=<salida.json> ./gradlew :dotrino-native:testDebugUnitTest --tests '*FilesE2eTest*'
//
// Protocolo con la prueba (archivos junto a <salida.json>):
//   <salida>       lo escribe esto: proxyUrl y las privadas del perfil del teléfono
//   <salida>.sent  lo escribe esto cuando mandó los seis: { files: { <name>: <sha256 hex> } }
// Se cierra solo a los 3 minutos, o cuando la prueba borra <salida>.
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { createHash } from 'node:crypto'
import { createRequire } from 'node:module'
import { fileURLToPath } from 'node:url'

const out = process.argv[2]
if (!out) { console.error('usage: e2e-files.mjs <out.json>'); process.exit(2) }
const here = path.dirname(fileURLToPath(import.meta.url))
const root = path.join(here, '../..')
const require = createRequire(import.meta.url)
const tmp = (n) => fs.mkdtempSync(path.join(os.tmpdir(), n))
setTimeout(() => { console.error('e2e-files: timeout'); process.exit(3) }, 180_000).unref()

process.env.NODE_ENV = 'test'
process.env.PROXY_DB_FILE = ':memory:'
const proxy = require(path.join(root, 'dotrino-proxy/server.js'))
const port = await proxy.start(0)
const proxyUrl = `ws://${process.env.E2E_HOST || '127.0.0.1'}:${port}`

const { Identity } = await import(path.join(root, 'dotrino-identity/src/node.js'))
const { WebSocketProxyClient } = await import(path.join(root, 'dotrino-proxy-client/src/index.js'))
const { identitySealing, setSealingPrimitives } = await import(path.join(root, 'dotrino-proxy-client/src/sealing.js'))
setSealingPrimitives(await import(path.join(root, 'dotrino-identity/vault/content.js')))

const identity = await Identity.connect({ dir: tmp('e2e-files-') })
const publickey = identity.me.publickey
const sign = (d) => identity.signData(d)
const client = new WebSocketProxyClient({
  url: proxyUrl, enableWebRTC: false, requireSealed: true, app: 'messenger',
  sealing: identitySealing(identity, { app: 'messenger' }),
})
await client.connect()
await client.identifyAs({ publickey, sign })
await client.announceEncPub({ publickey, encPub: await identity.getEncryptionPubkey(), sign })
client.on('error', (e) => console.error('e2e-files: client error', e.type, e.code || e.reason || ''))

const gen = async (algo, uses) => crypto.subtle.exportKey('jwk', (await crypto.subtle.generateKey(algo, true, uses)).privateKey)
fs.writeFileSync(out, JSON.stringify({
  proxyUrl, jsToken: client.token,
  sign: await gen({ name: 'ECDSA', namedCurve: 'P-256' }, ['sign', 'verify']),
  enc: await gen({ name: 'ECDH', namedCurve: 'P-256' }, ['deriveBits']),
}))
console.log('e2e-files: ready at', proxyUrl)

// 5 MB cada uno: 7 partes de 768 KB por el proxio.
const video = (seed) => {
  const b = new Uint8Array(5 * 1024 * 1024 + seed * 1000)
  for (let i = 0; i < b.length; i++) b[i] = ((i + seed) * 2654435761) >>> 24
  return b
}
const sha = (u8) => createHash('sha256').update(u8).digest('hex')

client.on('peer_identity', async (token, phonePub) => {
  try {
    if (client.speaks(token) !== true) { fs.writeFileSync(out + '.sent', JSON.stringify({ error: 'phone did not say binary' })); return }
    const files = {}
    const dm = (name, data) => { files[name] = sha(data); return { type: 'DM', mid: name, text: '', ts: Date.now(), file: { name, mime: 'video/mp4', data } } }
    await Promise.all([0, 1, 2].map((i) => client.sendSealedTo(token, dm(`live-${i}.mp4`, video(i)), { peerPubkey: phonePub })))
    await Promise.all([3, 4, 5].map((i) => client.sendSealed([phonePub], dm(`queued-${i}.mp4`, video(i)), { app: 'messenger' })))
    fs.writeFileSync(out + '.sent', JSON.stringify({ files }))
  } catch (e) {
    fs.writeFileSync(out + '.sent', JSON.stringify({ error: `${e.code || ''} ${e.message}` }))
  }
})

while (fs.existsSync(out)) await new Promise((r) => setTimeout(r, 300))
client.close()
process.exit(0)
