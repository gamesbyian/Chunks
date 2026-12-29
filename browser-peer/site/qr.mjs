import encode from './qrcode.mjs'
import { fromCode, parse } from './definition.mjs'

// PNGs and live frames recognize the same bounded public browser code.
function decodeFrame(ctx, source, width, height, maxSide) {
  const scale = Math.min(1, maxSide / Math.max(width, height))
  const w = Math.max(1, Math.round(width * scale))
  const h = Math.max(1, Math.round(height * scale))
  if (ctx.canvas.width !== w) ctx.canvas.width = w
  if (ctx.canvas.height !== h) ctx.canvas.height = h
  ctx.drawImage(source, 0, 0, w, h)
  const pixels = ctx.getImageData(0, 0, w, h)
  const result = window.jsQR(pixels.data, pixels.width, pixels.height)
  if (!result) return null
  if (result.data.length > 1024) throw new Error()
  return { code: result.data, bytes: fromCode(result.data) }
}

// Decode only local PNG screenshots. Never navigate a QR payload or use it for signaling.
export async function readQr(file) {
  if (file.size > 8 * 1024 * 1024) throw new Error()
  const header = new DataView(await file.slice(0, 24).arrayBuffer())
  const width = header.getUint32(16)
  const height = header.getUint32(20)
  if (header.getUint32(0) !== 0x89504e47 || header.getUint32(4) !== 0x0d0a1a0a ||
      header.getUint32(8) !== 13 || header.getUint32(12) !== 0x49484452 ||
      !width || !height || width > 4096 || height > 4096 || width * height > 8000000)
    throw new Error()
  const bitmap = await createImageBitmap(file)
  try {
    if (bitmap.width !== width || bitmap.height !== height) throw new Error()
    const ctx = document.createElement('canvas').getContext('2d')
    const decoded = decodeFrame(ctx, bitmap, width, height, 1600)
    if (!decoded) throw new Error()
    return decoded.bytes
  } finally {
    bitmap.close()
  }
}

/** Own the camera, preview and timers from permission request through one terminal result. */
export function scanQr(video, onReady) {
  const ctx = document.createElement('canvas').getContext('2d', { willReadFrequently: true })
  let active = true
  let stream, next, resolve
  const result = new Promise(done => { resolve = done })
  const deadline = setTimeout(() => finish({ reason: 'expired' }), 30000)

  function finish(outcome) {
    if (!active) return
    active = false
    clearTimeout(deadline)
    clearTimeout(next)
    stream?.getTracks().forEach(track => track.stop())
    if (stream && video.srcObject === stream) {
      video.pause()
      video.srcObject = null
    }
    if (ctx) ctx.canvas.width = 0
    resolve(outcome)
  }

  async function frame() {
    if (!active) return
    try {
      if (video.readyState >= 2 && video.videoWidth && video.videoHeight) {
        const decoded = decodeFrame(ctx, video, video.videoWidth, video.videoHeight, 1280)
        if (decoded) {
          await parse(decoded.bytes)
          return finish({ code: decoded.code })
        }
      }
      next = setTimeout(frame, 250)
    } catch {
      finish({ reason: 'unsupported' })
    }
  }

  async function start() {
    try {
      const granted = await navigator.mediaDevices.getUserMedia({
        audio: false, video: { facingMode: { ideal: 'environment' }, width: { ideal: 1280 } },
      })
      // A late grant belongs to this canceled scan and cannot touch a newer preview.
      if (!active) {
        granted.getTracks().forEach(track => track.stop())
        return
      }
      stream = granted
      video.srcObject = stream
      await video.play()
      if (!active) return
      onReady()
      frame()
    } catch {
      finish({ reason: 'unavailable' })
    }
  }
  start()
  return { result, cancel: () => finish({ reason: 'cancelled' }) }
}

// Encode only the public definition and check the actual PNG with the recipient decoder.
export async function renderQr(code) {
  if (code.length > 1024) throw new Error()
  const bytes = fromCode(code)
  const matrix = encode(0, 'M')
  matrix.addData(code, 'Byte')
  matrix.make()
  const n = matrix.getModuleCount()
  const canvas = document.createElement('canvas')
  const scale = 8
  canvas.width = canvas.height = (n + 8) * scale
  const ctx = canvas.getContext('2d')
  ctx.fillStyle = '#fff'
  ctx.fillRect(0, 0, canvas.width, canvas.height)
  ctx.fillStyle = '#000'
  for (let y = 0; y < n; y++)
    for (let x = 0; x < n; x++)
      if (matrix.isDark(y, x)) ctx.fillRect((x + 4) * scale, (y + 4) * scale, scale, scale)
  const png = await new Promise((resolve) => canvas.toBlob(resolve, 'image/png'))
  const decoded = await readQr(png)
  if (bytes.length !== decoded.length || !bytes.every((b, i) => b === decoded[i])) throw new Error()
  return { canvas, png }
}
