import { readQr, renderQr } from './qr.mjs'
import WebTorrent from './webtorrent.js'
import MemoryStore from './memory.js'
import { MissingPieces, checkPiece, completeFromCopy, resumePieces, recoverPieces, expectedChecksum, definitionLink, createDefinition, fileDigest, limit, fromCode, iceServers, parse, signaling, testPeer, toCode, verify } from './definition.mjs'

const ui = Object.fromEntries(
  [...document.querySelectorAll('[id]')].map((el) => [el.id, el]),
)
const report = (text) => {
  ui.status.textContent = text
}
let session
function stop(message) {
  const old = session
  session = null
  old?.cancelScan?.()
  old?.cancelCheck?.()
  clearInterval(old?.timer)
  if (old?.client && !old.client.destroyed) old.client.destroy()
  ui.pause.hidden = ui.disconnect.hidden = ui.saveDefinition.hidden = true
  ui.receiptPanel.hidden = true
  ui.saveReceipt.removeAttribute('href')
  if (old?.receiptLink) URL.revokeObjectURL(old.receiptLink)
  ui.saveDefinition.removeAttribute('href')
  if (old?.definitionLink) URL.revokeObjectURL(old.definitionLink)
  if (old?.repairLink) URL.revokeObjectURL(old.repairLink)
  if (old?.link) URL.revokeObjectURL(old.link)
  ui.comparison.hidden = true
  ui.digest.textContent = ui.otherDigest.value = ui.compared.textContent = ''
  ui.inputs.disabled = false
  if (old?.qrLink) URL.revokeObjectURL(old.qrLink)
  ui.qrExport.hidden = ui.showQr.hidden = ui.displayQr.hidden = ui.saveQr.hidden = true
  ui.displayQr.width = 0
  ui.saveQr.removeAttribute('href')
  ui.qrStatus.textContent = ''
  ui.created.hidden = ui.prepareReceive.hidden = true
  ui.continueSeed.hidden = ui.seedHint.hidden = false
  ui.expected.value = ui.createdTracker.value = ui.repairTracker.value = ''
  ui.finishRepair.hidden = true
  ui.finishRepair.disabled = false
  ui.lastCopy.value = ''
  ui.finishLocal.hidden = true
  ui.finishLocal.disabled = false
  ui.start.disabled = false
  ui.stun.value = ''
  ui.continueSeed.disabled = false
  ui.download.removeAttribute('href')
  ui.publicLink.value = ''
  ui.linkResult.hidden = ui.linkOffer.hidden = true
  ui.generated.value = ''
  ui.publicName.value = 'shared.bin'
  ui.pieceMode.value = 'standard'
  ui.testCode.value = ''
  ui.testShare.hidden = true
  ui.tracker.value = ''
  ui.save.removeAttribute('href')
  ui.save.hidden = ui.stop.hidden = ui.summary.hidden = true
  ui.title.textContent = ui.details.textContent = ''
  ui.secondCopy.value = ui.qr.value = ui.definition.value = ui.payload.value = ui.code.value = ''
  report(message)
}
ui.stop.onclick = () => stop('Stopped. Existing copies remain with recipients.')
window.addEventListener('pagehide', ui.stop.onclick)
document.addEventListener('visibilitychange', () => {
  if (document.hidden && session)
    stop('Session cleared when the page became hidden.')
})
ui.role.onchange = () => {
  const test = ui.role.value === 'test'
  const creating = ui.role.value === 'create'
  ui.resumeHint.hidden = ui.role.value !== 'resume'
  ui.payload.value = ''
  ui.repairRow.hidden = !['repair', 'resume'].includes(ui.role.value)
  ui.repairHint.hidden = ui.role.value !== 'repair'
  ui.additionalLabel.textContent = ui.role.value === 'resume' ? 'Additional copies (optional, up to 3)' : 'Additional copies (1–3)'
  ui.secondCopy.value = ''
  ui.expectedRow.hidden = !['receive', 'resume', 'verify', 'seed', 'repair'].includes(ui.role.value)
  if (ui.expectedRow.hidden) ui.expected.value = ''
  ui.creation.hidden = !creating
  ui.review.textContent = creating ? 'Create offline' : 'Check locally'
  ui.sources.hidden = test || creating
  ui.testHint.hidden = !test
  const inspect = ui.role.value === 'inspect'
  ui.pick.hidden = test || inspect || ui.role.value === 'receive'
  if (test || creating) ui.qr.value = ui.definition.value = ui.code.value = ''
  ui.tracker.disabled = creating || inspect || ui.role.value === 'repair' || ui.role.value === 'verify'
  if (ui.tracker.disabled) ui.tracker.value = ''
}
ui.role.onchange()

