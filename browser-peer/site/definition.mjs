// Accept only the canonical, public, single-file info-only dictionary from Chunks.
// Never let a URL, extra key, private flag or alternate discovery route reach the client.
const decoder = new TextDecoder('utf-8', { fatal: true, ignoreBOM: true })
const requireValid = (ok) => {
  if (!ok) throw new Error('Invalid public definition')
}
export const limit = 64 * 1024 * 1024
export const hex = (data) =>
  Array.from(data, (b) => b.toString(16).padStart(2, '0')).join('')
const sha1 = async (data) =>
  new Uint8Array(await crypto.subtle.digest('SHA-1', data))

// One STUN server the person names, as host:port. Empty means that no address service is contacted.
export function iceServers(value) {
  const text = value.trim().replace(/^stun:/, '')
  if (!text) return []
  requireValid(/^[A-Za-z0-9](?:[A-Za-z0-9.-]{0,251}[A-Za-z0-9])?:[0-9]{1,5}$/.test(text) && !text.includes('..'))
  const port = Number(text.slice(text.lastIndexOf(':') + 1))
  requireValid(port >= 1 && port <= 65535)
  return [{ urls: 'stun:' + text }]
}

export function signaling(value) {
  requireValid(value.length <= 512)
  const url = new URL(value)
  requireValid(
    url.protocol === 'wss:' &&
      url.href === value &&
      // WebTorrent removes a final slash before dialing. Only the root stays equivalent.
      (url.pathname === '/' || !url.pathname.endsWith('/')) &&
      /^wss:\/\/[a-z0-9.-]+(?::[0-9]+)?\/[A-Za-z0-9._/-]*$/.test(value) &&
      !url.username &&
      !url.password,
  )
  return url.href
}

export function fromCode(text) {
  requireValid(text.length <= 140000 && text.startsWith('chunks-peer-v1:'))
  const binary = atob(text.slice(15))
  requireValid(btoa(binary) === text.slice(15))
  return Uint8Array.from(binary, (c) => c.charCodeAt(0))
}

export async function parse(bytes) {
  requireValid(bytes.length <= 100000)
  let i = 0
  function take(n) {
    requireValid(n > 0 && n <= bytes.length - i)
    const start = i
    i += n
    return bytes.subarray(start, i)
  }
  function literal(s) {
    const data = take(s.length)
    requireValid(data.every((b, j) => b === s.charCodeAt(j)))
  }
  function number(end) {
    const start = i
    while (bytes[i] >= 48 && bytes[i] <= 57) i++
    requireValid(i > start && i - start <= 9 && bytes[start] !== 48)
    const n = Number(decoder.decode(bytes.subarray(start, i)))
    literal(end)
    return n
  }
  literal('d4:info')
  const start = i
  literal('d6:lengthi')
  const length = number('e')
  requireValid(length <= limit)
  literal('4:name')
  const name = decoder.decode(take(number(':')))
  requireValid(
    name.length <= 255 &&
      name.trim() &&
      !/[/\\\p{Cc}\p{Cf}]/u.test(name) &&
      !/^\.{1,2}$/.test(name),
  )
  literal('12:piece lengthi')
  const chunk = number('e')
  requireValid(
    chunk >= 16384 && chunk <= 16777216 && (chunk & (chunk - 1)) === 0,
  )
  literal('6:pieces')
  const pieces = take(number(':'))
  requireValid(pieces.length === 20 * Math.ceil(length / chunk))
  literal('ee')
  requireValid(i === bytes.length)
  return {
    name,
    length,
    chunk,
    pieces,
    bytes,
    hash: hex(await sha1(bytes.subarray(start, -1))),
  }
}

// All copies start at file offset zero. Never invent missing bytes or write to an input.
export class MissingPieces extends Error {
  constructor(count, start, end) {
    super('Missing or damaged pieces: ' + count + '. First missing piece spans bytes ' + start + '–' + end +
      ' (counting from zero). Choose another copy containing that whole piece.')
  }
}

// Only whole pieces at their original offsets may enter the peer's store.
async function matchingPiece(plan, file, start, end, active) {
  requireValid(active())
  if (file.size < end) return null
  const piece = new Uint8Array(await file.slice(start, end).arrayBuffer())
  return checkPiece(plan, start / plan.chunk, piece, active)
}

export async function checkPiece(plan, index, piece, active) {
  const start = index * plan.chunk
  requireValid(Number.isSafeInteger(index) && index >= 0 && start < plan.length &&
    piece.length === Math.min(plan.chunk, plan.length - start) && active())
  const digest = await sha1(piece)
  requireValid(active())
  const offset = 20 * index
  return digest.every((b, j) => b === plan.pieces[offset + j]) ? piece : null
}

// Use one verified source per offset. Missing offsets remain absent from the peer store.
async function scanCopies(plan, files, active, accept) {
  requireValid(files.length >= 1 && files.length <= 4)
  requireValid(files.every(file => file?.size > 0 && file.size <= plan.length))
  const used = files.map(() => 0)
  let missing = 0
  let firstGap
  for (let start = 0; start < plan.length; start += plan.chunk) {
    const end = Math.min(plan.length, start + plan.chunk)
    let found = false
    for (const [index, file] of files.entries()) {
      const piece = await matchingPiece(plan, file, start, end, active)
      if (!piece) continue
      accept(piece, start)
      used[index]++
      found = true
      break
    }
    requireValid(active())
    if (!found) {
      missing++
      firstGap ??= [start, end - 1]
    }
  }
  return { used, missing, firstGap }
}

