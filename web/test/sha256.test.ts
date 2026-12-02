// The browser's SHA-256 (src/sha256.ts) against Node's: an import resumes and deduplicates by
// these hashes, so they must be exactly the server's. Run with `pnpm test`.
import { createHash, randomBytes } from 'node:crypto'
import assert from 'node:assert/strict'
import { test } from 'node:test'
import { Sha256, hashFile, hashText } from '../src/sha256.ts'

test('every length around the block and padding boundaries, fed in uneven pieces', () => {
  for (const size of [0, 1, 55, 56, 57, 63, 64, 65, 119, 120, 128, 1000, 65_536, 300_007]) {
    const data = randomBytes(size)
    const hash = new Sha256()
    const steps = [1, 7, 64, 100, 4096, 333]
    for (let i = 0, s = 0; i < data.length; s++) {
      const n = steps[s % steps.length]
      hash.update(new Uint8Array(data.subarray(i, i + n)))
      i += n
    }
    assert.equal(hash.hex(), createHash('sha256').update(data).digest('hex'), `size ${size}`)
  }
})

test('known values', async () => {
  assert.equal(await hashText('abc'), 'ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad')
  assert.equal(await hashText(''), 'e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855')
})

test('a file read in pieces hashes like its bytes', async () => {
  const data = randomBytes(9 << 20)
  const read: number[] = []
  const hex = await hashFile(new Blob([data]), (n) => read.push(n))
  assert.equal(hex, createHash('sha256').update(data).digest('hex'))
  assert.equal(read.reduce((a, b) => a + b, 0), data.length)
  assert.ok(read.length > 1)
})