ui.cancelScan.onclick = () => session?.cancelScan?.('Scan cancelled.')

ui.scan.onclick = async () => {
  if (session || document.hidden || ui.sources.hidden) return
  if (ui.definition.files.length || ui.qr.files.length || ui.code.value)
    return report('Clear the existing definition, image or code before scanning.')
  if (window.top !== window || !window.isSecureContext || !navigator.mediaDevices?.getUserMedia)
    return report('Camera unavailable here. Choose a PNG or paste the browser code.')
  const s = (session = {})
  ui.inputs.disabled = true
  ui.camera.hidden = false
  ui.cancelScan.focus()
  report('Waiting for camera permission…')
  const video = ui.preview
  const canvas = document.createElement('canvas')
  let stream, next
  const deadline = setTimeout(() => finish('Scan expired. Try again or select a PNG.'), 30000)
  function finish(message, code) {
    clearTimeout(deadline)
    clearTimeout(next)
    stream?.getTracks().forEach(track => track.stop())
    canvas.width = 0
    if (s.cancelScan !== finish) return
    s.cancelScan = null
    video.pause()
    video.srcObject = null
    ui.camera.hidden = true
    if (session !== s) return
    session = null
    ui.inputs.disabled = false
    if (code && !document.hidden) ui.code.value = code
    report(message)
    ui.scan.focus()
  }
  s.cancelScan = finish
  async function frame() {
    if (session !== s || document.hidden) return
    try {
      if (video.readyState >= 2 && video.videoWidth && video.videoHeight) {
        const scale = Math.min(1, 1280 / Math.max(video.videoWidth, video.videoHeight))
        canvas.width = Math.round(video.videoWidth * scale)
        canvas.height = Math.round(video.videoHeight * scale)
        const ctx = canvas.getContext('2d', { willReadFrequently: true })
        ctx.drawImage(video, 0, 0, canvas.width, canvas.height)
        const pixels = ctx.getImageData(0, 0, canvas.width, canvas.height)
        const result = window.jsQR(pixels.data, pixels.width, pixels.height)
        if (result) {
          if (result.data.length > 1024) throw new Error()
          await parse(fromCode(result.data))
          if (session !== s || document.hidden) return
          return finish('Browser code ready. Check locally and compare the hash before connecting.', result.data)
        }
      }
      next = setTimeout(frame, 250)
    } catch {
      finish('Not a supported public browser code. Choose a PNG or paste the code.')
    }
  }
  try {
    stream = await navigator.mediaDevices.getUserMedia({
      audio: false, video: { facingMode: { ideal: 'environment' }, width: { ideal: 1280 } },
    })
    if (session !== s || document.hidden) return finish('Scan cancelled.')
    video.srcObject = stream
    await video.play()
    if (session !== s || document.hidden) return
    report('Fit one browser QR code in the frame.')
    frame()
  } catch {
    finish('Camera unavailable. Choose a PNG or paste the browser code.')
  }
}

function showDigest(digest) {
  ui.digest.textContent = digest
  ui.comparison.hidden = false
}

