// The QR encoder (src/qr.ts) for the phone's one-time link. Run with `pnpm test`. A
// scanner's view was checked once by hand: macOS's own QR detector read back every text below.
import assert from 'node:assert/strict'
import { test } from 'node:test'
import { qrCode, qrPath } from '../src/qr.ts'

const versionOf = (m: boolean[][]) => (m.length - 17) / 4

test('the smallest version that holds the text, at level M', () => {
  // Byte capacity at level M: 14 in version 1, 26 in 2, 106 in 6, 122 in 7, 213 in 10.
  assert.equal(versionOf(qrCode('x'.repeat(14))), 1)
  assert.equal(versionOf(qrCode('x'.repeat(15))), 2)
  assert.equal(versionOf(qrCode('x'.repeat(106))), 6)
  assert.equal(versionOf(qrCode('x'.repeat(107))), 7)
  assert.equal(versionOf(qrCode('x'.repeat(213))), 10)
  // UTF-8: an umlaut takes two bytes.
  assert.equal(versionOf(qrCode('ä'.repeat(7))), 1)
  assert.equal(versionOf(qrCode('ä'.repeat(8))), 2)
  assert.throws(() => qrCode('x'.repeat(3000)))
})

test('finder patterns in three corners, and the format information twice, valid and alike', () => {
  for (const text of ['https://chiro.example.ts.net:8443/enroll?code=K7QM3XHD', 'x'.repeat(150)]) {
    const m = qrCode(text)
    const n = m.length
    const finder = (x: number, y: number) => {
      for (let dy = -3; dy <= 3; dy++) {
        for (let dx = -3; dx <= 3; dx++) {
          const d = Math.max(Math.abs(dx), Math.abs(dy))
          assert.equal(m[y + dy][x + dx], d !== 2, `finder at ${x},${y}`)
        }
      }
    }
    finder(3, 3)
    finder(n - 4, 3)
    finder(3, n - 4)
    // The dark module beside the lower finder.
    assert.equal(m[n - 8][8], true)
    // Both copies of the format information, read back.
    const bit = (x: number, y: number) => (m[y][x] ? 1 : 0)
    let first = 0
    const firstBits = [
      ...[0, 1, 2, 3, 4, 5].map((i) => bit(8, i)),
      bit(8, 7),
      bit(8, 8),
      bit(7, 8),
      ...[9, 10, 11, 12, 13, 14].map((i) => bit(14 - i, 8)),
    ]
    firstBits.forEach((b, i) => (first |= b << i))
    let second = 0
    for (let i = 0; i < 8; i++) second |= bit(n - 1 - i, 8) << i
    for (let i = 8; i < 15; i++) second |= bit(8, n - 15 + i) << i
    assert.equal(first, second)
    const data = (first ^ 0x5412) >>> 10
    assert.equal(data >>> 3, 0, 'level M')
    // The BCH remainder fits the data.
    let rem = data
    for (let i = 0; i < 10; i++) rem = (rem << 1) ^ ((rem >>> 9) * 0x537)
    assert.equal(((data << 10) | rem) ^ 0x5412, first)
  }
})

test('the SVG path draws one unit square per dark module, inside the quiet zone', () => {
  const m = qrCode('chiro')
  const dark = m.flat().filter(Boolean).length
  const path = qrPath(m)
  assert.equal(path.split('M').length - 1, dark)
  assert.ok(path.startsWith('M4 4h1v1h-1z'))
})
