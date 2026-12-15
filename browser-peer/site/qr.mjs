import { fromCode } from './definition.mjs'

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
    const canvas = document.createElement('canvas')
    const scale = Math.min(1, 1600 / Math.max(width, height))
    canvas.width = Math.max(1, Math.round(width * scale))
    canvas.height = Math.max(1, Math.round(height * scale))
    const ctx = canvas.getContext('2d')
    ctx.drawImage(bitmap, 0, 0, canvas.width, canvas.height)
    const pixels = ctx.getImageData(0, 0, canvas.width, canvas.height)
    const result = window.jsQR(pixels.data, pixels.width, pixels.height)
    if (!result || result.data.length > 1024) throw new Error()
    return fromCode(result.data)
  } finally {
    bitmap.close()
  }
}