ui.otherDigest.oninput = () => {
  const other = expectedChecksum(ui.otherDigest.value, session?.plan?.name)
  ui.compared.textContent = other === '' ? ''
    : other === null ? 'Enter 64 hexadecimal digits or unique SHA256SUMS rows including this public filename.'
    : other === session?.digest ? 'The file SHA-256 values match.'
    : 'Different file SHA-256 values. Check both files before using them.'
}

const byteCount = (count, kind) => count + ' ' + kind + (count === 1 ? ' byte' : ' bytes')

function showReview(s) {
  if (s.digest) showDigest(s.digest)
  const { name, length, hash } = s.plan
  ui.title.textContent = name
  ui.details.textContent = [
    s.data ? 'Seed verified source' : 'Receive and share pieces',
    length + ' bytes',
    ...(s.partial ? ['Reuse and share ' + byteCount(s.partial.reused, 'verified') + '. Request ' +
      byteCount(length - s.partial.reused, 'missing') + '.'] : []),
    ...(s.partial?.used?.length > 1 ? ['Pieces used per copy in selection order · ' + s.partial.used.join(', ')] : []),
    'V1 · ' + hash,
    'Signaling · ' + s.tracker,
    ...(s.expected ? ['Required file SHA-256 · ' + s.expected] : []),
  ].join('\n')
  ui.summary.hidden = ui.start.hidden = false
  ui.stun.disabled = false
  if (!s.expires) report('Checked locally. No peer or tracker contacted.')
}

function offerQr(s, code) {
  ui.qrExport.hidden = false
  if (code.length <= 1024) {
    s.code = code
    ui.showQr.hidden = false
    ui.qrStatus.textContent = 'Anyone who scans can copy the definition. The signaling address stays separate.'
  } else ui.qrStatus.textContent = 'Too large for QR. Use the code or .torrent instead.'
}

function offerSharing(s, file, code) {
  const { plan } = s
  s.link = URL.createObjectURL(new Blob([plan.bytes], { type: 'application/x-bittorrent' }))
  ui.download.href = s.link
  ui.generated.value = code
  try {
    s.definitionLinkForSharing = definitionLink(location.href, code)
    ui.linkOffer.hidden = false
  } catch { /* Other hosts and large definitions retain the code and file options. */ }
  offerQr(s, code)
  s.original = file
  ui.created.hidden = false
  ui.prepareReceive.hidden = !!file
  ui.continueSeed.hidden = ui.seedHint.hidden = !file
}

ui.makeLink.onclick = () => {
  if (!session?.definitionLinkForSharing || document.hidden) return
  ui.publicLink.value = session.definitionLinkForSharing
  ui.linkResult.hidden = false
  ui.publicLink.focus()
  ui.publicLink.select()
}

ui.prepareReceive.onclick = () => {
  const s = session
  if (!s?.inspecting || !s.plan || document.hidden) return
  const code = toCode(s.plan)
  stop('Definition ready. Enter a trusted WSS address and check locally before connecting.')
  ui.role.value = 'receive'
  ui.role.onchange()
  ui.code.value = code
  ui.tracker.focus()
}

ui.reviewSeed.onclick = async () => {
  const s = session
  if (!s?.original || s.tracker || document.hidden || ui.continueSeed.disabled) return
  if (!window.RTCPeerConnection) return report('Use a secure WebRTC browser to seed.')
  ui.continueSeed.disabled = true
  report('Rechecking locally…')
  try {
    const tracker = signaling(ui.createdTracker.value.trim())
    const data = new Uint8Array(await s.original.arrayBuffer())
    if (session !== s) return
    const digest = await verify(s.plan, data)
    if (session !== s) return
    if (s.digest && digest !== s.digest) throw new Error()
    s.digest = digest
    s.data = data
    s.tracker = tracker
    showReview(s)
  } catch {
    if (session === s) {
      ui.continueSeed.disabled = false
      report('Cannot prepare seeding. Check the original file and WSS address. No connection started.')
    }
  }
}

