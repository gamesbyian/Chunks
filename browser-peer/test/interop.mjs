import { firefox, chromium } from 'playwright'
import fs from 'node:fs'
import https from 'node:https'
import { createHash } from 'node:crypto'
import Tracker from 'bittorrent-tracker/server'
import assert from 'node:assert/strict'
import { fileURLToPath } from 'node:url'
import { execFileSync } from 'node:child_process'
import os from 'node:os'
const root = fileURLToPath(new URL('../dist/', import.meta.url))
const dir = fs.mkdtempSync(os.tmpdir() + '/chunks-peer-')
execFileSync(
  'openssl',
  [
    'req',
    '-x509',
    '-nodes',
    '-newkey',
    'rsa:2048',
    '-keyout',
    'key.pem',
    '-out',
    'cert.pem',
    '-days',
    '1',
    '-subj',
    '/CN=localhost',
    '-addext',
    'subjectAltName=IP:127.0.0.1',
  ],
  { cwd: dir, stdio: 'pipe' },
)
const key = fs.readFileSync(dir + '/key.pem')
const cert = fs.readFileSync(dir + '/cert.pem')
fs.unlinkSync(dir + '/key.pem')
fs.unlinkSync(dir + '/cert.pem')
fs.rmdirSync(dir)
const server = https.createServer({ key, cert }, (req, res) => {
  const file = req.url === '/' ? 'index.html' : req.url.slice(1)
  if (
    !/^[\w.-]+$/.test(file) ||
    !fs.statSync(root + file, { throwIfNoEntry: false })?.isFile()
  )
    return res.writeHead(404).end()
  res.setHeader(
    'Content-Type',
    file.endsWith('.html')
      ? 'text/html'
      : file.endsWith('.css')
        ? 'text/css'
        : 'text/javascript',
  )
  res.end(fs.readFileSync(root + file))
})
const tracker = new Tracker({
  http: false,
  udp: false,
  ws: { noServer: true },
  stats: false,
})
let connects = 0
const sockets = new Set()
server.on('upgrade', (req, socket, head) =>
  tracker.ws.handleUpgrade(req, socket, head, (ws) => {
    assert.equal(req.url, '/announce')
    connects++
    sockets.add(ws)
    ws.once('close', () => sockets.delete(ws))
    tracker.ws.emit('connection', ws, req)
  }),
)
await new Promise((r) => server.listen(0, '127.0.0.1', r))
const host = '127.0.0.1:' + server.address().port
const data = Buffer.from(Array.from({ length: 131073 }, (_, i) => i % 256))
const pieces = []
for (let i = 0; i < data.length; i += 16384)
  pieces.push(
    createHash('sha1')
      .update(data.subarray(i, i + 16384))
      .digest(),
  )
const def = Buffer.concat([
  Buffer.from(
    'd4:infod6:lengthi131073e4:name11:example.bin12:piece lengthi16384e6:pieces180:',
  ),
  ...pieces,
  Buffer.from('ee'),
])
const code = fs
  .readFileSync(
    new URL(
      '../../app/src/test/resources/browser-peer-code.txt',
      import.meta.url,
    ),
    'utf8',
  )
  .trim()
