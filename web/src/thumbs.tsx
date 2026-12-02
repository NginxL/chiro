import { useState } from 'react'
import { fileKind, formatDate, hasThumb, isQuarantined, splitFolderName } from './format.ts'
import { Icon } from './icons.tsx'
import type { DocSummary } from './types.ts'
import { AreaTab, Link, QuarantineBadge, TierBadge } from './ui.tsx'

/**
 * A document's first page, small, as a tile or the search shows it. [width] is in CSS pixels; the
 * server draws the next of its widths up for this screen. Without a picture, or when drawing
 * fails, the file's kind as an icon.
 */
export function Thumb({ doc, width, className }: { doc: DocSummary; width: number; className?: string }) {
  const [failed, setFailed] = useState<string | null>(null)
  const [wide, setWide] = useState(false)
  const pixels = Math.round(width * Math.min(2, window.devicePixelRatio || 1))
  const src = hasThumb(doc) ? `/api/documents/${doc.id}/thumbnail?width=${pixels}` : null
  const cls = `thumb${className ? ` ${className}` : ''}`
  if (!src || failed === src) {
    return (
      <span className={`${cls} thumb-none`} aria-hidden="true">
        <Icon name={fileKind(doc).icon} size={Math.max(16, Math.min(32, Math.round(width / 5)))} />
      </span>
    )
  }
  return (
    <span className={`${cls}${wide ? ' wide' : ''}`} aria-hidden="true">
      <img
        src={src}
        alt=""
        loading="lazy"
        decoding="async"
        onLoad={(e) => setWide(e.currentTarget.naturalWidth > e.currentTarget.naturalHeight)}
        onError={() => setFailed(src)}
      />
    </span>
  )
}

/**
 * One document as a tile (the Vault's Tiles view): its first page, the title, the
 * correspondent, and below them its tier's shape, the date and the folder's number with its tab.
 */
export function DocTile({ doc, folder = true }: { doc: DocSummary; folder?: boolean }) {
  const last = doc.folder ? (doc.folder.split('/').pop() ?? '') : ''
  const { number } = splitFolderName(last)
  const body = (
    <>
      <Thumb doc={doc} width={176} className="tile-thumb" />
      <span className="tile-title">{doc.title}</span>
      {doc.correspondent && <span className="tile-from">{doc.correspondent}</span>}
      <span className="tile-meta">
        <TierBadge tier={doc.tier} compact />
        <QuarantineBadge flags={doc.flags} compact />
        {doc.held && <span className="flag" title="On hold: it cannot be trashed by a client, and no purge deletes it.">on hold</span>}
        <span className="tile-date">{doc.date ? formatDate(doc.date) : ''}</span>
        {folder && number && (
          <span className="tile-where" title={doc.folder}>
            <AreaTab path={doc.folder} />
            <span className="jd">{number}</span>
          </span>
        )}
      </span>
    </>
  )
  const cls = `doc-tile${isQuarantined(doc) ? ' quarantined' : ''}`
  return doc.id ? (
    <Link to={`/documents/${doc.id}`} className={cls} title={doc.title}>
      {body}
    </Link>
  ) : (
    <div className={cls}>{body}</div>
  )
}

export function DocTiles({ docs, folder = true, here }: { docs: DocSummary[]; folder?: boolean; here?: string }) {
  return (
    <div className="doc-tiles">
      {docs.map((d) => (
        <DocTile key={d.id ?? d.path} doc={d} folder={folder && d.folder !== here} />
      ))}
    </div>
  )
}
