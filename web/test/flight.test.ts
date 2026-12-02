// One request at a time (src/flight.ts): a document's plan is proposed once per click. Run with `pnpm test`.
import assert from 'node:assert/strict'
import { test } from 'node:test'
import { Flight } from '../src/flight.ts'

test('a second run while the first is on its way is dropped, and the next one after it runs', async () => {
  const busy: boolean[] = []
  const flight = new Flight((b) => busy.push(b))
  let release = () => {}
  let sent = 0
  const first = flight.run(
    () =>
      new Promise<void>((resolve) => {
        sent++
        release = resolve
      }),
  )
  assert.equal(flight.busy, true)
  assert.equal(await flight.run(async () => void sent++), false)
  assert.equal(sent, 1)
  release()
  assert.equal(await first, true)
  assert.equal(flight.busy, false)
  assert.equal(await flight.run(async () => void sent++), true)
  assert.equal(sent, 2)
  assert.deepEqual(busy, [true, false, true, false])
})

test('a run that fails frees the flight for the next', async () => {
  const flight = new Flight()
  await assert.rejects(flight.run(() => Promise.reject(new Error('409'))))
  assert.equal(flight.busy, false)
  assert.equal(await flight.run(async () => {}), true)
})
