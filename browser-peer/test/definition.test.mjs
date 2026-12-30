import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { completeFromCopy, resumePieces, recoverPieces, expectedChecksum, definitionLink, createDefinition, parse, verify, fromCode, iceServers, signaling, testPeer } from '../site/definition.mjs'

const code = readFileSync(
  new URL(
    '../../app/src/test/resources/browser-peer-code.txt',
    import.meta.url,
  ),
  'utf8',
).trim()
const bytes = Buffer.from(fromCode(code))
test('exact public Chunks grammar, including one-byte tail', async () => {
  const plan = await parse(bytes)
  const data = Uint8Array.from({ length: plan.length }, (_, i) => i % 256)
  await verify(plan, data)
  data[data.length - 1] = 1
  await assert.rejects(verify(plan, data))
})
test('payload verification stops at the piece where its session expires', async () => {
  const plan = await parse(bytes)
  const data = Uint8Array.from({ length: plan.length }, (_, i) => i % 256)
  let checkpoints = 0
  await assert.rejects(verify(plan, data, () => ++checkpoints < 4))
  assert.equal(checkpoints, 4)
  await verify(plan, data, () => true)
})
test('reject hidden extensions, private keys, noncanonical lengths, traversal, truncation and excess', async () => {
  const text = bytes.toString('latin1')
  for (const value of [
    text.replace('d4:info', 'd8:announce12:wss://secret4:info'),
    text.slice(0, -2) + '7:privatei1eee',
    text.replace('131073', '0131073'),
    text.replace('example.bin', '../mple.bin'),
    text.replace('16384', '16383'),
    text.replace('131073', '67108865'),
    text.slice(0, -1),
    text + 'e',
  ])
    await assert.rejects(parse(Buffer.from(value, 'latin1')))
  assert.throws(() => fromCode('magnet:?xt=urn:btih:bad'))
  assert.throws(() => fromCode(code.slice(0, 30) + ' ' + code.slice(30)))
  assert.throws(() => fromCode('chunks-peer-v1:YR=='))
  await assert.rejects(parse(Buffer.from(text.replace('11:example.bin', '14:ï»¿example.bin'), 'latin1')))
})
test('canonical WSS only, no credentials, query, fragment or rewritten path', () => {
  assert.equal(
    signaling('wss://example.org/announce'),
    'wss://example.org/announce',
  )
  for (const value of [
    'ws://a/b',
    'https://a/b',
    'wss://user:pass@a/b',
    'wss://a/b?k=secret',
    'wss://a/b#secret',
    'wss://a/../b',
    'wss://a/tenant/',
    'wss://a/%2e/b',
  ])
    assert.throws(() => signaling(value))
})

test('connection checks use a fresh swarm and only the generated piece matches', async () => {
  const first = await testPeer()
  const second = await testPeer()
  const plan = await parse(fromCode(first.code))
  assert.equal(plan.length, 16384)
  assert.notEqual(first.code, second.code)
  await verify(plan, first.data)
  await assert.rejects(verify(plan, second.data))
})

test('offline creation reproduces Android bytes and refuses unsafe names or cancellation', async () => {
  const data = Uint8Array.from({ length: 131073 }, (_, i) => i % 256)
  const built = await createDefinition(data, 'example.bin')
  assert.equal(built.code, code)
  await verify(built.plan, data)
  for (const name of ['', '../source', 'dir/file', 'bad.', 'a\n', 'a'.repeat(256), '雪'.repeat(86), 'x ', 'x\u202ey', 'x\ud800'])
    await assert.rejects(createDefinition(data, name))
  await assert.rejects(createDefinition(data, 'file', () => false))
  await assert.rejects(createDefinition(new Uint8Array(), 'file'))
  const max = new Uint8Array(64 * 1024 * 1024)
  const large = await createDefinition(max, 'large.bin')
  await verify(await parse(fromCode(large.code)), max)
  const compact = await createDefinition(max, 'large.bin', () => true, true)
  assert(compact.code.length <= 1024)
  assert.notEqual(compact.plan.hash, large.plan.hash)
  await verify(await parse(fromCode(compact.code)), max)
  const worst = await createDefinition(max.subarray(0, 24 * 1024 * 1024), 'x'.repeat(120), () => true, true)
  assert(worst.code.length <= 1024)
})