export async function resumePieces(plan, file, active, additional = []) {
  const pieces = new Map()
  let reused = 0
  const { used } = await scanCopies(plan, [file, ...additional], active, (piece, start) => {
    pieces.set(start / plan.chunk, piece)
    reused += piece.length
  })
  return { pieces, reused, used }
}

// A disconnected snapshot is immutable. Never offer additional local bytes to the peer store.
export async function completeFromCopy(plan, pieces, file, active, additional = []) {
  const files = [file, ...additional]
  requireValid(active() && files.length <= 4 && files.every(item => item?.size > 0 && item.size <= plan.length))
  const offline = new Map(pieces)
  let missing = 0
  let firstGap
  for (let start = 0; start < plan.length; start += plan.chunk) {
    const end = Math.min(plan.length, start + plan.chunk)
    const index = start / plan.chunk
    let piece = pieces.get(index)
    for (const candidate of files) {
      if (piece) break
      piece = await matchingPiece(plan, candidate, start, end, active)
    }
    requireValid(active())
    if (!piece) {
      firstGap ??= [start, end - 1]
      missing += end - start
    } else {
      requireValid(piece.length === end - start)
      offline.set(index, piece)
    }
  }
  if (missing) return { missing, firstGap, offline }
  const data = new Uint8Array(plan.length)
  for (const [index, piece] of offline) data.set(piece, index * plan.chunk)
  const digest = await verify(plan, data)
  requireValid(active())
  return { data, digest }
}

export async function recoverPieces(plan, files, active) {
  requireValid(files.length >= 2)
  const data = new Uint8Array(plan.length)
  const { used, missing, firstGap } = await scanCopies(plan, files, active, (piece, start) => data.set(piece, start))
  if (missing) throw new MissingPieces(missing, ...firstGap)
  return { data, used }
}

export async function verify(plan, data) {
  requireValid(data.length === plan.length)
  for (let i = 0, offset = 0; i < data.length; i += plan.chunk, offset += 20) {
    const digest = await sha1(data.subarray(i, i + plan.chunk))
    requireValid(digest.every((b, j) => b === plan.pieces[offset + j]))
  }
  return fileDigest(data)
}

export async function fileDigest(data) {
  return hex(new Uint8Array(await crypto.subtle.digest('SHA-256', data)))
}

// A separate, unpredictable single-piece swarm for each connectivity check.
export async function testPeer() {
  const data = crypto.getRandomValues(new Uint8Array(16384))
  const prefix = new TextEncoder().encode(
    'd4:infod6:lengthi16384e4:name15:chunks-test.bin12:piece lengthi16384e6:pieces20:',
  )
  const bytes = new Uint8Array([...prefix, ...await sha1(data), 101, 101])
  return { data, code: 'chunks-peer-v1:' + btoa(String.fromCharCode(...bytes)) }
}

// Always build from payload bytes. No original path, timestamps or discovery endpoints.
export async function createDefinition(data, name, active = () => true, compact = false) {
  requireValid(data.length > 0 && data.length <= limit)
  requireValid(typeof name === 'string' && /^[\p{L}\p{N}][\p{L}\p{M}\p{N} ._-]*$/u.test(name) &&
    !name.endsWith('.') && name.trim() === name)
  const nameLength = new TextEncoder().encode(name).length
  requireValid(nameLength <= 255)
  // Leave room for the maximum public name within the Android QR budget.
  let chunk = 16384
  const maxPieces = nameLength <= 120 ? 24 : 16
  if (compact) while (data.length > maxPieces * chunk) chunk *= 2
  const count = Math.ceil(data.length / chunk)
  const prefix = new TextEncoder().encode(
    'd4:infod6:lengthi' + data.length + 'e4:name' + nameLength + ':' + name +
      '12:piece lengthi' + chunk + 'e6:pieces' + count * 20 + ':',
  )
  const bytes = new Uint8Array(prefix.length + count * 20 + 2)
  bytes.set(prefix)
  for (let i = 0; i < count; i++) {
    requireValid(active())
    bytes.set(await sha1(data.subarray(i * chunk, (i + 1) * chunk)), prefix.length + i * 20)
  }
  bytes.set([101, 101], bytes.length - 2)
  const plan = await parse(bytes)
  return { plan, code: toCode(plan) }
}

export function toCode({ bytes }) {
  let binary = ''
  for (const byte of bytes) binary += String.fromCharCode(byte)
  return 'chunks-peer-v1:' + btoa(binary)
}

// Only the current trusted HTTPS root. Never carry a path token, account, query or signaling endpoint.
export function definitionLink(page, code) {
  const url = new URL(page)
  requireValid(url.protocol === 'https:' && page === url.origin + '/' && page.length + 1 + code.length <= 2048)
  fromCode(code)
  return page + '#' + code
}

// A named checksum is an exact public filename, never a path to resolve or fetch.
// Empty means optional. Null refuses the whole input, including unrelated malformed rows.
export function expectedChecksum(input, name) {
  if (input.length > 4096) return null
  if (!input.trim()) return ''
  if (/^[0-9a-f]{64}$/i.test(input.trim())) return input.trim().toLowerCase()
  const rows = new Map()
  for (const line of input.replace(/^\uFEFF/, '').split(/\r?\n/)) {
    if (!line) continue
    const row = /^([a-fA-F0-9]{64}) [ *]([^/\\\p{Cc}\p{Cf}\p{Zl}\p{Zp}]+)$/u.exec(line)
    if (!row || !row[2].trim() || /^\.{1,2}$/.test(row[2]) || rows.has(row[2])) return null
    rows.set(row[2], row[1].toLowerCase())
  }
  return rows.get(name) ?? null
}
