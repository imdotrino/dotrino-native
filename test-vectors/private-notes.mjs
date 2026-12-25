// LA NOTA PRIVADA (`vault/privateNotes.js` de la identidad, ≥ 0.146.5): qué contesta la web en cada
// caso, para que Kotlin y Swift contesten lo mismo. Todas las llaves y las notas son inventadas.
import { join } from 'node:path'
import { pathToFileURL } from 'node:url'

const NOTE = 'NOTA-SECRETA-de-prueba ñ'
const OTHER_NOTE = 'NOTA-DE-OTRO-de-prueba ñ'
const clone = (x) => JSON.parse(JSON.stringify(x))

/** @param {string} vault  la carpeta `vault/` de la identidad */
export async function privateNotes (vault) {
  const load = (f) => import(pathToFileURL(join(vault, f)).href)
  const { createIdentityCore } = await load('core.js')
  const { withoutNote, shareable, takeNotesOut, newerNote } = await load('privateNotes.js')
  const { makeDeviceKey, signWithDevice } = await load('capabilities.js')

  /** Un sobre firmado como la 0.146.4: con la nota dentro. Lo que no es texto se firmaba como vacío. */
  const rate = async (key, subject, rating, notes, issuedAt) => {
    const data = { subject, rating, notes: typeof notes === 'string' ? notes : '', ratedBy: key.publickey, issuedAt }
    const { signature } = await signWithDevice({ privateJwk: key.privateJwk, data })
    return { ...data, notes, signature }
  }

  /** El núcleo de verdad de la web, en memoria. */
  const device = async (book) => {
    const kv = {}
    let peers = clone(book); let cfg = null
    const core = await createIdentityCore({
      kv: { getItem: (k) => (k in kv ? kv[k] : null), setItem: (k, v) => { kv[k] = String(v) }, removeItem: (k) => { delete kv[k] } },
      peers: {
        setProfile () {},
        adoptLegacy () {},
        async initPeerStorage () { return peers },
        loadPeers: () => peers,
        savePeers: (next) => { peers = next },
        setPeersDirect: (next) => { peers = next },
        upsertPeer: (publickey, patch) => {
          peers[publickey] = { firstSeen: Date.now(), ...peers[publickey], ...patch, publickey, lastSeen: Date.now() }
          return peers[publickey]
        },
        onDirty () {}
      },
      makeSync: (c) => { cfg = c; return { markDirty () {}, onStatus () { return () => {} }, getStatus: () => ({}), isUnlocked: () => false, lock () {} } }
    })
    return {
      h: core.handlers,
      record: (pk) => peers[pk],
      async receive (remote) {
        const { merged } = await cfg.mergeFn({ me: null, peers }, { me: null, peers: clone(remote) })
        await cfg.applyMerged(merged)
      }
    }
  }

  const subject = (await makeDeviceKey()).publickey
  const old = await makeDeviceKey()     // otro aparato mío, sin actualizar
  const rater = await makeDeviceKey()   // otra persona, sin actualizar
  const T = 1790000000000
  const env = (over) => ({ subject, rating: 3, notes: '', ratedBy: 'ME', issuedAt: T, signature: 'SIG', ...over })

  // 1) El sobre: sin nota, y lo que se puede dar a otro.
  const envelopes = [env(), env({ notes: NOTE }), env({ notes: null }), env({ notes: { text: NOTE } }), env({ notes: 0 }), env({ extra: OTHER_NOTE })]
  const unsigned = env(); delete unsigned.signature
  const noField = env(); delete noField.notes
  envelopes.push(unsigned, noField)

  // 2) Una ficha guardada antes: qué nota se saca y con qué fecha.
  const records = [
    { myRating: env({ notes: NOTE }), rating: 3 },
    { myRating: env({ notes: NOTE }), rating: 3, notes: 'anterior', notesAt: T - 1 },
    { myRating: env({ notes: NOTE }), rating: 3, notes: 'posterior', notesAt: T + 1 },
    { myRating: env({ notes: NOTE }), rating: 3, notes: 'misma fecha', notesAt: T },
    { myRating: env({ notes: { text: NOTE } }), rating: 3, notes: 'la de la ficha' },
    { myRating: env(), rating: 3, notes: '' },
    { myRating: env(), rating: 3, notes: 'x', notesAt: T + 9 },
    { notes: 'sin calificar' },
    { endorsements: [env({ ratedBy: 'A', notes: OTHER_NOTE }), env({ ratedBy: 'B' })] },
    { nickname: 'Ana' }
  ].map((r) => ({ publickey: subject, lastSeen: T, ...r }))

  // 3) Entre dos notas.
  const newer = [
    [{ notes: 'a', notesAt: 5 }, { notes: 'b', notesAt: 6 }, false],
    [{ notes: 'a', notesAt: 5 }, { notes: 'b', notesAt: 5 }, true],
    [{ notes: '', notesAt: 7 }, { notes: 'b', notesAt: 6 }, true],
    [{ notes: 'a', notesAt: 5 }, { notes: 'b' }, true],
    [{ notes: 'a' }, { notes: 'b' }, true],
    [{ notes: 'a' }, { notes: 'b' }, false],
    [{ notes: 'a' }, {}, true],
    [{}, { notes: 'b' }, false],
    [{}, { notes: 'b', notesAt: 1 }, false]
  ].map(([a, b, bIsNewer]) => ({ a, b, bIsNewer, out: newerNote(a, b, bIsNewer) }))

  // 4) Lo que hacen `setRating` y `setPeerNotes`, uno detrás de otro.
  const writes = []
  for (const ops of [
    [['rate', 4, NOTE]],
    [['rate', 4.5, NOTE]],
    [['rate', 0, NOTE]],
    [['rate', 0, '']],
    [['rate', 4, ''], ['rate', 0, NOTE]],
    [['rate', 4, NOTE], ['rate', 3, '']],
    [['note', NOTE], ['rate', 0, 'otra']],
    [['note', NOTE], ['rate', 0, '']],
    [['rate', 4, NOTE], ['note', '']],
    [['rate', 2, ''], ['note', NOTE]],
    [['rate', 9, 'x'.repeat(600)]]
  ]) {
    const d = await device({})
    for (const [op, a, b] of ops) {
      if (op === 'rate') await d.h.setRating({ publickey: subject, rating: a, notes: b })
      else await d.h.setPeerNotes({ publickey: subject, notes: a })
    }
    const { mine } = await d.h.getRatingsForSubject({ subject })
    const rec = d.record(subject)
    writes.push({ ops, notes: rec.notes ?? null, rating: rec.rating ?? null, mine: mine && { rating: mine.rating, notes: mine.notes } })
  }

  // 5) Lo que ya estaba guardado (`remote: null`) y fundir con otro aparato de la misma persona.
  const base = { publickey: subject, firstSeen: 1000 }
  const withNote = await rate(old, subject, 3, NOTE, T)
  const later = await rate(old, subject, 2, NOTE, T + 5000)
  const clean = await rate(old, subject, 4, '', T + 100)
  const cleanUnsigned = withoutNote(await rate(old, subject, 1, NOTE, T + 200))
  const forged = { ...later, rating: 5 }
  const merge = []
  for (const [name, local, remote] of [
    ['stored with a note', { ...base, lastSeen: T, rating: 3, notes: NOTE, myRating: withNote }, null],
    ['stored with a fraction', { ...base, lastSeen: T, rating: 4.5, myRating: await rate(old, subject, 4.5, NOTE, T) }, null],
    ['old device, later', { ...base, lastSeen: T + 200, rating: 4, notes: 'de antes', notesAt: T + 100, myRating: clean }, { ...base, lastSeen: T + 5000, rating: 2, notes: NOTE, myRating: later }],
    ['old device, earlier, seen later', { ...base, lastSeen: T + 200, rating: 4, notes: 'de antes', notesAt: T + 100, myRating: clean }, { ...base, lastSeen: T + 9000, rating: 3, notes: NOTE, myRating: withNote }],
    ['record not here', null, { ...base, lastSeen: T, rating: 3, notes: NOTE, myRating: withNote }],
    ['erased here before the update', { ...base, lastSeen: T + 200, rating: 4, notes: '', myRating: clean }, { ...base, lastSeen: T, rating: 3, notes: NOTE, myRating: withNote }],
    ['erased here', { ...base, lastSeen: T, notes: '', notesAt: T + 50 }, { ...base, lastSeen: T + 9000, notes: NOTE, notesAt: T }],
    ['newer note on a record seen before', { ...base, lastSeen: T + 9000, notes: 'vieja', notesAt: T }, { ...base, lastSeen: 1, notes: NOTE, notesAt: T + 1 }],
    ['waiting to be signed', { ...base, lastSeen: T }, { ...base, lastSeen: T + 300, rating: 1, notes: NOTE, notesAt: T + 200, myRating: cleanUnsigned }],
    ['forged', { ...base, lastSeen: T + 200, rating: 4, myRating: clean }, { ...base, lastSeen: T + 1, rating: 5, myRating: forged }]
  ]) {
    const d = await device(local ? { [subject]: local } : {})
    if (remote) await d.receive({ [subject]: remote })
    const { mine } = await d.h.getRatingsForSubject({ subject })
    const rec = d.record(subject)
    merge.push({ name, local, remote, notes: rec.notes ?? null, notesAt: rec.notesAt ?? null, rating: rec.rating ?? null, mine: mine && { rating: mine.rating, notes: mine.notes, issuedAt: mine.issuedAt } })
  }

  // 6) La opinión de otra persona: cuenta aquí, sin su nota, y solo se reenvía si vino sin ella.
  const endorsements = []
  for (const [name, e] of [
    ['with a note', await rate(rater, subject, 2, OTHER_NOTE, T)],
    ['with a note that is not text', await rate(rater, subject, 2, { text: OTHER_NOTE }, T)],
    ['with a field nobody signed', { ...await rate(rater, subject, 2, '', T), extra: OTHER_NOTE }],
    ['without note', await rate(rater, subject, 2, '', T)]
  ]) {
    const d = await device({})
    const { merged } = await d.h.mergeEndorsements({ subject, endorsements: [e] })
    endorsements.push({ name, envelope: e, merged, kept: d.record(subject).endorsements, answered: (await d.h.getRatingsForSubject({ subject })).endorsements })
  }

  return {
    subject, note: NOTE, otherNote: OTHER_NOTE,
    envelopes: envelopes.map((e) => ({ in: e, clean: withoutNote(e), shareable: shareable(e) })),
    records: records.map((r) => ({ in: r, out: takeNotesOut(r) })),
    newer, writes, merge, endorsements
  }
}