ui.review.onclick = async () => {
  if (session || document.hidden) return
  const creating = ui.role.value === 'create'
  const inspecting = ui.role.value === 'inspect'
  const repairing = ui.role.value === 'repair'
  const offline = repairing || creating || inspecting || ui.role.value === 'verify'
  if (!window.isSecureContext || (!offline && !window.RTCPeerConnection))
    return report('Use a secure WebRTC browser.')
  const supplied = ui.expectedRow.hidden ? '' : ui.expected.value
  const s = (session = { expected: '' })
  ui.inputs.disabled = true
  ui.stop.hidden = false
  report('Checking locally…')
  try {
    if (creating) {
      const file = ui.payload.files[0]
      if (!file?.size || file.size > limit) throw new Error()
      const name = ui.publicName.value
      const compact = ui.pieceMode.value === 'compact'
      const data = new Uint8Array(await file.arrayBuffer())
      const { plan, code } = await createDefinition(data, name, () => session === s, compact)
      if (session !== s) return
      s.digest = await fileDigest(data)
      if (session !== s) return
      showDigest(s.digest)
      s.plan = plan
      offerSharing(s, file, code)
      report('Created offline. No connection started.\n' + plan.name + ' · ' + plan.length + ' bytes · ' + (plan.chunk / 1024) + ' KiB pieces\nV1 · ' + plan.hash)
      return
    }
    if (!offline) s.tracker = signaling(ui.tracker.value.trim())
    if (ui.role.value === 'test') {
      const sample = await testPeer()
      if (session !== s) return
      s.plan = await parse(fromCode(sample.code))
      s.digest = await verify(s.plan, sample.data)
      if (session !== s) return
      s.data = sample.data
      ui.testCode.value = sample.code
      ui.testShare.hidden = false
      offerQr(s, sample.code)
    } else {
      const file = ui.definition.files[0]
      const code = ui.code.value.trim()
      const qr = ui.qr.files[0]
      if ([file, code, qr].filter(Boolean).length !== 1 || file?.size > 100000)
        throw new Error()
      s.plan = await parse(
        qr ? await readQr(qr) : file ? new Uint8Array(await file.arrayBuffer()) : fromCode(code),
      )
    }
    if (session !== s) return
    const { name, length, hash } = s.plan
    const expected = expectedChecksum(supplied, name)
    if (expected === null)
      return stop('Enter 64 hexadecimal digits or unique SHA256SUMS rows including the exact public filename.')
    s.expected = expected
    if (inspecting) {
      s.inspecting = true
      offerSharing(s, null, toCode(s.plan))
      report('Public definition only. No file verified or connection started.\n' +
        name + ' · ' + length + ' bytes · ' + (s.plan.chunk / 1024) + ' KiB pieces\nV1 · ' + hash +
        '\nCompare this hash with the sender before use.')
      return
    }
    let original = ui.payload.files[0]
    if (ui.role.value === 'resume') {
      const partial = await resumePieces(s.plan, original, () => session === s && !document.hidden, ui.secondCopy.files)
      if (session !== s) return
      if (!partial.reused) return stop('No complete pieces match. Choose another copy or Receive a file.')
      if (partial.reused === length && partial.used.length > 1)
        return stop('All pieces match across these copies. Choose offline repair with the same files. No connection started.')
      if (partial.reused === length) return stop('All pieces match. Choose Verify a file offline to check the full SHA-256.')
      s.partial = partial
    }
    let recovered = ''
    if (repairing) {
      const result = await recoverPieces(s.plan, [original, ...ui.secondCopy.files], () => session === s && !document.hidden)
      if (session !== s) return
      recovered = 'Pieces used per copy in selection order: ' + result.used.join(', ') + '. '
      original = new Blob([result.data], { type: 'application/octet-stream' })
    }
    if (offline || ui.role.value === 'seed') {
      if (original?.size !== length) throw new Error()
      s.data = new Uint8Array(await original.arrayBuffer())
      s.digest = await verify(s.plan, s.data)
      if (session !== s) return
      if (expected && expected !== s.digest)
        return stop('File SHA-256 mismatch. Nothing exported or connected.')
    }
    if (session !== s) return
    if (offline) {
      showDigest(s.digest)
      s.data = null
      offerSharing(s, original, toCode(s.plan))
      if (repairing) {
        s.repairLink = URL.createObjectURL(original)
        ui.save.href = s.repairLink
        ui.save.hidden = false
      }
      report(
        recovered +
        'All pieces match the supplied definition. No connection started.\n' +
          name + ' · ' + length + ' bytes\nV1 · ' + hash +
          '\nCompare the hash with the sender. A match cannot establish file safety.',
      )
      return
    }
    showReview(s)
  } catch (error) {
    if (session === s && repairing && error instanceof MissingPieces) {
      s.incomplete = true
      ui.finishRepair.hidden = false
      return report(error.message + ' No connection started.')
    }
    if (session === s)
      stop(
        creating
          ? 'Choose a nonempty file up to 64 MiB and a valid public name without a final dot.'
          : inspecting
          ? 'Choose one supported public definition, browser code or QR image.'
          : repairing
          ? 'Recovery unconfirmed. Check the definition and select 2–4 copies. Each piece needs a complete matching copy.'
          : offline
          ? 'File match unconfirmed. Check the definition and selected file.'
          : 'Check the public definition, original file and WSS address including its path.',
      )
  }
}

