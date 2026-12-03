// What model calls used and what that comes to (src/usage.ts). Run with `pnpm test`.
import assert from 'node:assert/strict'
import { test } from 'node:test'
import { budgetField, estimate, parseBudget, parsePrice, priceField, share } from '../src/usage.ts'

test('an estimate is written in dollars and cents, and says so when it is less than a cent', () => {
  assert.equal(estimate(0), '≈ $0.00')
  assert.equal(estimate(0.0004), '< $0.01')
  assert.equal(estimate(0.005), '≈ $0.01')
  assert.equal(estimate(0.0234), '≈ $0.02')
  assert.equal(estimate(12.4), '≈ $12.40')
  assert.equal(estimate(1234.567), '≈ $1234.57')
})

test('a budget is entered in million tokens and kept in tokens', () => {
  assert.equal(parseBudget('2'), 2_000_000)
  assert.equal(parseBudget(' 0.5 '), 500_000)
  // A comma is a decimal point where you write one.
  assert.equal(parseBudget('0,25'), 250_000)
  assert.equal(parseBudget('0.000001'), 1)
  // An empty field is no budget; what is no number, or less than a token, is nothing to save.
  assert.equal(parseBudget(''), null)
  assert.equal(parseBudget('   '), null)
  for (const text of ['0', '-1', 'two', '1e6', '2 M', '1.2.3', '0.0000001']) assert.equal(parseBudget(text), undefined, text)

  assert.equal(budgetField(2_000_000), '2')
  assert.equal(budgetField(500_000), '0.5')
  assert.equal(budgetField(1), '0.000001')
  assert.equal(budgetField(null), '')
  assert.equal(budgetField(undefined), '')
  // What the field shows is what it takes back.
  for (const tokens of [1, 400, 250_000, 2_000_000, 123_456_789]) assert.equal(parseBudget(budgetField(tokens)), tokens)
})

test('a price is a number from nothing up, or none', () => {
  assert.equal(parsePrice('0.8'), 0.8)
  assert.equal(parsePrice('4'), 4)
  assert.equal(parsePrice('0'), 0)
  assert.equal(parsePrice('3,5'), 3.5)
  assert.equal(parsePrice(''), null)
  for (const text of ['-1', 'free', '$3', '1e3']) assert.equal(parsePrice(text), undefined, text)
  assert.equal(priceField(0.8), '0.8')
  assert.equal(priceField(0), '0')
  assert.equal(priceField(null), '')
})

test('the part of a budget that is used never leaves the bar', () => {
  assert.equal(share(0, 2_000_000), 0)
  assert.equal(share(500_000, 2_000_000), 25)
  assert.equal(share(2_000_000, 2_000_000), 100)
  assert.equal(share(2_400_000, 2_000_000), 100)
  assert.equal(share(10, 0), 100)
})