test('Android compact UTF-8 name uses byte length and a sixteen-piece budget', async () => {
  const name = '雪'.repeat(85)
  const data = new Uint8Array(16 * 16384 + 1)
  const { plan, code } = await createDefinition(data, name, () => true, true)
  assert.equal(plan.chunk, 32768)
  assert.equal(plan.hash, '960d3dda664e4d41e93cfb69386d0d775449643f')
  assert.equal(plan.name, name)
  assert(code.length <= 1024)
  assert(Buffer.from(plan.bytes).includes(Buffer.from('4:name255:')))
  await verify(await parse(fromCode(code)), data)
})

test('public links carry only a short code on the HTTPS root', () => {
  const root = 'https://peer.example/'
  assert.equal(definitionLink(root, code), root + '#' + code)
  for (const page of ['http://peer.example/', 'https://user@peer.example/', root + 'token', root + '?a', root + '#b'])
    assert.throws(() => definitionLink(page, code))
  for (const extra of ['&tracker=wss://tracker.example/', '#', 'A'.repeat(2048)])
    assert.throws(() => definitionLink(root, code + extra))
})

test('checksum lists bind the exact public name and reject ambiguous input in full', () => {
  const digest = 'a1'.repeat(32)
  const name = 'Track 1.ogg'
  const row = digest.toUpperCase() + ' *' + name
  assert.equal(expectedChecksum('', name), '')
  assert.equal(expectedChecksum(digest, name), digest)
  assert.equal(expectedChecksum('\uFEFF' + row + '\r\n' + digest + '  other\n', name), digest)
  assert.equal(expectedChecksum(row, name.toLowerCase()), null)
  for (const bad of [row, 'x', digest + '  ../other', digest + '  a\u202eb', ' '.repeat(4096)])
    assert.equal(expectedChecksum(row + '\n' + bad, name), null)
})

test('rebuild complete verified pieces including the one-byte tail and honor cancellation', async () => {
  const plan = await parse(bytes)
  const data = Uint8Array.from({ length: plan.length }, (_, i) => i % 256)
  const first = new Blob([data.subarray(0, -1)])
  const damaged = data.slice()
  damaged[0] ^= 1
  const second = new Blob([damaged])
  const recovered = await recoverPieces(plan, [first, second], () => true)
  assert.deepEqual(recovered.data, data)
  assert.equal(recovered.used[1], 1)
  await assert.rejects(recoverPieces(plan, [first, first], () => true))
  await assert.rejects(recoverPieces(plan, [second, new Blob([data, 'x'])], () => true))
  let checks = 0
  await assert.rejects(recoverPieces(plan, [first, second], () => ++checks < 3))
})

test('four donors can supply disjoint pieces and a missing final byte blocks recovery', async () => {
  const plan = await parse(bytes)
  const data = Uint8Array.from({ length: plan.length }, (_, i) => i % 256)
  const files = Array.from({ length: 4 }, (_, index) => {
    const copy = data.slice()
    for (let i = 0; i < copy.length; i += plan.chunk)
      if ((i / plan.chunk) % 4 !== index) copy[i] ^= 1
    return new Blob([copy])
  })
  const result = await recoverPieces(plan, files, () => true)
  assert.deepEqual(result.data, data)
  assert.deepEqual(result.used, [3, 2, 2, 2])
  await assert.rejects(recoverPieces(plan, files.map(f => f.slice(0, -1)), () => true), /1.*131072–131072/)
  for (const bad of [[files[0]], [...files, files[0]]])
    await assert.rejects(recoverPieces(plan, bad, () => true))
})

