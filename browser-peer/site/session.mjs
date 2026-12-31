/** Transient resources of one visible browser peer session. The page owns rendering and consent. */
export class PeerSession {
  #downloads = new Map()
  #deadline
  #report
  #disconnecting

  constructor(state) {
    Object.assign(this, state)
  }

  offerDownload(slot, blob) {
    const previous = this.#downloads.get(slot)
    if (previous) URL.revokeObjectURL(previous)
    const url = URL.createObjectURL(blob)
    this.#downloads.set(slot, url)
    return url
  }

  hasDownload(slot) {
    return this.#downloads.has(slot)
  }

  expire(action) {
    clearTimeout(this.#deadline)
    this.#deadline = setTimeout(action, Math.max(0, this.expires - performance.now()))
  }

  reportEverySecond(action) {
    this.stopReporting()
    this.#report = setInterval(action, 1000)
  }

  stopReporting() {
    clearInterval(this.#report)
    this.#report = undefined
  }

  get disconnecting() {
    return this.#disconnecting !== undefined
  }

  disconnect() {
    if (this.#disconnecting) return this.#disconnecting
    if (!this.client || this.client.destroyed) return Promise.resolve()
    this.#disconnecting = new Promise((resolve, reject) => {
      this.client.destroy(error => error ? reject(error) : resolve())
    })
    return this.#disconnecting
  }

  dispose() {
    this.cancelScan?.()
    this.cancelCheck?.()
    clearTimeout(this.#deadline)
    this.stopReporting()
    for (const url of this.#downloads.values()) URL.revokeObjectURL(url)
    this.#downloads.clear()
    return this.disconnect()
  }
}

/** Capture only the pieces marked complete before the client is disconnected. */
export function captureCompletePieces(pieceCount, bitfield, store) {
  return new Promise((resolve, reject) => {
    const captured = new Map()
    let pending = 1
    const received = () => {
      if (--pending === 0) resolve(captured)
    }
    for (let index = 0; index < pieceCount; index++) {
      if (!bitfield.get(index)) continue
      pending++
      store.get(index, (error, bytes) => {
        if (error) reject(error)
        else {
          captured.set(index, bytes)
          received()
        }
      })
    }
    received()
  })
}