ui.reviewRepair.onclick = async () => {
  const s = session
  if (!s?.incomplete || document.hidden || ui.finishRepair.disabled) return
  if (!window.RTCPeerConnection) return report('Use a WebRTC browser for peer recovery.')
  ui.finishRepair.disabled = true
  report('Rechecking copies locally…')
  try {
    const tracker = signaling(ui.repairTracker.value.trim())
    const partial = await resumePieces(s.plan, ui.payload.files[0],
      () => session === s && !document.hidden, ui.secondCopy.files)
    if (session !== s) return
    if (!partial.reused) return stop('No complete pieces match. Choose another copy or Receive a file.')
    if (partial.reused === s.plan.length) return stop('All pieces now match. Check the changed files offline.')
    s.incomplete = false
    s.tracker = tracker
    s.partial = partial
    ui.finishRepair.hidden = true
    showReview(s)
  } catch {
    if (session !== s) return
    ui.finishRepair.disabled = false
    report('Check the copies and WSS address. No connection started.')
  }
}

ui.showQr.onclick = async () => {
  const s = session
  if (!s?.code || s.qrPending || document.hidden) return
  s.qrPending = true
  ui.showQr.hidden = true
  try {
    const { canvas, png } = await renderQr(s.code)
    if (session !== s || document.hidden) return
    const target = ui.displayQr
    target.width = target.height = canvas.width
    target.getContext('2d').drawImage(canvas, 0, 0)
    s.qrLink = URL.createObjectURL(png)
    ui.saveQr.href = s.qrLink
    target.hidden = ui.saveQr.hidden = false
    ui.qrStatus.textContent = s.original || s.inspecting
      ? 'Scan in Local Add or Receive, or use the PNG in Receive. Compare the V1 hash.'
      : 'In the other browser, choose Receive and scan this test code. Compare the V1 hash before connecting.'
  } catch {
    if (session === s) ui.qrStatus.textContent = 'QR check failed. Use the code or .torrent instead.'
  }
}

// Gather only after consent. Never log, store or send this probe's addresses or SDP.
function directCandidate(s) {
  return new Promise((resolve) => {
    const peer = new RTCPeerConnection({ iceServers: [] })
    const timer = setTimeout(() => finish(null), 10000)
    function finish(result) {
      if (!s.cancelCheck) return
      s.cancelCheck = null
      clearTimeout(timer)
      peer.onicecandidate = null
      peer.close()
      resolve(result)
    }
    s.cancelCheck = () => finish(null)
    peer.onicecandidate = ({ candidate }) => {
      if (!candidate) finish(false)
      else if (candidate.candidate) finish(true)
    }
    try {
      peer.createDataChannel('check')
      peer.createOffer()
        .then((offer) => peer.setLocalDescription(offer))
        .catch(s.cancelCheck)
    } catch {
      finish(null)
    }
  })
}

