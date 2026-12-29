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
const mixed = process.env.CHUNKS_MIXED_BROWSER
assert([undefined, 'firefox', 'chromium'].includes(mixed), 'Choose the sending browser')
assert(!(mixed && checkBlocked))
const primary = checkBlocked ? await chromium.launch({ executablePath: checkBlocked }) : await firefox.launch({
  firefoxUserPrefs: {
    'media.peerconnection.ice.loopback': true,
    ...(mixed ? {} : { 'media.peerconnection.ice.force_interface': 'lo' }),
    'media.peerconnection.ice.obfuscate_host_addresses': false,
  },
})
const secondary = mixed ? await chromium.launch() : primary
const [browser, receiver] = mixed === 'chromium' ? [secondary, primary] : [primary, secondary]
console.log('Seed and receiver', browser.version(), receiver.version())
async function exercise() {
  const page = async (role, bytes, image, expected, second) => {
    const p = await (['receive','resume'].includes(role) ? receiver : browser).newPage({ ignoreHTTPSErrors: true })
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
    if (second) await p.setInputFiles('#secondCopy', (Array.isArray(second) ? second : [second]).map((buffer, i) =>
      ({ name: 'other' + i + '.bin', mimeType: 'application/octet-stream', buffer })))
    if (expected) await p.fill('#expected', expected)
    await p.click('#review')
    await p.waitForFunction(() => {
      const status = document.querySelector('#status').textContent
      return status !== 'Checking locally…' && status !== 'No connection started.'
    })
    console.log(role, await p.textContent('#status'))
    return p
  }
  const creator = await page('create', data)
  const expected = createHash('sha256').update(data).digest('hex')
  assert.equal(await creator.textContent('#digest'), expected)
  const malformed = await page('receive', null, null, expected + '0')
  assert.match(await malformed.textContent('#status'), /64 hexadecimal/)
  assert.equal(await malformed.isVisible('#start'), false)
  await malformed.close()
  assert.equal(await creator.inputValue('#generated'), code)
  assert.equal(await creator.isVisible('#start'), false)
  assert.equal(await creator.isDisabled('#tracker'), true)
  assert.equal(await creator.inputValue('#publicLink'), '')
  await creator.click('#makeLink')
  const link = await creator.inputValue('#publicLink')
  assert.equal(link, 'https://' + host + '/#' + code)
  const linked = await browser.newPage({ ignoreHTTPSErrors: true })
  const requests = []
  linked.on('request', req => requests.push(req.url()))
  await linked.goto(link)
  assert.equal(linked.url(), 'https://' + host + '/')
  assert.equal(await linked.inputValue('#role'), 'inspect')
  assert.equal(await linked.inputValue('#code'), code)
  assert.equal(await linked.inputValue('#tracker'), '')
  assert.equal(await linked.isVisible('#created'), false)
  await linked.click('#review')
  await linked.waitForSelector('#prepareReceive')
  assert.equal(await linked.inputValue('#generated'), code)
  await linked.evaluate(() => { location.hash = 'chunks-peer-v1:QQ==' })
  await linked.waitForFunction(() => !location.hash)
  assert.equal(await linked.inputValue('#generated'), code)
  assert(requests.every(url => !url.includes('chunks-peer')))
  assert.equal(sockets.size, 0)
  await linked.click('#stop')
  assert.equal(await linked.inputValue('#publicLink'), '')
  await linked.close()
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
  const inspector = await page('inspect', null, { name: 'code.png', mimeType: 'image/png', buffer: png })
  assert.equal(await inspector.isDisabled('#tracker'), true)
  assert.equal(await inspector.isVisible('#payload'), false)
  assert.equal(await inspector.isVisible('#reviewSeed'), false)
  assert.equal(await inspector.isVisible('#comparison'), false)
  assert.equal(await inspector.inputValue('#generated'), code)
  assert.match(await inspector.textContent('#status'), /01dd74b7f34b9ee6f8cce17fdfc2cf96d45f9e58/)
  const [recovered] = await Promise.all([inspector.waitForEvent('download'), inspector.click('#download')])
  assert.deepEqual(fs.readFileSync(await recovered.path()), def)
  await inspector.click('#prepareReceive')
  assert.equal(await inspector.inputValue('#role'), 'receive')
  assert.equal(await inspector.inputValue('#tracker'), '')
  assert.equal(await inspector.inputValue('#code'), code)
  assert.equal(await inspector.inputValue('#qr'), '')
  assert.equal(await inspector.isVisible('#start'), false)
  await inspector.fill('#tracker', 'wss://' + host + '/announce')
  await inspector.click('#review')
  await inspector.waitForSelector('#start')
  assert.match(await inspector.textContent('#details'), /01dd74b7f34b9ee6f8cce17fdfc2cf96d45f9e58/)
  assert.deepEqual(await inspector.evaluate(() => window.ice), [])
  await inspector.close()
  console.log('MATCH offline QR to exact torrent and separate Receive review')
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
  const sums = '0'.repeat(64) + '  another.bin\n' + expected.toUpperCase() + ' *example.bin\n'
  const ambiguous = await page('receive', null, null, sums + sums)
  assert.match(await ambiguous.textContent('#status'), /unique SHA256SUMS/)
  assert.equal(await ambiguous.isVisible('#start'), false)
  assert.deepEqual(await ambiguous.evaluate(() => window.ice), [])
  await ambiguous.close()
  const offline = await page('verify', data, null, sums)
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
  const damaged = Buffer.from(data)
  damaged[0] ^= 1
  const prefix = data.subarray(0, 16384)
  const repairedPage = await page('repair', damaged, null, sums, prefix)
  assert.match(await repairedPage.textContent('#status'), /selection order: 8, 1/)
  assert.equal(await repairedPage.textContent('#digest'), expected)
  const [rebuilt] = await Promise.all([repairedPage.waitForEvent('download'), repairedPage.click('#save')])
  assert.deepEqual(fs.readFileSync(await rebuilt.path()), data)
  assert.deepEqual(await repairedPage.evaluate(() => window.ice), [])
  await repairedPage.click('#stop')
  assert.equal(await repairedPage.inputValue('#secondCopy'), '')
  assert.equal(await repairedPage.getAttribute('#save', 'href'), null)
  await repairedPage.close()
  for (const [other, sum] of [[prefix.subarray(1), sums], [prefix, '0'.repeat(64)]]) {
    const refused = await page('repair', damaged, null, sum, other)
    assert.equal(await refused.getAttribute('#save', 'href'), null)
    assert.equal(await refused.isVisible('#created'), false)
    assert.deepEqual(await refused.evaluate(() => window.ice), [])
    await refused.close()
  }
  const truncated = damaged.subarray(0, -1)
  const last = Buffer.from(damaged)
  last[16384] ^= 1
  const multi = await page('repair', truncated, null, sums, [prefix, last])
  assert.match(await multi.textContent('#status'), /selection order: 7, 1, 1/)
  const [complete] = await Promise.all([multi.waitForEvent('download'), multi.click('#save')])
  assert.deepEqual(fs.readFileSync(await complete.path()), data)
  assert.deepEqual(await multi.evaluate(() => window.ice), [])
  await multi.close()
  const gap = await page('repair', truncated, null, sums, [prefix, last.subarray(0, -1)])
  assert.match(await gap.textContent('#status'), /1.*131072–131072/)
  assert.equal(await gap.getAttribute('#save', 'href'), null)
  assert.equal(await gap.isVisible('#created'), false)
  assert.deepEqual(await gap.evaluate(() => window.ice), [])
  await gap.fill('#repairTracker', 'wss://' + host + '/announce?key=secret')
  await gap.click('#reviewRepair')
  assert.equal(await gap.isVisible('#start'), false)
  assert.deepEqual(await gap.evaluate(() => window.ice), [])
  await gap.fill('#repairTracker', 'wss://' + host + '/announce')
  await gap.click('#reviewRepair')
  await gap.waitForSelector('#start')
  assert.match(await gap.textContent('#details'), /Request 1 missing byte/)
  assert((await gap.textContent('#details')).includes(expected))
  assert.deepEqual(await gap.evaluate(() => window.ice), [])
  await gap.click('#stop')
  for (const field of ['#repairTracker', '#expected', '#payload', '#secondCopy'])
    assert.equal(await gap.inputValue(field), '')
  await gap.close()
  const mismatch = await page('verify', Buffer.alloc(data.length))
  assert.match(await mismatch.textContent('#status'), /match unconfirmed/)
  assert.equal(await mismatch.isVisible('#start'), false)
  assert.equal(await mismatch.isVisible('#created'), false)
  await mismatch.close()
  const wrong = await page('seed', Buffer.alloc(data.length))
  assert.equal(await wrong.isVisible('#start'), false)
  await wrong.close()
  for (const mode of ['seed', 'verify']) {
    const refused = await page(mode, data, null, '0'.repeat(64))
    assert.match(await refused.textContent('#status'), /SHA-256 mismatch/)
    assert.equal(await refused.isVisible('#start'), false)
    assert.equal(await refused.getAttribute('#download', 'href'), null)
    assert.equal(await refused.inputValue('#generated'), '')
    assert.deepEqual(await refused.evaluate(() => window.ice), [])
    await refused.close()
  }
  const direct = await page('seed', data, null, expected.toUpperCase())
  assert((await direct.textContent('#details')).includes(expected))
  assert.equal(await direct.isVisible('#start'), true)
  await direct.close()
  const seed = await page('verify', data, null, expected)
  await seed.fill('#createdTracker', 'wss://' + host + '/announce')
  await seed.click('#reviewSeed')
  await seed.waitForSelector('#start')
  assert.equal(await seed.inputValue('#generated'), code)
  // Exercise the real decoder and video element using a synthetic camera, never a device.
  const scan = await page('receive')
  await scan.click('#stop')
  const camera = (target, base64, defer = false) => target.evaluate(async ({ base64, defer }) => {
    const image = await createImageBitmap(new Blob([Uint8Array.from(atob(base64), c => c.charCodeAt(0))], { type: 'image/png' }))
    const canvas = document.createElement('canvas')
    canvas.width = image.width
    canvas.height = image.height
    let paint = () => canvas.getContext('2d').drawImage(image, 0, 0)
    window.changeImage = async () => {
      const { default: encode } = await import('/qrcode.mjs')
      const matrix = encode(0, 'M')
      matrix.addData('wss://untrusted.example/announce', 'Byte')
      matrix.make()
      const n = matrix.getModuleCount()
      canvas.width = canvas.height = (n + 8) * 8
      const ctx = canvas.getContext('2d')
      paint = () => {
        ctx.fillStyle = 'white'
        ctx.fillRect(0, 0, canvas.width, canvas.height)
        ctx.fillStyle = 'black'
        for (let y = 0; y < n; ++y)
          for (let x = 0; x < n; ++x)
            if (matrix.isDark(y, x)) ctx.fillRect(32 + x * 8, 32 + y * 8, 8, 8)
      }
      paint()
    }
    paint()
    window.cameras = []
    window.releaseCamera = []
    Object.defineProperty(navigator.mediaDevices, 'getUserMedia', { value: async options => {
      if (options.audio !== false) throw new Error()
      const stream = canvas.captureStream(10)
      const index = window.cameras.push(stream.getTracks()[0]) - 1
      if (defer && index < 2) await new Promise(resolve => { window.releaseCamera[index] = resolve })
      const timer = setInterval(() => {
        if (stream.active) paint()
        else clearInterval(timer)
      }, 100)
      return stream
    } })
  }, { base64, defer })
  await camera(scan, fs.readFileSync(new URL('peer.png', import.meta.url)).toString('base64'), true)
  await scan.click('#scan')
  await scan.waitForFunction(() => window.cameras.length === 1)
  await scan.click('#cancelScan')
  await scan.click('#scan')
  await scan.waitForFunction(() => window.cameras.length === 2)
  await scan.evaluate(() => window.releaseCamera[0]())
  await scan.waitForFunction(() => window.cameras[0].readyState === 'ended')
  assert.equal(await scan.inputValue('#code'), '')
  assert.equal(await scan.isVisible('#cancelScan'), true)
  assert.equal(await scan.evaluate(() => window.cameras[1].readyState), 'live')
  await scan.evaluate(() => window.releaseCamera[1]())
  await scan.waitForFunction(() => document.querySelector('#code').value, null, { timeout: 10000 })
  assert.equal(await scan.inputValue('#code'), code)
  assert.equal(await scan.evaluate(() => window.cameras[1].readyState), 'ended')
  assert.equal(await scan.evaluate(() => document.querySelector('#preview').srcObject), null)
  assert.deepEqual(await scan.evaluate(() => window.ice), [])
  assert.equal(await scan.isVisible('#start'), false)
  assert.equal(await scan.inputValue('#tracker'), '')
  await scan.click('#scan')
  assert.equal(await scan.evaluate(() => window.cameras.length), 2)
  await scan.fill('#tracker', 'wss://' + host + '/announce')
  await scan.click('#review')
  await scan.waitForSelector('#start')
  assert.equal(connects, 0)
  await scan.click('#stop')
  await scan.evaluate(() => window.changeImage())
  await scan.click('#scan')
  await scan.waitForFunction(() => document.querySelector('#status').textContent.includes('Not a supported'), null, { timeout: 10000 })
  assert.equal(await scan.evaluate(() => window.cameras[2].readyState), 'ended')
  assert.equal(await scan.inputValue('#tracker'), '')
  assert.equal(await scan.inputValue('#code'), '')
  assert.equal(connects, 0)
  console.log('MATCH local video scan, delayed permission cancellation and WSS refusal')
  await scan.close()
  const pasted = await page('receive')
  assert.equal(await pasted.isVisible('#start'), true)
  await pasted.click('#stop')
  await pasted.close()
  const bad = await page('receive', null, {
    name: 'bad.png', mimeType: 'image/png', buffer: def,
  })
  assert.equal(await bad.isVisible('#start'), false)
  await bad.close()
  const receive = await page('receive', null, fileURLToPath(new URL('peer.png', import.meta.url)), sums)
  assert((await receive.textContent('#details')).includes(expected))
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
  assert.match(await receive.textContent('#status'), /Expected SHA-256 matched/)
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
  await receive.fill('#otherDigest', sums)
  assert.match(await receive.textContent('#compared'), /values match/)
  await receive.fill('#otherDigest', digest.toUpperCase())
  assert.match(await receive.textContent('#compared'), /values match/)
  assert.equal(connects, 2)
  await seed.click('#stop')
  await receive.click('#stop')
  assert(!(await receive.isVisible('#save')))
  assert.equal(await receive.getAttribute('#saveDefinition', 'href'), null)
  assert.equal(await receive.isVisible('#disconnect'), false)
  assert.equal(await receive.inputValue('#expected'), '')
  assert.equal(await receive.inputValue('#qr'), '')
  assert.equal(await receive.textContent('#digest'), '')
  assert.equal(await receive.inputValue('#otherDigest'), '')
  assert.equal(await receive.isVisible('#comparison'), false)

  const probe = await page('test')
  assert.equal(await probe.isVisible('#payload'), false)
  const temporary = await probe.inputValue('#testCode')
  assert.match(temporary, /^chunks-peer-v1:/)
  await probe.click('#showQr')
  await probe.waitForSelector('#displayQr')
  assert.equal(await probe.isVisible('#created'), false)
  const frame = await probe.locator('#displayQr').evaluate(el => el.toDataURL().split(',')[1])
  await camera(receive, frame)
  await receive.click('#scan')
  await receive.waitForFunction(() => document.querySelector('#code').value, null, { timeout: 10000 })
  assert.equal(await receive.inputValue('#code'), temporary)
  assert.equal(await receive.inputValue('#tracker'), '')
  assert.equal(await receive.evaluate(() => window.cameras[0].readyState), 'ended')
  await receive.fill('#tracker', 'wss://' + host + '/announce')
  await receive.click('#review')
  await receive.waitForSelector('#start')
  assert.equal(await receive.textContent('#title'), 'chunks-test.bin')
  assert.equal(await receive.getAttribute('#saveReceipt', 'href'), null)
  assert.equal(await receive.isVisible('#comparison'), false)
  assert.equal(connects, 2)
  await probe.click('#start')
  await probe.waitForTimeout(1200)
  await receive.click('#start')
  await receive.waitForSelector('#save', { timeout: 20000 })
  assert.match(await receive.textContent('#status'), /Verified 16384 bytes/)
  assert.equal(connects, 4)
  assert.equal(await receive.textContent('#digest'), await probe.textContent('#digest'))
  const [observation] = await Promise.all([receive.waitForEvent('download'), receive.click('#saveReceipt')])
  const receipt = JSON.parse(fs.readFileSync(await observation.path(), 'utf8'))
  assert.equal(receipt.verifiedAt, new Date(receipt.verifiedAt).toISOString())
  assert.deepEqual(receipt, {
    format: 'chunks-browser-connection-v1', transport: 'WebRTC', verifiedAt: receipt.verifiedAt,
    infoHashV1: (await probe.textContent('#details')).match(/V1 · ([a-f0-9]{40})/)[1],
    fileSha256: await probe.textContent('#digest'), verifiedBytes: 16384,
    previouslyCheckedBytes: 0, expectedChecksumMatched: null,
  })
  assert.equal(await probe.getAttribute('#saveReceipt', 'href'), null)
  await probe.click('#stop')
  assert.equal(await probe.getAttribute('#saveQr', 'href'), null)
  assert.equal(await probe.isVisible('#displayQr'), false)
  assert.equal(await probe.inputValue('#testCode'), '')
  await receive.click('#stop')
  assert.equal(await receive.getAttribute('#saveReceipt', 'href'), null)
  console.log('MATCH generated test peer and connection receipt 16384')

  const atLimit = process.env.CHUNKS_PEER_LIMIT === '1'
  const large = Buffer.alloc(atLimit ? 64 * 1024 * 1024 : 1024 * 1024 + 1, 37)
  const original = { name: 'unshared-name', mimeType: 'application/octet-stream', buffer: large }
  await seed.selectOption('#role', 'create')
  await seed.fill('#publicName', 'Épisode 雪.bin')
  await seed.selectOption('#pieceMode', 'compact')
  if (atLimit) {
    // Playwright caps in-memory file inputs at 50 MiB.
    const file = dir + '/unshared-name'
    fs.writeFileSync(file, large)
    await seed.setInputFiles('#payload', file)
  } else await seed.setInputFiles('#payload', original)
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
  assert.match(await seed.textContent('#details'), atLimit
    ? /01a3f683a148ffe00402a78a7634142ff1abd2b3/
    : /6c478d93fe0d21a8e51efad0c20b1914b5d3d440/)
  await receive.setInputFiles('#qr', {
    name: 'compact.png', mimeType: 'image/png', buffer: fs.readFileSync(await compactPng.path()),
  })
  await receive.fill('#tracker', 'wss://' + host + '/announce')
  await receive.click('#review')
  await receive.waitForSelector('#start')
  assert.equal(await receive.textContent('#details').then(t => t.split('V1 · ')[1]),
    await seed.textContent('#details').then(t => t.split('V1 · ')[1]))
  for (const peer of [seed, receive]) assert.equal(await peer.textContent('#title'), 'Épisode 雪.bin')
  assert.equal(connects, 4)
  await seed.click('#start')
  await seed.waitForTimeout(1200)
  await receive.click('#start')
  await receive.waitForSelector('#save', { timeout: atLimit ? 120000 : 25000 })
  const [received] = await Promise.all([receive.waitForEvent('download'), receive.click('#save')])
  assert.deepEqual(fs.readFileSync(await received.path()), large)
  await seed.waitForFunction(() => document.querySelector('#status').textContent.includes('Receipt unknown'))
  const compactDigest = createHash('sha256').update(large).digest('hex')
  assert.equal(await receive.textContent('#digest'), compactDigest)
  assert.equal(await seed.textContent('#digest'), compactDigest)
  console.log('MATCH compact QR', large.length)
  await receive.click('#stop')
  await receive.fill('#code', compactCode)
  await receive.fill('#tracker', 'wss://' + host + '/announce')
  await receive.fill('#expected', expected)
  await receive.click('#review')
  await receive.click('#start')
  await receive.waitForFunction(() => document.querySelector('#status').textContent.includes('SHA-256 mismatch'), null, { timeout: atLimit ? 120000 : 25000 })
  for (const link of ['#save', '#saveDefinition'])
    assert.equal(await receive.getAttribute(link, 'href'), null)
  await receive.waitForFunction(() => window.connections.every(pc => pc.signalingState === 'closed'))
  assert.equal(await receive.inputValue('#expected'), '')
  console.log('BLOCK wrong file SHA-256 after real peer receipt')
  await seed.click('#stop')
  const completeResume = await page('resume', data)
  assert.match(await completeResume.textContent('#status'), /All pieces match/)
  assert.deepEqual(await completeResume.evaluate(() => window.ice), [])
  await completeResume.close()
  const empty = await page('resume', damaged.subarray(0, 32767))
  assert.match(await empty.textContent('#status'), /No complete pieces match/)
  assert.deepEqual(await empty.evaluate(() => window.ice), [])
  await empty.close()
  // Review does not renew the original sharing window.
  const expiry = await page('resume', damaged, null, sums)
  await expiry.click('#start')
  await expiry.click('#pause', { timeout: 15000 })
  await expiry.waitForSelector('#start')
  const attempts = await expiry.evaluate(() => {
    const later = performance.now() + 901000
    Object.defineProperty(performance, 'now', { value: () => later })
    return window.ice.length
  })
  await expiry.click('#start')
  assert.match(await expiry.textContent('#status'), /Session expired/)
  assert.equal(await expiry.evaluate(() => window.ice.length), attempts)
  assert.equal(await expiry.inputValue('#payload'), '')
  await expiry.close()
  // Complete a disconnected receipt without giving the last copy to the swarm.
  for (const wanted of [sums, '1'.repeat(64)]) {
    const withTwoGaps = Buffer.from(damaged)
    withTwoGaps[withTwoGaps.length - 1] ^= 1
    const offline = await page('resume', withTwoGaps, null, wanted)
    await offline.click('#start')
    await offline.click('#pause', { timeout: 15000 })
    await offline.waitForSelector('#lastCopy')
    const before = await offline.evaluate(() => window.ice.length)
    const fill = async (buffer, includeTail) => {
      await offline.setInputFiles('#lastCopy', [
        { name: 'prefix.bin', mimeType: 'application/octet-stream', buffer },
        ...(includeTail ? [{ name: 'tail.bin', mimeType: 'application/octet-stream', buffer: damaged }] : [])
      ])
      await offline.click('#completeLocal')
    }
    await fill(prefix.subarray(0, prefix.length - 1), true)
    await offline.waitForFunction(() => document.querySelector('#status').textContent.includes('First gap at bytes 0–16383'))
    assert.equal(await offline.getAttribute('#save', 'href'), null)
    assert.equal(await offline.inputValue('#lastCopy'), '')
    await fill(prefix, false)
    if (wanted === sums) {
      await offline.waitForSelector('#save')
      assert.match(await offline.textContent('#status'), /without reconnecting.*Expected SHA-256 matched/)
      assert.equal(await offline.isVisible('#start'), false)
      const [saved] = await Promise.all([offline.waitForEvent('download'), offline.click('#save')])
      assert.deepEqual(fs.readFileSync(await saved.path()), data)
      await offline.click('#stop')
    } else {
      await offline.waitForFunction(() => document.querySelector('#status').textContent.includes('SHA-256 mismatch'))
    }
    assert.equal(await offline.getAttribute('#save', 'href'), null)
    assert.equal(await offline.getAttribute('#saveDefinition', 'href'), null)
    assert.equal(await offline.getAttribute('#saveReceipt', 'href'), null)
    assert.equal(await offline.evaluate(() => window.ice.length), before)
    await offline.close()
  }
  console.log('MATCH disconnected offline completion, short copy and SHA-256 refusal')
  // Neither partial peer can provide piece zero. Collect pieces 1–7 from a peer,
  // disconnect, then get only the missing piece from a different full seed.
  const localOnly = await page('resume', damaged, null, sums, prefix)
  assert.match(await localOnly.textContent('#status'), /All pieces match across these copies/)
  assert.deepEqual(await localOnly.evaluate(() => window.ice), [])
  assert.equal(await localOnly.getAttribute('#save', 'href'), null)
  await localOnly.close()
  const complement = Buffer.from(damaged.subarray(0, 131072))
  complement.fill(0, 16384, 32768)
  const donor = await page('repair', damaged.subarray(0, 32768), null, null, complement)
  await donor.fill('#repairTracker', 'wss://' + host + '/announce')
  await donor.click('#reviewRepair')
  await donor.waitForSelector('#start')
  assert.match(await donor.textContent('#details'), /Pieces used per copy in selection order · 1, 6/)
  assert.deepEqual(await donor.evaluate(() => window.ice), [])
  // Add piece zero while disconnected. The sender below must still have to supply it.
  await donor.click('#start')
  await donor.click('#pause', { timeout: 15000 })
  await donor.waitForSelector('#lastCopy')
  await donor.setInputFiles('#lastCopy', { name: 'private-prefix.bin', mimeType: 'application/octet-stream', buffer: prefix })
  await donor.click('#completeLocal')
  await donor.waitForFunction(() => document.querySelector('#status').textContent.includes('First gap at bytes 131072–131072'))
  assert.equal(await donor.getAttribute('#save', 'href'), null)
  await donor.click('#start')
  await donor.waitForTimeout(1200)
  const resumed = await page('resume', Buffer.alloc(data.length), null, sums)
  assert.match(await resumed.textContent('#details'), /Reuse and share 1 verified byte. Request 131072 missing bytes/)
  assert.deepEqual(await resumed.evaluate(() => window.ice), [])
  await resumed.click('#start')
  await resumed.waitForFunction(() => document.querySelector('#status').textContent.includes('87% received'), null, { timeout: 20000 })
  await resumed.click('#pause', { timeout: 15000 })
  await donor.click('#stop')
  await donor.close()
  await resumed.waitForSelector('#start', { timeout: 10000 })
  assert.match(await resumed.textContent('#status'), /Disconnected. 114689 verified bytes/)
  await resumed.waitForFunction(() => window.connections.every(pc => pc.signalingState === 'closed'))
  assert.equal(await resumed.getAttribute('#save', 'href'), null)
  assert((await resumed.textContent('#details')).includes(expected))
  const sender = await page('seed', data)
  // Observe the sender's BitTorrent frames independently of the receiving page's progress.
  await sender.evaluate(() => {
    window.sent = []
    const send = RTCDataChannel.prototype.send
    RTCDataChannel.prototype.send = function (data) {
      const bytes = ArrayBuffer.isView(data)
        ? new Uint8Array(data.buffer, data.byteOffset, data.byteLength) : new Uint8Array(data)
      window.sent.push(...bytes)
      return send.call(this, data)
    }
  })
  await sender.click('#start')
  await sender.waitForTimeout(1200)
  await resumed.click('#start')
  await resumed.waitForSelector('#save', { timeout: 25000 })
  assert.match(await resumed.textContent('#status'), /Reused 114689 local bytes. Expected SHA-256 matched/)
  const [resumedFile] = await Promise.all([resumed.waitForEvent('download'), resumed.click('#save')])
  assert.deepEqual(fs.readFileSync(await resumedFile.path()), data)
  const wire = Buffer.from(await sender.evaluate(() => window.sent))
  assert.equal(wire.subarray(1, 20).toString(), 'BitTorrent protocol')
  const blocks = []
  for (let pos = 68; pos < wire.length;) {
    const length = wire.readUInt32BE(pos)
    assert(pos + 4 + length <= wire.length)
    if (length && wire[pos + 4] === 7) {
      blocks.push([wire.readUInt32BE(pos + 5), wire.readUInt32BE(pos + 9), length - 9])
      assert.deepEqual(wire.subarray(pos + 13, pos + 4 + length), prefix)
    }
    pos += 4 + length
  }
  assert.deepEqual(blocks, [[0, 0, 16384]])
  console.log('MATCH resumed receipt, exact piece frames', blocks)
  await resumed.click('#stop')
  await sender.click('#stop')
}
try {
  await exercise()
} finally {
  if (mixed) await receiver.close()
  await browser.close()
  server.close()
  tracker.ws.close()
  if (fs.existsSync(dir + "/unshared-name")) fs.unlinkSync(dir + "/unshared-name")
  fs.rmdirSync(dir)
}
