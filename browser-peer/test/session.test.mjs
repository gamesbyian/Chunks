import assert from 'node:assert/strict'
import { test } from 'node:test'
import { PeerSession } from '../site/session.mjs'

test('replacing or retiring a session revokes its own download URLs', async () => {
  const session = new PeerSession()
  const stale = session.offerDownload('definition', new Blob(['first']))
  const current = session.offerDownload('definition', new Blob(['second']))
  const payload = session.offerDownload('payload', new Blob(['verified bytes']))

  await assert.rejects(fetch(stale))
  assert.equal(await (await fetch(current)).text(), 'second')
  assert.equal(await (await fetch(payload)).text(), 'verified bytes')

  await session.dispose()
  assert.equal(session.hasDownload('payload'), false)
  await assert.rejects(fetch(current))
  await assert.rejects(fetch(payload))
})

test('disposing during a disconnect joins the same close and cancels its background work', async () => {
  const session = new PeerSession()
  let calls = 0
  let finish
  session.client = { destroy: callback => { calls++; finish = callback } }
  session.cancelScan = () => { session.scanCancelled = true }
  session.cancelCheck = () => { session.checkCancelled = true }
  session.expires = performance.now()
  session.expire(() => assert.fail('disposed session ran its deadline callback'))

  const disconnect = session.disconnect()
  const disposed = session.dispose()
  assert.equal(calls, 1)
  assert.equal(session.scanCancelled, true)
  assert.equal(session.checkCancelled, true)

  finish()
  await Promise.all([disconnect, disposed])
  assert.equal(calls, 1)
})