// Keep the verified blobs under the original visibility and expiry rules.
ui.disconnect.onclick = () => {
  const s = session
  if (!s?.definitionLink || !s.client || s.client.destroyed || s.disconnecting) return
  s.disconnecting = true
  ui.disconnect.hidden = true
  report('Closing peer and tracker connections…')
  const unconfirmed = () => stop('Disconnect unconfirmed. Close this tab.')
  try {
    s.client.destroy((error) => {
      if (session !== s) return
      if (error) return unconfirmed()
      report('Sharing stopped. Save the verified bytes and definition before clearing or leaving this page.')
    })
  } catch {
    if (session === s) unconfirmed()
  }
}

// Snapshot only pieces marked complete by the peer. Close before rehashing them.
// Do not keep the old client, extend its deadline, or automatically reconnect.
ui.pause.onclick = async () => {
  const s = session
  if (!s?.receiving || s.pausing || document.hidden || ui.pause.hidden) return
  const { torrent, store } = s.receiving
  if (torrent.done || s.client.destroyed) return
  s.pausing = true
  ui.pause.hidden = true
  report('Closing connections and checking pieces…')
  try {
    const reads = []
    for (let index = 0; index < s.plan.pieces.length / 20; index++) {
      if (!torrent.bitfield.get(index)) continue
      reads.push(new Promise((resolve, reject) => {
        store.get(index, (error, data) => error ? reject(error) : resolve([index, data]))
      }))
    }
    const captured = await Promise.all(reads)
    if (s !== session) return
    await new Promise((resolve, reject) => s.client.destroy(error => error ? reject(error) : resolve()))
    if (s !== session) return
    const pieces = new Map()
    let reused = 0
    for (const [index, data] of captured) {
      const checked = await checkPiece(s.plan, index, data, () => s === session && !document.hidden)
      if (!checked) throw new Error()
      pieces.set(index, checked)
      reused += checked.length
    }
    if (s !== session) return
    if (reused >= s.plan.length) return stop('Transfer finished during disconnection. Check again before saving.')
    const next = { tracker: s.tracker, plan: s.plan, expected: s.expected, expires: s.expires,
      partial: reused ? { pieces, reused } : null }
    clearInterval(s.timer)
    session = next
    next.timer = setTimeout(() => {
      if (session === next) stop('Session expired.')
    }, Math.max(0, next.expires - performance.now()))
    showReview(next)
    ui.finishLocal.hidden = !next.partial
    report('Disconnected. ' + byteCount(reused, 'verified') + ' kept in memory. Connect again to resume. ' +
      'Leaving this page or reaching the original 15-minute limit clears progress.')
  } catch {
    if (s === session) stop('Could not confirm disconnection and piece retention. Close this tab.')
  }
}

