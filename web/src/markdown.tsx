import { Lexer, type Token, type Tokens } from 'marked'
import type { ReactNode } from 'react'

// Markdown from the vault is untrusted (a client may have written a note, a scan may carry an
// injection). marked only tokenizes it; this file turns the tokens into React elements, so raw HTML
// shows as text, links go only to http(s) and mailto, and no image is ever fetched.

export function Markdown({ source }: { source: string }) {
  // Obsidian embeds of the document itself (![[file.pdf]]) are the viewer's job, not the text's.
  const cleaned = source
    .split('\n')
    .filter((line) => !line.trim().startsWith('![['))
    .join('\n')
  const tokens = new Lexer({ gfm: true }).lex(cleaned)
  return <div className="markdown">{blocks(tokens)}</div>
}

function blocks(tokens: Token[]): ReactNode[] {
  return tokens.map((token, i) => block(token, i))
}

function block(token: Token, key: number): ReactNode {
  switch (token.type) {
    case 'heading': {
      const t = token as Tokens.Heading
      const level = Math.min(Math.max(t.depth + 1, 2), 6)
      const children = inline(t.tokens)
      if (level === 2) return <h2 key={key}>{children}</h2>
      if (level === 3) return <h3 key={key}>{children}</h3>
      if (level === 4) return <h4 key={key}>{children}</h4>
      if (level === 5) return <h5 key={key}>{children}</h5>
      return <h6 key={key}>{children}</h6>
    }
    case 'paragraph':
      return <p key={key}>{inline((token as Tokens.Paragraph).tokens)}</p>
    case 'text': {
      const t = token as Tokens.Text
      return <p key={key}>{t.tokens ? inline(t.tokens) : t.text}</p>
    }
    case 'list': {
      const t = token as Tokens.List
      const items = t.items.map((item, j) => (
        <li key={j}>
          {item.task && <input type="checkbox" checked={item.checked ?? false} readOnly disabled />}
          {listItem(item)}
        </li>
      ))
      return t.ordered ? (
        <ol key={key} start={typeof t.start === 'number' ? t.start : undefined}>
          {items}
        </ol>
      ) : (
        <ul key={key}>{items}</ul>
      )
    }
    case 'code':
      return (
        <pre key={key}>
          <code>{(token as Tokens.Code).text}</code>
        </pre>
      )
    case 'blockquote':
      return <blockquote key={key}>{blocks((token as Tokens.Blockquote).tokens)}</blockquote>
    case 'hr':
      return <hr key={key} />
    case 'table': {
      const t = token as Tokens.Table
      return (
        <div className="table-wrap" key={key}>
          <table>
            <thead>
              <tr>
                {t.header.map((cell, j) => (
                  <th key={j}>{inline(cell.tokens)}</th>
                ))}
              </tr>
            </thead>
            <tbody>
              {t.rows.map((row, r) => (
                <tr key={r}>
                  {row.map((cell, j) => (
                    <td key={j}>{inline(cell.tokens)}</td>
                  ))}
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )
    }
    case 'html':
      return (
        <pre key={key} className="raw">
          {(token as Tokens.HTML).text}
        </pre>
      )
    case 'space':
      return null
    default:
      return 'raw' in token ? <p key={key}>{String(token.raw)}</p> : null
  }
}

/** A list item: tight items hold `text` tokens with inline children; loose ones paragraphs. */
function listItem(item: Tokens.ListItem): ReactNode {
  return item.tokens.map((t, i) => {
    if (t.type === 'text') {
      const text = t as Tokens.Text
      return <span key={i}>{text.tokens ? inline(text.tokens) : text.text}</span>
    }
    if (t.type === 'checkbox') return null
    return block(t, i)
  })
}

function inline(tokens: Token[] | undefined): ReactNode[] {
  if (!tokens) return []
  return tokens.map((token, i) => {
    switch (token.type) {
      case 'text': {
        const t = token as Tokens.Text
        return t.tokens ? <span key={i}>{inline(t.tokens)}</span> : t.text
      }
      case 'escape':
        return (token as Tokens.Escape).text
      case 'strong':
        return <strong key={i}>{inline((token as Tokens.Strong).tokens)}</strong>
      case 'em':
        return <em key={i}>{inline((token as Tokens.Em).tokens)}</em>
      case 'del':
        return <del key={i}>{inline((token as Tokens.Del).tokens)}</del>
      case 'codespan':
        return <code key={i}>{(token as Tokens.Codespan).text}</code>
      case 'br':
        return <br key={i} />
      case 'link': {
        const t = token as Tokens.Link
        const children = inline(t.tokens)
        return safeHref(t.href) ? (
          <a key={i} href={t.href} target="_blank" rel="noopener noreferrer nofollow" title={t.href}>
            {children}
          </a>
        ) : (
          <span key={i}>{children}</span>
        )
      }
      case 'image': {
        // Never fetched: an image URL in a note is a way out of the server.
        const t = token as Tokens.Image
        return (
          <span key={i} className="muted">
            [image: {t.text || t.href}]
          </span>
        )
      }
      case 'html':
        return (token as Tokens.HTML).text
      default:
        return 'raw' in token ? String(token.raw) : null
    }
  })
}

function safeHref(href: string): boolean {
  try {
    const url = new URL(href, window.location.origin)
    return url.protocol === 'https:' || url.protocol === 'http:' || url.protocol === 'mailto:'
  } catch {
    return false
  }
}
