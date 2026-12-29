/** Transient resources of one visible browser peer session. The page owns rendering and consent. */
export class PeerSession {
  #downloads = new Map()
  #timer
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

  clearTimer() {
    // Window timeout and interval IDs are allocated from the same pool.
    clearTimeout(this.#timer)
    this.#timer = undefined
  }

  expire(action) {
    this.clearTimer()
    this.#timer = setTimeout(action, Math.max(0, this.expires - performance.now()))
  }

  reportEverySecond(action) {
    this.clearTimer()
    this.#timer = setInterval(action, 1000)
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
    this.clearTimer()
    for (const url of this.#downloads.values()) URL.revokeObjectURL(url)
    this.#downloads.clear()
    return this.disconnect()
  }
}