ui.completeLocal.onclick = async () => {
  const s = session
  if (!s?.partial || !s.expires || document.hidden || ui.finishLocal.hidden || ui.finishLocal.disabled) return
  const current = () => session === s && !document.hidden && performance.now() < s.expires
  if (!current()) return stop('Session expired.')
  ui.finishLocal.disabled = ui.start.disabled = true
  report('Checking remaining pieces offline…')
  try {
    const [first, ...others] = ui.lastCopy.files
    const result = await completeFromCopy(s.plan, s.offline ?? s.partial.pieces, first, current, others)
    if (s !== session) return
    if (!current()) return stop('Session expired.')
    if (result.missing) {
      // This map must never become part of the original, peer-authorized snapshot.
      s.offline = result.offline
      return report(byteCount(result.missing, 'missing') + '. First gap at bytes ' +
        result.firstGap.join('–') + ' (from zero). Checked pieces kept offline. ' +
        'Check another copy here. Reconnecting clears offline additions.')
    }
    s.offline = null
    if (s.expected && s.expected !== result.digest)
      return stop('File SHA-256 mismatch. Downloads blocked. Peers may have received pieces.')
    s.digest = result.digest
    s.link = URL.createObjectURL(new Blob([result.data], { type: 'application/octet-stream' }))
    s.definitionLink = URL.createObjectURL(new Blob([s.plan.bytes], { type: 'application/x-bittorrent' }))
    ui.save.href = s.link
    ui.saveDefinition.href = s.definitionLink
    ui.save.hidden = ui.saveDefinition.hidden = false
    ui.summary.hidden = ui.finishLocal.hidden = true
    s.partial = s.tracker = null
    showDigest(s.digest)
    report('Verified ' + s.plan.length + ' bytes without reconnecting. ' +
      (s.expected ? 'Expected SHA-256 matched. ' : '') + 'Save before the original session expires.')
  } catch {
    if (s !== session) return
    if (!current()) return stop('Session expired.')
    report('Could not complete offline. Choose one to four readable copies, each no larger than the original.')
  } finally {
    if (s === session) {
      ui.lastCopy.value = ''
      ui.finishLocal.disabled = ui.start.disabled = false
    }
  }
}

