// La otra punta de `LanInteropTest` (Kotlin) y de `LanInteropTests` (Swift): un miembro del acta con
// el `LanSignals` del pilar JS de verdad, sobre UDP real. Dice su llave por stdout, lee la del
// nativo por stdin, espera a verlo en la red, le manda una señal y espera la respuesta.
//
//   node test-vectors/lan-interop.mjs <puerto>
import { createInterface } from 'node:readline'
import { fileURLToPath } from 'node:url'
import { dirname, join } from 'node:path'

const here = dirname(fileURLToPath(import.meta.url))
const { LanSignals } = await import(join(here, '../../dotrino-proxy-client/src/lan/signals.js'))
const port = Number(process.argv[2])
const kp = await crypto.subtle.generateKey({ name: 'ECDH', namedCurve: 'P-256' }, true, ['deriveBits'])
const j = await crypto.subtle.exportKey('jwk', kp.publicKey)
const me = { pub: '{"kty":"EC","crv":"P-256","x":"JS","y":"JS"}', encPub: JSON.stringify({ kty: 'EC', crv: 'P-256', x: j.x, y: j.y }) }
console.log(JSON.stringify(me))

const rl = createInterface({ input: process.stdin })
const native = JSON.parse(await new Promise((resolve) => rl.once('line', resolve)))
const fail = setTimeout(() => { console.log('FAIL timeout ' + JSON.stringify({ stats: lan.stats, peers: [...lan.peers.values()].map((p) => ({ addr: p.addr, token: p.token })) })); process.exit(1) }, 15000)
const lan = new LanSignals({
  myPub: me.pub, myEncPrivateKey: kp.privateKey, members: () => [me, native], myToken: () => 'TOK-JS', port,
  samePubkey: (a, b) => a === b,
  onSignal: (fromPub, fromToken, body) => {
    if (body.reply === 'pong ñ' && fromToken === 'TOK-NATIVE') { console.log('OK'); clearTimeout(fail); lan.stop(); process.exit(0) }
  },
})
await lan.start()
const end = Date.now() + 10000
while (!lan.peerByToken('TOK-NATIVE') && Date.now() < end) await new Promise((r) => setTimeout(r, 50))
await lan.sendSignal('TOK-NATIVE', { t: '__rtc', ping: 'ping ñ', pad: 'p'.repeat(3000) })
