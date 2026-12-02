import { api } from './api.ts'
import { useLoad } from './hooks.ts'
import { Loading, Notice } from './ui.tsx'

type Pages = { pages: { width: number; height: number }[] }

/**
 * Whether this browser shows a PDF in a frame. Chrome on Android has no PDF viewer at all, and a
 * touch screen's viewer (iOS) shows a frame's first page only; both get the pages as pictures.
 */
function framesPdf(): boolean {
  return navigator.pdfViewerEnabled !== false && !window.matchMedia('(pointer: coarse)').matches
}

/** A PDF: in the browser's own viewer where it has one, else its pages as pictures the server draws. */
export function PdfView({ id, title, small }: { id: string; title: string; small?: boolean }) {
  const file = `/api/documents/${id}/file`
  if (framesPdf()) return <iframe className={`pdf${small ? ' small' : ''}`} src={file} title={title} />
  return <PdfPages id={id} title={title} file={file} small={small} />
}

function PdfPages({ id, title, file, small }: { id: string; title: string; file: string; small?: boolean }) {
  const pages = useLoad(() => api.get<Pages>(`/api/documents/${id}/pages`), [id])
  if (pages.error) {
    return (
      <Notice>
        chiro cannot show this PDF’s pages ({pages.error}). <a href={`${file}?download=1`}>Download it</a>.
      </Notice>
    )
  }
  if (!pages.data) return <Loading />
  // Wide enough for the screen's pixels, in steps, so the pictures stay sharp without being redrawn for every width.
  const width = Math.min(1600, Math.ceil((window.innerWidth * window.devicePixelRatio) / 200) * 200)
  const count = pages.data.pages.length
  return (
    <div className={`pdf-pages${small ? ' small' : ''}`} role="document" aria-label={title}>
      {pages.data.pages.map((p, i) => (
        <img
          key={i}
          src={`/api/documents/${id}/pages/${i + 1}?width=${width}`}
          width={p.width}
          height={p.height}
          loading={i === 0 ? 'eager' : 'lazy'}
          alt={`Page ${i + 1} of ${count}`}
        />
      ))}
    </div>
  )
}