test('resume admits only complete pieces at their verified offsets', async () => {
  const plan = await parse(bytes)
  const data = Uint8Array.from({ length: plan.length }, (_, i) => i % 256)
  const scan = file => resumePieces(plan, file, () => true)
  assert.equal((await scan(new Blob([data]))).reused, data.length)
  data[0] ^= 1
  const partial = await scan(new Blob([data]))
  assert.deepEqual([...partial.pieces.keys()], [1,2,3,4,5,6,7,8])
  assert.equal(partial.reused, 114689)
  assert.equal(partial.pieces.get(8).length, 1)
  assert.equal((await scan(new Blob([data.slice(0,32767)]))).reused, 0)
  await assert.rejects(scan(new Blob([data,data])))
  await assert.rejects(resumePieces(plan, new Blob([data]), () => false))
})

test('resume combines verified offsets without counting duplicates or filling a gap', async () => {
  const plan = await parse(bytes)
  const data = Uint8Array.from({ length: plan.length }, (_, i) => i % 256)
  const first = new Blob([data.slice(0, 16384)])
  data[0] ^= 1
  const second = new Blob([data.slice(0, -1)])
  const scan = extras => resumePieces(plan, first, () => true, extras)
  const result = await scan([first, second, second])
  assert.deepEqual(result.used, [1, 0, 7, 0])
  assert.equal(result.reused, 131072)
  assert.equal(result.pieces.has(8), false)
  for (const bad of [[first, first, first, second], [new Blob()], [new Blob([data, data])]])
    await assert.rejects(scan(bad))
  let live = true
  const interrupted = { size: second.size, slice(...args) { live = false; return second.slice(...args) } }
  await assert.rejects(resumePieces(plan, first, () => live, [interrupted]))
})

test('offline finish combines complementary files without adding any bytes to a reconnect', async () => {
  const plan = await parse(bytes)
  const data = Uint8Array.from({ length: plan.length }, (_, i) => i % 256)
  const damaged = data.slice()
  damaged[0] ^= 1
  damaged[plan.length - 1] ^= 1
  const { pieces } = await resumePieces(plan, new Blob([damaged]), () => true)
  const snapshot = new Map(pieces)
  const prefix = new Blob([data.slice(0, plan.chunk)])
  const other = data.slice()
  other[0] ^= 1
  const tail = new Blob([other])
  const finish = files => completeFromCopy(plan, pieces, null, [prefix, ...files], () => true)
  const partial = await finish([prefix])
  assert.equal(partial.missing, plan.length % plan.chunk || plan.chunk)
  assert.equal(partial.data, undefined)
  assert.deepEqual([...partial.added.keys()], [0])
  assert.deepEqual(pieces, snapshot)
  const unchanged = await completeFromCopy(plan, pieces, partial.added, [prefix], () => true)
  assert.equal(unchanged.added.size, 0)
  assert.equal(unchanged.missing, partial.missing)
  assert.deepEqual((await completeFromCopy(plan, pieces, partial.added, [tail], () => true)).data, data)
  assert.deepEqual([...partial.added.keys()], [0])
  assert.deepEqual((await finish([tail])).data, data)
  await assert.rejects(finish([prefix, prefix, prefix, tail]))
  await assert.rejects(finish([new Blob([data, data])]))
  let live = true
  const interrupted = { size: tail.size, slice(...args) { live = false; return tail.slice(...args) } }
  await assert.rejects(completeFromCopy(plan, pieces, partial.added, [prefix, interrupted], () => live))
  assert.deepEqual(pieces, snapshot)
})

test('a STUN service is only the one named, and never a relay or an address with extra parts', () => {
  assert.deepEqual(iceServers('  '), [])
  for (const value of ['stun.example.org:3478', ' stun:stun.example.org:3478 '])
    assert.deepEqual(iceServers(value), [{ urls: 'stun:stun.example.org:3478' }])
  for (const value of ['stun.example.org', 'turn:relay.example.org:3478', 'user@stun.example.org:1', 'a..b:1',
    'stun.example.org:0', 'stun.example.org:65536', 'stun.example.org:1?transport=tcp', 'a b:1'])
    assert.throws(() => iceServers(value), undefined, value)
})
