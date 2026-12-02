import { typeName } from './format.ts'
import type { SearchFacets } from './types.ts'
import { Icon } from './icons.tsx'
import { TierBadge } from './ui.tsx'
import type { Filter, VaultParams } from './vault.ts'

const TIER_ORDER = ['open', 'redacted', 'ask', 'sealed']

/**
 * What the listed documents are: how many per year, type and tier. A press filters by
 * it; pressed again, the filter goes.
 */
export function FacetStrip({
  facets,
  p,
  set,
}: {
  facets: SearchFacets
  p: VaultParams
  set: (change: Partial<Record<Filter, string>>) => void
}) {
  const years = Object.entries(facets.years)
    .filter(([y]) => y !== '')
    .sort(([a], [b]) => a.localeCompare(b))
  const undated = facets.years[''] ?? 0
  const most = Math.max(1, ...years.map(([, n]) => n))
  const types = Object.entries(facets.types).sort(([a, x], [b, y]) => y - x || a.localeCompare(b))
  const tiers = TIER_ORDER.filter((t) => facets.tiers[t]).map((t) => [t, facets.tiers[t]] as const)
  const yearOf = (y: string) => p.from === `${y}-01-01` && p.to === `${y}-12-31`

  return (
    <section id="vault-facets" className="facets" aria-label="What the list holds">
      {years.length > 0 && (
        <div className="facet">
          <h2 className="facet-title">When</h2>
          <div className="years">
            {years.map(([y, n]) => {
              const on = yearOf(y)
              return (
                <button
                  key={y}
                  className={`year${on ? ' on' : ''}`}
                  aria-pressed={on}
                  aria-label={`${y}: ${n}`}
                  title={`${y}: ${n}`}
                  onClick={() => set(on ? { from: '', to: '' } : { from: `${y}-01-01`, to: `${y}-12-31` })}
                >
                  <span className="bar" style={{ height: `${0.25 + (1.75 * n) / most}rem` }} />
                  <span className="year-label">{years.length > 8 ? `’${y.slice(2)}` : y}</span>
                </button>
              )
            })}
          </div>
          {undated > 0 && <p className="facet-note">{undated} without a date</p>}
        </div>
      )}
      {types.length > 0 && (
        <div className="facet">
          <h2 className="facet-title">Type</h2>
          <div className="chips">
            {types.slice(0, 10).map(([t, n]) => {
              const on = p.type !== '' && p.type === t
              return (
                <button
                  key={t || '-'}
                  className={`chip${on ? ' on' : ''}`}
                  aria-pressed={on}
                  disabled={t === ''}
                  onClick={() => set({ type: on ? '' : t })}
                >
                  {t ? typeName(t) : 'no type'} <span className="chip-count">{n}</span>
                </button>
              )
            })}
          </div>
        </div>
      )}
      {((facets.quarantined ?? 0) > 0 || p.quarantine === 'true') && (
        <div className="facet">
          <h2 className="facet-title">Quarantine</h2>
          <div className="chips">
            <button
              className={`chip quarantine-chip${p.quarantine === 'true' ? ' on' : ''}`}
              aria-pressed={p.quarantine === 'true'}
              onClick={() => set({ quarantine: p.quarantine === 'true' ? '' : 'true' })}
            >
              <Icon name="quarantine" size={14} />
              In quarantine <span className="chip-count">{facets.quarantined ?? 0}</span>
            </button>
          </div>
        </div>
      )}
      {tiers.length > 0 && (
        <div className="facet">
          <h2 className="facet-title">Tier</h2>
          <div className="chips">
            {tiers.map(([t, n]) => {
              const on = p.tier === t
              return (
                <button key={t} className={`chip tier-chip${on ? ' on' : ''}`} aria-pressed={on} onClick={() => set({ tier: on ? '' : t })}>
                  <TierBadge tier={t} /> <span className="chip-count">{n}</span>
                </button>
              )
            })}
          </div>
        </div>
      )}
    </section>
  )
}