ui.start.onclick = async () => {
  const s = session
  if (!s?.tracker || s.started !== undefined || document.hidden || ui.summary.hidden || ui.start.disabled) return
  let servers
  try {
    servers = iceServers(ui.stun.value)
  } catch {
    return report('Enter the STUN service as host:port, or leave it empty. No connection started.')
  }
  ui.finishLocal.hidden = true
  ui.lastCopy.value = ''
  s.offline = null
  s.started = performance.now()
  s.expires ??= s.started + 900000
  if (s.started >= s.expires) return stop('Session expired.')
  clearTimeout(s.timer)
  s.timer = setTimeout(() => {
    if (session === s) stop('Session expired.')
  }, s.expires - s.started)
  ui.start.hidden = true
  ui.stun.disabled = true
  const fail = () => {
    if (session === s)
      stop('Transfer unconfirmed. Check signaling and peer connectivity.')
  }
  try {
    report('Checking direct WebRTC support before contacting the tracker…')
    const available = await directCandidate(s).catch(() => null)
    if (session !== s) return
    if (!available) return stop(available === false
      ? 'No direct WebRTC address was available. Try another browser or network. No tracker contacted.'
      : 'Could not check direct WebRTC support. No tracker contacted.')
    const { chunk, length, bytes, hash } = s.plan
    const store = new MemoryStore(chunk, { length })
    if (s.data || s.partial) {
      for (let i = 0; i < length; i += chunk) {
        if (session !== s) return
        const piece = s.data ? s.data.subarray(i, i + chunk) : s.partial.pieces.get(i / chunk)
        if (!piece) continue
        await new Promise((resolve, reject) =>
          store.put(i / chunk, piece, (err) =>
            err ? reject(err) : resolve(),
          ),
        )
      }
    }
    if (session !== s) return
    const client = (s.client = new WebTorrent({
      dht: false,
      lsd: false,
      webSeeds: false,
      maxConns: 5,
      tracker: { rtcConfig: { iceServers: servers } },
    }))
    client.on('error', fail)
    const torrent = client.add(bytes, {
      announce: [s.tracker],
      preloadedStore: store,
      storeCacheSlots: 0,
    })
    function update() {
      if (session !== s) return
      if (performance.now() >= s.expires) return stop('Session expired.')
      if (s.pausing || (!s.data && s.link)) return
      const progress = s.data
        ? torrent.uploaded + ' bytes uploaded. Receipt unknown.'
        : Math.floor(100 * torrent.progress) + '% received'
      report(
        (torrent.numPeers
          ? 'WebRTC peers · ' + torrent.numPeers
          : performance.now() - s.started < 30000
            ? 'Waiting for a peer'
            : 'No connected peer. Compare hashes and WSS addresses. Direct WebRTC may be unavailable on this network.') +
          '\n' +
          progress,
      )
    }
    clearTimeout(s.timer)
    s.timer = setInterval(update, 1000)
    update()
    torrent.on('wire', (wire) => {
      if (wire.type !== 'webrtc') fail()
      else s.connected = true
    })
    torrent.once('ready', () => {
      if (
        torrent.infoHash !== hash ||
        torrent.length !== length ||
        torrent.files.length !== 1 ||
        (s.data && torrent.downloaded !== length) ||
        (s.partial && [...s.partial.pieces.keys()].some(index => !torrent.bitfield.get(index)))
      ) return fail()
      if (!s.data && session === s && !torrent.done) {
        s.receiving = { torrent, store }
        ui.pause.hidden = false
      }
    })
    if (!s.data)
      torrent.once('done', async () => {
        if (session !== s || s.pausing) return
        s.receiving = null
        ui.pause.hidden = true
        try {
          const data = new Uint8Array(await torrent.files[0].arrayBuffer())
          s.digest = await verify(s.plan, data)
          if (session !== s) return
          if (s.expected && s.expected !== s.digest)
            return stop('File SHA-256 mismatch. Downloads blocked. Peers may have received pieces.')
          s.link = URL.createObjectURL(
            new Blob([data], { type: 'application/octet-stream' }),
          )
          showDigest(s.digest)
          if (s.connected && performance.now() < s.expires && !document.hidden) {
            const receipt = {
              format: 'chunks-browser-connection-v1',
              transport: 'WebRTC',
              verifiedAt: new Date().toISOString(),
              infoHashV1: hash,
              fileSha256: s.digest,
              verifiedBytes: length,
              previouslyCheckedBytes: s.partial?.reused ?? 0,
              expectedChecksumMatched: s.expected ? true : null,
            }
            s.receiptLink = URL.createObjectURL(
              new Blob([JSON.stringify(receipt, null, 2)], { type: 'application/json' }),
            )
            ui.saveReceipt.href = s.receiptLink
            ui.receiptPanel.hidden = false
          }
          ui.save.href = s.link
          s.definitionLink = URL.createObjectURL(
            new Blob([bytes], { type: 'application/x-bittorrent' }),
          )
          ui.saveDefinition.href = s.definitionLink
          ui.save.hidden = ui.disconnect.hidden = ui.saveDefinition.hidden = false
          report('Verified ' + length + ' bytes. ' +
            (s.partial ? 'Reused ' + byteCount(s.partial.reused, 'local') + '. ' : '') +
            (s.expected ? 'Expected SHA-256 matched. ' : '') + 'Still sharing until stopped.')
        } catch {
          fail()
        }
      })
  } catch {
    fail()
  }
}

// Incoming links can only fill Inspect. Never apply a link over another review.
function inspectLink() {
  if (!location.hash) return
  const raw = location.href
  const code = location.hash.slice(1)
  const page = raw.split('#')[0]
  try {
    history.replaceState(null, '', page)
    if (session || ui.code.value || ui.definition.files.length || ui.qr.files.length || ui.payload.files.length ||
        ui.expected.value || ui.tracker.value) {
      if (!session) report('Existing inputs kept. Open the definition link in a fresh tab.')
      return
    }
    if (definitionLink(page, code) !== raw) throw new Error()
    ui.role.value = 'inspect'
    ui.role.onchange()
    ui.code.value = code
    report('Definition link loaded. Check locally and compare the V1 hash before use.')
  } catch {
    if (!session) report('Unsupported definition link. Request the browser code or .torrent.')
  }
}
window.addEventListener('hashchange', inspectLink)
inspectLink()
