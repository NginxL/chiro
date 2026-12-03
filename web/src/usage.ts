// What chiro's model calls used and what that comes to: for the Chat page and the AI providers page.
// The tokens are what a provider said its calls used. The estimate comes from the prices you
// entered for a provider; chiro has no price list of its own, and an estimate never stops a call.

/** An estimate as providers list their prices, in US dollars: "≈ $0.02", "≈ $12.40"; under half a cent, "< $0.01". */
export function estimate(cost: number): string {
  if (cost <= 0) return '≈ $0.00'
  if (cost < 0.005) return '< $0.01'
  return `≈ $${cost.toFixed(2)}`
}

/** A budget in tokens as its field shows it, in millions: 2000000 is "2", 500000 is "0.5"; none is "". */
export function budgetField(tokens: number | null | undefined): string {
  if (tokens === null || tokens === undefined) return ''
  return String(Number((tokens / 1_000_000).toFixed(6)))
}

/** A decimal number as you write it, with a point or a comma; NaN for anything else. */
function decimal(text: string): number {
  const t = text.trim().replace(',', '.')
  return /^\d+(\.\d+)?$/.test(t) ? Number(t) : Number.NaN
}

/**
 * What a budget field holds, in tokens: null for an empty field (no budget), undefined for what
 * is no budget (not a number, or less than one token).
 */
export function parseBudget(text: string): number | null | undefined {
  if (!text.trim()) return null
  const tokens = Math.round(decimal(text) * 1_000_000)
  return Number.isFinite(tokens) && tokens >= 1 ? tokens : undefined
}

/** A price as its field shows it; none is "". */
export function priceField(price: number | null | undefined): string {
  return price === null || price === undefined ? '' : String(price)
}

/** What a price field holds: null for an empty field (no price), undefined for what is no price. */
export function parsePrice(text: string): number | null | undefined {
  if (!text.trim()) return null
  const price = decimal(text)
  return Number.isFinite(price) ? price : undefined
}

/** How much of a budget is used, in percent from 0 to 100, for a bar. */
export function share(used: number, budget: number): number {
  if (budget <= 0) return 100
  return Math.max(0, Math.min(100, Math.round((100 * used) / budget)))
}