assert.equal(code, 'chunks-peer-v1:' + def.toString('base64'))
const checkBlocked = process.env.CHUNKS_NO_ICE_CHROMIUM
const browser = checkBlocked ? await chromium.launch({ executablePath: checkBlocked }) : await firefox.launch({
  firefoxUserPrefs: {
    'media.peerconnection.ice.loopback': true,
    'media.peerconnection.ice.force_interface': 'lo',
    'media.peerconnection.ice.obfuscate_host_addresses': false,
  },
})
async function exercise() {
  const page = async (role, bytes, image) => {
    const p = await browser.newPage({ ignoreHTTPSErrors: true })
    p.on('pageerror', (err) => console.log(err.message))
    await p.addInitScript(() => {
      window.ice = []
      window.connections = []
      window.RTCPeerConnection = class extends RTCPeerConnection {
        constructor(conf) {
          super(conf)
          window.ice.push(this.getConfiguration().iceServers)
          window.connections.push(this)
        }
      }
    })
    await p.route('**/*', (route) =>
      new URL(route.request().url()).host === host
        ? route.continue()
        : route.abort(),
    )
    await p.goto('https://' + host + '/')
    await p.fill('#tracker', 'wss://' + host + '/announce')
    await p.selectOption('#role', role)
    if (bytes) {
      await p.setInputFiles('#payload', {
        name: 'example.bin',
        mimeType: 'application/octet-stream',
        buffer: bytes,
      })
      if (role === 'create') await p.fill('#publicName', 'example.bin')
      else await p.setInputFiles('#definition', {
        name: 'x.torrent',
        mimeType: 'application/x-bittorrent',
        buffer: def,
      })
    } else if (image) await p.setInputFiles('#qr', image)
    else if (role !== 'test') await p.fill('#code', code)
    await p.click('#review')
    await p.waitForFunction(() => {
      const status = document.querySelector('#status').textContent
      return status !== 'Checking locally…' && status !== 'No connection started.'
    })
    console.log(role, await p.textContent('#status'))
    return p
  }
  const creator = await page('create', data)
  assert.equal(await creator.inputValue('#generated'), code)
  assert.equal(await creator.isVisible('#start'), false)
  assert.equal(await creator.isDisabled('#tracker'), true)
  const [torrentDownload] = await Promise.all([creator.waitForEvent('download'), creator.click('#download')])
  assert.deepEqual(fs.readFileSync(await torrentDownload.path()), def)
  assert.equal(await creator.isVisible('#displayQr'), false)
  await creator.click('#showQr')
  await creator.waitForSelector('#saveQr', { timeout: 5000 })
  const [qrDownload] = await Promise.all([creator.waitForEvent('download'), creator.click('#saveQr')])
  const png = fs.readFileSync(await qrDownload.path())
  const fromPng = await page('receive', null, { name: 'code.png', mimeType: 'image/png', buffer: png })
  assert.match(await fromPng.textContent('#details'), /01dd74b7f34b9ee6f8cce17fdfc2cf96d45f9e58/)
  await fromPng.close()
  assert.deepEqual(await creator.evaluate(() => window.ice), [])
  assert.equal(connects, 0)
  await creator.fill('#createdTracker', 'wss://' + host + '/announce?secret=1')
  await creator.click('#reviewSeed')
  assert.equal(await creator.isVisible('#start'), false)
  assert.equal(await creator.inputValue('#generated'), code)
  assert.equal(connects, 0)
  await creator.click('#stop')
  assert.equal(await creator.inputValue('#createdTracker'), '')
  assert.equal(await creator.inputValue('#generated'), '')
  assert.equal(await creator.getAttribute('#saveQr', 'href'), null)
  assert.equal(await creator.isVisible('#displayQr'), false)
  assert.equal(await creator.getAttribute('#download', 'href'), null)
  await creator.close()
  const offline = await page('verify', data)
  assert.match(await offline.textContent('#status'), /All pieces match/)
  assert.equal(await offline.isVisible('#start'), false)
  assert.equal(await offline.isDisabled('#tracker'), true)
  assert.equal(await offline.inputValue('#generated'), code)
  const [saved] = await Promise.all([offline.waitForEvent('download'), offline.click('#download')])
  assert.deepEqual(fs.readFileSync(await saved.path()), def)
  await offline.click('#showQr')
  await offline.waitForSelector('#saveQr')
  await offline.click('#stop')
  assert.equal(await offline.inputValue('#generated'), '')
  assert.equal(await offline.inputValue('#payload'), '')
  await offline.close()
  const mismatch = await page('verify', Buffer.alloc(data.length))
  assert.match(await mismatch.textContent('#status'), /match unconfirmed/)
  assert.equal(await mismatch.isVisible('#start'), false)
  assert.equal(await mismatch.isVisible('#created'), false)
  await mismatch.close()
  const wrong = await page('seed', Buffer.alloc(data.length))
  assert.equal(await wrong.isVisible('#start'), false)
  await wrong.close()
  const direct = await page('seed', data)
  assert.equal(await direct.isVisible('#start'), true)
  await direct.close()
  const seed = await page('verify', data)
  await seed.fill('#createdTracker', 'wss://' + host + '/announce')
  await seed.click('#reviewSeed')
  await seed.waitForSelector('#start')
  assert.equal(await seed.inputValue('#generated'), code)
  const pasted = await page('receive')
  assert.equal(await pasted.isVisible('#start'), true)
  await pasted.click('#stop')
  await pasted.close()
  const bad = await page('receive', null, {
    name: 'bad.png', mimeType: 'image/png', buffer: def,
  })
  assert.equal(await bad.isVisible('#start'), false)
  await bad.close()
  const receive = await page('receive', null, fileURLToPath(new URL('peer.png', import.meta.url)))
  assert.match(await receive.textContent('#details'), /01dd74b7f34b9ee6f8cce17fdfc2cf96d45f9e58/)
  assert.equal(connects, 0)
  assert.deepEqual(await seed.evaluate(() => window.ice), [])
  assert.deepEqual(await receive.evaluate(() => window.ice), [])
  assert.equal(await receive.isVisible('#disconnect'), false)
  assert.equal(await receive.getAttribute('#saveDefinition', 'href'), null)
  await seed.click('#start', { timeout: 3000 })
  if (checkBlocked) {
    await seed.waitForFunction(() => document.querySelector('#status').textContent.includes('No direct WebRTC address'))
    assert.equal(connects, 0)
    assert.equal(await seed.inputValue('#payload'), '')
    assert.equal(await seed.inputValue('#tracker'), '')
    assert.deepEqual(await seed.evaluate(() => window.ice), [[]])
    console.log('No direct address, no tracker contact')
    return
  }
  await seed.waitForTimeout(1200)
  await receive.click('#start', { timeout: 3000 })
  for (let i = 0; i < 15 && !(await receive.isVisible('#save')); i++) {
    await receive.waitForTimeout(1000)
    console.log(
      connects,
      await seed.textContent('#status'),
      await receive.textContent('#status'),
    )
  }
  assert(await receive.isVisible('#save'))
  assert.equal(sockets.size, 2)
  assert.equal(await seed.isVisible('#disconnect'), false)
  await receive.click('#disconnect')
  await receive.waitForFunction(() => document.querySelector('#status').textContent.includes('Sharing stopped'))
  await receive.waitForFunction(() => window.connections.every(pc => pc.signalingState === 'closed'))
  for (let i = 0; i < 50 && sockets.size > 1; i++) await receive.waitForTimeout(100)
  assert.equal(sockets.size, 1)
  const [definition] = await Promise.all([receive.waitForEvent('download'), receive.click('#saveDefinition')])
  assert.deepEqual(fs.readFileSync(await definition.path()), def)
  const downloading = receive.waitForEvent('download')
  await receive.click('#save')
  const download = await downloading
  assert.deepEqual(fs.readFileSync(await download.path()), data)
  console.log(
    'MATCH',
    data.length,
    createHash('sha256').update(data).digest('hex'),
  )
  for (const peer of [seed, receive]) {
    const configs = await peer.evaluate(() => window.ice)
    assert(configs.length > 0 && configs.every((list) => list.length === 0))
  }
  const digest = createHash('sha256').update(data).digest('hex')
  assert.equal(await seed.textContent('#digest'), digest)
  assert.equal(await receive.textContent('#digest'), digest)
  await receive.fill('#otherDigest', digest.slice(0, 63))
  assert.match(await receive.textContent('#compared'), /64 hexadecimal/)
  await receive.fill('#otherDigest', 'a'.repeat(64))
  assert.match(await receive.textContent('#compared'), /Different/)
  await receive.fill('#otherDigest', digest.toUpperCase())
  assert.match(await receive.textContent('#compared'), /values match/)
  assert.equal(connects, 2)
  await seed.click('#stop')
  await receive.click('#stop')
  assert(!(await receive.isVisible('#save')))
  assert.equal(await receive.getAttribute('#saveDefinition', 'href'), null)
  assert.equal(await receive.isVisible('#disconnect'), false)
  assert.equal(await receive.inputValue('#qr'), '')
  assert.equal(await receive.textContent('#digest'), '')
  assert.equal(await receive.inputValue('#otherDigest'), '')
  assert.equal(await receive.isVisible('#comparison'), false)

  const probe = await page('test')
  assert.equal(await probe.isVisible('#payload'), false)
  const temporary = await probe.inputValue('#testCode')
  assert.match(temporary, /^chunks-peer-v1:/)
  await receive.fill('#tracker', 'wss://' + host + '/announce')
  await receive.fill('#code', temporary)
  await receive.click('#review')
  await receive.waitForSelector('#start')
  assert.equal(await receive.textContent('#title'), 'chunks-test.bin')
  assert.equal(await receive.isVisible('#comparison'), false)
  assert.equal(connects, 2)
  await probe.click('#start')
  await probe.waitForTimeout(1200)
  await receive.click('#start')
  await receive.waitForSelector('#save', { timeout: 20000 })
  assert.match(await receive.textContent('#status'), /Verified 16384 bytes/)
  assert.equal(connects, 4)
  await probe.click('#stop')
  assert.equal(await probe.inputValue('#testCode'), '')
  await receive.click('#stop')
  console.log('MATCH generated test peer 16384')

  const large = Buffer.alloc(1024 * 1024 + 1, 37)
  const original = { name: 'unshared-name', mimeType: 'application/octet-stream', buffer: large }
  await seed.selectOption('#role', 'create')
  await seed.selectOption('#pieceMode', 'compact')
  await seed.setInputFiles('#payload', original)
  await seed.click('#review')
  await seed.click('#showQr')
  const [compactPng] = await Promise.all([seed.waitForEvent('download'), seed.click('#saveQr')])
  const compactCode = await seed.inputValue('#generated')
  assert(compactCode.length <= 1024)
  await seed.fill('#createdTracker', 'wss://' + host + '/announce')
  await seed.click('#reviewSeed')
  await seed.waitForSelector('#start')
  assert.equal(await seed.isDisabled('#createdTracker'), true)
  assert.equal(await seed.inputValue('#generated'), compactCode)
  await receive.setInputFiles('#qr', {
    name: 'compact.png', mimeType: 'image/png', buffer: fs.readFileSync(await compactPng.path()),
  })
  await receive.fill('#tracker', 'wss://' + host + '/announce')
  await receive.click('#review')
  await receive.waitForSelector('#start')
  assert.equal(await receive.textContent('#details').then(t => t.split('V1 · ')[1]),
    await seed.textContent('#details').then(t => t.split('V1 · ')[1]))
  for (const peer of [seed, receive]) assert.equal(await peer.textContent('#title'), 'shared.bin')
  assert.equal(connects, 4)
  await seed.click('#start')
  await seed.waitForTimeout(1200)
  await receive.click('#start')
  await receive.waitForSelector('#save', { timeout: 25000 })
  const [received] = await Promise.all([receive.waitForEvent('download'), receive.click('#save')])
  assert.deepEqual(fs.readFileSync(await received.path()), large)
  await seed.waitForFunction(() => document.querySelector('#status').textContent.includes('Receipt unknown'))
  const compactDigest = createHash('sha256').update(large).digest('hex')
  assert.equal(await receive.textContent('#digest'), compactDigest)
  assert.equal(await seed.textContent('#digest'), compactDigest)
  console.log('MATCH compact QR', large.length)
}
try {
  await exercise()
} finally {
  await browser.close()
  server.close()
  tracker.ws.close()
}
