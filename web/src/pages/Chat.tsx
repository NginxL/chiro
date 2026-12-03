import { useCallback, useEffect, useLayoutEffect, useReducer, useRef, useState, type ReactNode } from 'react'
import { api, ApiError, message } from '../api.ts'
import { keepChoices, keptFor, opened, shortens, shown, sources, streaming, thread, tokenCount, turns, type Turn } from '../chat.ts'
import { count, relative, tierName } from '../format.ts'
import { useFlight, useLoad, useMedia } from '../hooks.ts'
import { Icon, type IconName } from '../icons.tsx'
import { Markdown } from '../markdown.tsx'
import { navigate } from '../router.ts'
import { estimate } from '../usage.ts'
import type { ChatClientView, ChatEvent, ChatItemView, ChatView, ConversationRef, ConversationView, Done } from '../types.ts'
import { ActionBar, ConfirmButton, ConfirmDialog, Empty, ErrorBox, Link, Loading, Notice, PageHeader, TierBadge } from '../ui.tsx'

/** The chat this browser used last: a new conversation starts with it. */
const LAST_CHAT = 'chiro.chat'

function remembered(): string | null {
  try {
    return window.localStorage.getItem(LAST_CHAT)
  } catch {
    return null
  }
}

function remember(id: string) {
  try {
    window.localStorage.setItem(LAST_CHAT, id)
  } catch {
    // No storage (a private window): the first chat is offered each time.
  }
}

/** Sends a change; null when it went through, after telling [done] what the server said, else what went wrong. */
async function change(path: string, body: unknown, done: (message: string) => void): Promise<string | null> {
  try {
    const answer = await api.post<Done>(path, body)
    done(answer.message ?? 'Done.')
    return null
  } catch (e) {
    return message(e)
  }
}

/** The conversations with the models you set up as chats, and how long they are kept. */
export default function Chats() {
  const chat = useLoad(() => api.get<ChatView>('/api/chat'), [])
  const [notice, setNotice] = useState<string | null>(null)
  const [removing, setRemoving] = useState<ConversationRef | null>(null)
  const data = chat.data
  const chats = data?.chats ?? []
  const conversations = data?.conversations ?? []

  // A conversation that answers says so in the list: ask again while one does.
  const answering = conversations.some((c) => c.running)
  const reload = useRef(chat.reload)
  useEffect(() => {
    reload.current = chat.reload
  })
  useEffect(() => {
    if (!answering) return
    const timer = window.setInterval(() => reload.current(), 4000)
    return () => window.clearInterval(timer)
  }, [answering])

  function changed(text: string) {
    setNotice(text)
    chat.reload()
  }

  return (
    <>
      <PageHeader
        title="Chat"
        description="Ask a model about your archive. It searches and reads through the same gate as every client, within its limit."
        more={
          <p>
            The model gets the tools a client that connects gets: it searches, browses and reads up to its chat’s limit, a
            cloud model with personal data replaced. An Ask document waits for your approval, and a change it wants is a plan
            you apply. What it asked for is in its activity under <Link to="/clients">Clients</Link>.
          </p>
        }
      >
        {chats.length > 0 && (
          <button type="button" className="primary" onClick={() => navigate('/chat/new')}>
            <Icon name="plus" size={16} />
            New chat
          </button>
        )}
      </PageHeader>
      {notice && <Notice kind="ok">{notice}</Notice>}
      {chat.error && <ErrorBox error={chat.error} onRetry={chat.reload} />}
      {!data && !chat.error && <Loading />}
      {data && chats.length === 0 && (
        <Empty
          icon="chat"
          action={
            <button type="button" className="primary" onClick={() => navigate('/clients?add=chat')}>
              Add a chat
            </button>
          }
        >
          No chat is set up yet. A chat is a model at one of your AI providers; you set what it may see.
        </Empty>
      )}
      {chats
        .filter((c) => c.problem)
        .map((c) => (
          <Notice kind="warn" key={c.id}>
            <span>
              <strong>{c.name} cannot answer now.</strong> {c.problem} <WhereToFix chat={c} />
            </span>
          </Notice>
        ))}
      {data && chats.length > 0 && conversations.length === 0 && <Empty icon="chat">No conversations yet.</Empty>}
      {conversations.length > 0 && (
        <ul className="chat-list">
          {conversations.map((c) => (
            <li key={c.id} className="chat-row">
              <Link to={`/chat/${c.id}`} className="chat-row-main">
                <span className="chat-row-title">{c.title || 'New conversation'}</span>
                <span className="chat-row-meta">
                  {c.running && <span className="chat-answering">Answering… · </span>}
                  {c.clientName} · {relative(c.updated)}
                  {(c.inputTokens ?? 0) + (c.outputTokens ?? 0) > 0 && (
                    <>
                      {' '}
                      · {tokenCount(c.inputTokens ?? 0)} in, {tokenCount(c.outputTokens ?? 0)} out
                      {typeof c.cost === 'number' && <> · {estimate(c.cost)}</>}
                    </>
                  )}
                </span>
              </Link>
              <button
                type="button"
                className="ghost icon-only"
                aria-label={`Remove the conversation “${c.title || 'New conversation'}”`}
                title="Remove"
                onClick={() => setRemoving(c)}
              >
                <Icon name="trash" />
              </button>
            </li>
          ))}
        </ul>
      )}
      {data && (chats.length > 0 || conversations.length > 0) && <Keeping key={data.retentionDays} view={data} onChanged={changed} />}
      {removing && (
        <ConfirmDialog
          title="Remove this conversation?"
          confirm="Remove"
          danger
          onConfirm={() => change(`/api/chat/conversations/${removing.id}/remove`, {}, changed)}
          onClose={() => setRemoving(null)}
        >
          <p>
            “{removing.title || 'New conversation'}” and the document text it holds are removed from this server. This cannot be
            undone.
          </p>
        </ConfirmDialog>
      )}
    </>
  )
}

/** What a conversation holds, how long conversations are kept, and the way to remove them all. */
function Keeping({ view, onChanged }: { view: ChatView; onChanged: (message: string) => void }) {
  const [days, setDays] = useState(view.retentionDays)
  const [error, setError] = useState<string | null>(null)
  const [busy, run] = useFlight()
  const time = (d: number) => (d === 0 ? 'Until I remove them' : count(d, 'day'))
  const save = () => change('/api/chat/retention', { days }, onChanged)
  return (
    <section className="panel chat-keeping" aria-labelledby="chat-keeping-title">
      <h2 id="chat-keeping-title">What a conversation keeps</h2>
      <p className="muted">
        Your questions, the answers, and the document text chiro released to the model for them. Conversations lie on this
        server only, outside the vault: no client and no mirror gets them. They are kept {keptFor(view.retentionDays)}.
      </p>
      {view.editable && (
        <div className="chat-keep">
          <label>
            Keep conversations
            <select value={days} onChange={(e) => setDays(Number(e.target.value))}>
              {keepChoices(view.retentionDays).map((d) => (
                <option key={d} value={d}>
                  {time(d)}
                </option>
              ))}
            </select>
          </label>
          {days !== view.retentionDays &&
            (shortens(view.retentionDays, days) ? (
              // A shorter time removes at once what is older: that asks first.
              <ConfirmButton label="Save" title={`Keep conversations for ${count(days, 'day')} only?`} confirm="Save and remove older ones" onConfirm={save}>
                <p>
                  Conversations last written to more than {count(days, 'day')} ago are removed now, with the document text
                  they hold. This cannot be undone.
                </p>
              </ConfirmButton>
            ) : (
              <button
                type="button"
                disabled={busy}
                onClick={() =>
                  void run(async () => {
                    setError(await save())
                  })
                }
              >
                Save
              </button>
            ))}
        </div>
      )}
      {error && <ErrorBox error={error} />}
      {view.conversations.length > 0 && (
        <ActionBar
          start={
            <ConfirmButton
              label="Remove all conversations"
              title={`Remove ${view.conversations.length === 1 ? 'the conversation' : `all ${view.conversations.length} conversations`}?`}
              confirm="Remove all"
              onConfirm={() => change('/api/chat/conversations/remove-all', {}, onChanged)}
            >
              <p>
                Every conversation and the document text it holds is removed from this server; one that is answering stops.
                This cannot be undone.
              </p>
            </ConfirmButton>
          }
        />
      )}
    </section>
  )
}

/**
 * One conversation: what was asked and answered, the answer that comes in, and the field for the
 * next question. Without an [id] it is a new one, made with its first question.
 */
export function ChatThread({ id }: { id: string | null }) {
  const [state, dispatch] = useReducer(thread, id, opened)
  // The address names the conversation. One made here is already the one it names; any other starts the page afresh.
  useLayoutEffect(() => {
    dispatch({ type: 'open', id })
  }, [id])

  // The chats of this chiro: a new conversation picks one, and every page says how long it is kept.
  const overview = useLoad(() => api.get<ChatView>('/api/chat'), [])
  const chats = overview.data?.chats
  const [picked, setPicked] = useState<string | null>(null)

  const load = useCallback((conversation: string) => {
    api.get<ConversationView>(`/api/chat/conversations/${conversation}`).then(
      (loaded) => dispatch({ type: 'loaded', conversation: loaded }),
      (e: unknown) => dispatch({ type: 'failed', id: conversation, error: message(e), gone: e instanceof ApiError && e.status === 404 }),
    )
  }, [])

  // A conversation that is named and not read yet is asked for; one that could not be read, again on Try again.
  const shownId = state.id
  const wanted = shownId !== null && state.conversation === null && state.error === null
  useEffect(() => {
    if (shownId !== null && wanted) load(shownId)
  }, [shownId, wanted, load])

  // The running turn, read as it comes in. The browser connects again by itself and names the last
  // event it read; when it gives up, the page asks anew from the last one it took in.
  const flying = streaming(state)
  const seen = useRef(0)
  useEffect(() => {
    seen.current = state.live?.seen ?? 0
  })
  const [again, setAgain] = useState(0)
  useEffect(() => {
    if (!flying || shownId === null) return
    const source = new EventSource(`/api/chat/conversations/${shownId}/events?after=${seen.current}`)
    let timer: number | undefined
    source.onmessage = (m: MessageEvent<string>) => {
      let event: ChatEvent
      try {
        event = JSON.parse(m.data) as ChatEvent
      } catch {
        return
      }
      dispatch({ type: 'event', event })
      if (event.type === 'done') {
        source.close()
        // The conversation is saved by now: read it, with its tokens and whether it goes on.
        load(shownId)
      }
    }
    source.onerror = () => {
      if (source.readyState !== EventSource.CLOSED) return
      timer = window.setTimeout(() => {
        load(shownId)
        setAgain((n) => n + 1)
      }, 3000)
    }
    return () => {
      source.close()
      window.clearTimeout(timer)
    }
  }, [flying, shownId, again, load])

  // The page follows the answer down while you are at its end, and stays where you scrolled to otherwise.
  const items = shown(state)
  const atEnd = useRef(true)
  useEffect(() => {
    const onScroll = () => {
      atEnd.current = window.innerHeight + window.scrollY >= document.documentElement.scrollHeight - 120
    }
    window.addEventListener('scroll', onScroll, { passive: true })
    return () => window.removeEventListener('scroll', onScroll)
  }, [])
  const length = items.length
  const text = state.live?.text ?? ''
  const loaded = state.conversation !== null
  useLayoutEffect(() => {
    if (atEnd.current) window.scrollTo(0, document.documentElement.scrollHeight)
  }, [length, text, loaded, flying])

  const conversation = state.conversation
  if (!conversation && state.error) {
    return (
      <>
        <Crumbs />
        <ErrorBox error={state.error} onRetry={shownId ? () => dispatch({ type: 'retry' }) : undefined} />
      </>
    )
  }
  if (shownId !== null && !conversation) return <Loading />
  if (shownId === null && !chats) {
    return overview.error ? <ErrorBox error={overview.error} onRetry={overview.reload} /> : <Loading />
  }

  // A new conversation is with the chat picked here: the one this browser used last, else the first that can answer.
  const offered = chats ?? []
  const fresh =
    offered.find((c) => c.id === picked) ??
    offered.find((c) => c.id === remembered() && !c.problem) ??
    offered.find((c) => !c.problem) ??
    offered[0] ??
    null
  const chat = conversation ? (conversation.chat ?? null) : fresh

  if (!conversation && !fresh) {
    return (
      <>
        <Crumbs />
        <PageHeader title="New chat" />
        <Empty
          icon="chat"
          action={
            <button type="button" className="primary" onClick={() => navigate('/clients?add=chat')}>
              Add a chat
            </button>
          }
        >
          No chat is set up yet. A chat is a model at one of your AI providers; you set what it may see.
        </Empty>
      </>
    )
  }

  /** Sends [question], making the conversation first when it is new. Null when it is on its way, else what went wrong. */
  async function send(question: string): Promise<string | null> {
    try {
      let to = shownId
      if (to === null) {
        if (!fresh) return 'Pick a chat first.'
        const made = await api.post<ConversationView>('/api/chat/conversations', { client: fresh.id })
        remember(fresh.id)
        dispatch({ type: 'made', conversation: made })
        navigate(`/chat/${made.id}`, { replace: true })
        to = made.id
      }
      await api.post(`/api/chat/conversations/${to}/messages`, { text: question })
      atEnd.current = true
      dispatch({ type: 'sent', id: to, text: question })
      return null
    } catch (e) {
      return message(e)
    }
  }

  const busy = state.live !== null
  const closed = conversation ? (conversation.closed ?? null) : (fresh?.problem ?? null)
  const days = overview.data?.retentionDays
  return (
    <div className="chat-thread">
      <Crumbs />
      <PageHeader
        title={conversation?.title || firstWords(items) || 'New chat'}
        description={chat ? <ChatLine chat={chat} /> : conversation ? `${conversation.clientName}, which is not set up any more` : undefined}
      >
        {!conversation && offered.length > 1 && fresh && (
          <label className="chat-pick">
            <span className="visually-hidden">Chat with</span>
            <select value={fresh.id} onChange={(e) => setPicked(e.target.value)}>
              {offered.map((c) => (
                <option key={c.id} value={c.id}>
                  {c.name}
                </option>
              ))}
            </select>
          </label>
        )}
        {conversation && (
          <ConfirmButton
            label="Remove"
            className="ghost"
            title="Remove this conversation?"
            confirm="Remove"
            danger
            onConfirm={() => change(`/api/chat/conversations/${conversation.id}/remove`, {}, () => navigate('/chat'))}
          >
            <p>It and the document text it holds are removed from this server. This cannot be undone.</p>
          </ConfirmButton>
        )}
      </PageHeader>
      {!conversation && closed && (
        <Notice kind="warn">
          <span>
            <strong>{fresh?.name} cannot answer now.</strong> {closed} {fresh && <WhereToFix chat={fresh} />}
          </span>
        </Notice>
      )}
      {items.length === 0 && !busy && !closed && chat && (
        <p className="chat-hint muted">
          Ask about what is in your archive: where something is filed, what a letter says, what is due.{' '}
          {chat.trust === 'cloud'
            ? `What ${chat.name} reads leaves this server, with personal data replaced where the tier asks for it.`
            : `${chat.name} is trusted as local: it gets text in clear up to its limit.`}
        </p>
      )}
      <Items items={items} streamed={text} running={flying} />
      {state.error && conversation && <ErrorBox error={state.error} onRetry={() => load(conversation.id)} />}
      {conversation && conversation.calls > 0 && !busy && (
        <p className="chat-usage muted">
          {tokenCount(conversation.inputTokens)} tokens in, {tokenCount(conversation.outputTokens)} out, in{' '}
          {count(conversation.calls, 'model call')}
          {typeof conversation.cost === 'number' && (
            <span title="From the prices you entered for its provider. What the provider bills may differ.">
              {' '}
              · {estimate(conversation.cost)}
            </span>
          )}
        </p>
      )}
      {closed && conversation && (
        <Notice kind="warn">
          <span>{closed}</span>
          <ActionBar>
            {conversation.chat?.budget ? (
              // Next month, or with a higher budget, this conversation goes on: a new one would not help.
              <button type="button" onClick={() => navigate('/ai')}>
                AI providers
              </button>
            ) : (
              <button type="button" onClick={() => navigate('/chat/new')}>
                New chat
              </button>
            )}
          </ActionBar>
        </Notice>
      )}
      {!closed && (
        <Composer
          key={state.page}
          running={flying}
          busy={busy}
          onSend={send}
          onStop={() => (shownId ? change(`/api/chat/conversations/${shownId}/stop`, {}, () => undefined) : Promise.resolve(null))}
          note={
            days === undefined
              ? null
              : `This conversation holds the document text chiro releases to the model. It is kept ${keptFor(days).replace('their', 'its')}, on this server only.`
          }
        />
      )}
    </div>
  )
}

/** Where what keeps a chat from answering is put right: a used-up budget names the page itself. */
function WhereToFix({ chat }: { chat: ChatClientView }) {
  if (chat.budget) return <Link to="/ai">Open AI providers</Link>
  return (
    <>
      <Link to="/ai">AI providers</Link> says what is missing.
    </>
  )
}

/** The start of the first question, cut as the server cuts it: a conversation's title until the server gave it one. */
function firstWords(items: ChatItemView[]): string {
  const question = items.find((i) => i.kind === 'user')?.text?.trim().replace(/\s+/g, ' ') ?? ''
  return question.length > 80 ? `${question.slice(0, 79).trimEnd()}…` : question
}

function Crumbs() {
  return (
    <nav className="crumbs" aria-label="Where this is">
      <Link to="/chat">Chat</Link>
      <Icon name="chevronRight" size={14} />
    </nav>
  )
}

/** A chat in a line: its name, its model and where that runs, and what it sees. */
function ChatLine({ chat }: { chat: ChatClientView }) {
  return (
    <span className="chat-line">
      <Icon name={chat.trust === 'local' ? 'computer' : 'cloud'} size={15} /> {chat.name} · {chat.model}
      {chat.providerName && <> at {chat.providerName}</>} · {chat.trust === 'local' ? 'local' : 'cloud'} · sees up to{' '}
      <TierBadge tier={chat.limit} title={`It sees documents up to ${tierName(chat.limit)}; Clients changes that.`} />
    </span>
  )
}

/** The conversation: each question, what the model did for it, its answer, and the documents the answer rests on. */
function Items({ items, streamed, running }: { items: ChatItemView[]; streamed: string; running: boolean }) {
  const all = turns(items)
  return (
    <ol className="chat-turns">
      {all.map((turn, i) => {
        const last = i === all.length - 1
        return <TurnView key={i} turn={turn} streamed={last ? streamed : ''} running={last && running} />
      })}
    </ol>
  )
}

function TurnView({ turn, streamed, running }: { turn: Turn; streamed: string; running: boolean }) {
  const read = sources(turn.parts)
  // What is left after the question, in the order it happened; tool calls in a row stand as one list.
  const blocks: ReactNode[] = []
  let tools: ChatItemView[] = []
  const flush = () => {
    if (tools.length === 0) return
    const row = tools
    blocks.push(
      <ul className="chat-tools" key={`tools-${blocks.length}`}>
        {row.map((item, j) => (
          <ToolRow key={item.call ?? j} item={item} />
        ))}
      </ul>,
    )
    tools = []
  }
  for (const item of turn.parts) {
    if (item.kind === 'tool') {
      tools.push(item)
      continue
    }
    flush()
    if (item.kind === 'answer') {
      blocks.push(
        <div className="chat-answer" key={blocks.length}>
          <Markdown source={item.text ?? ''} />
        </div>,
      )
    } else {
      blocks.push(
        <p className={`chat-note ${item.note === 'failed' ? 'bad' : ''}`} key={blocks.length}>
          <Icon name={item.note === 'failed' ? 'alert' : 'info'} size={15} /> {item.text}
        </p>,
      )
    }
  }
  flush()
  const waiting = running && !streamed && !turn.parts.some((p) => p.kind === 'tool' && p.decision === 'running')
  return (
    <li className="chat-turn">
      {turn.question && <p className="chat-question">{turn.question.text}</p>}
      {blocks}
      {streamed && (
        <div className="chat-answer streaming">
          <Markdown source={streamed} />
        </div>
      )}
      {waiting && (
        <p className="chat-waiting muted" role="status">
          Thinking…
        </p>
      )}
      {!running && read.length > 0 && (
        <div className="chat-sources">
          <h2>Sources</h2>
          <ul>
            {read.map((s) => (
              <li key={s.doc}>
                <Icon name="fileText" size={15} />
                <Link to={`/documents/${s.doc}`}>{s.title ?? 'A document no longer in the vault'}</Link>
                {s.redacted && (
                  <span className="flag" title="The model got its text with personal data replaced.">
                    redacted
                  </span>
                )}
              </li>
            ))}
          </ul>
        </div>
      )}
    </li>
  )
}

/** The model's own words, in quotes and cut at 80 characters: data, shown as text. */
function Quoted({ text }: { text: string }) {
  const short = text.length > 80 ? `${text.slice(0, 80)}…` : text
  return <q title={text.length > 80 ? text : undefined}>{short}</q>
}

function DocName({ item }: { item: ChatItemView }) {
  if (!item.doc) return <>a document</>
  return <Link to={`/documents/${item.doc}`}>{item.docTitle ?? 'a document no longer in the vault'}</Link>
}

/** A tool call in a line: what the model asked chiro for and what chiro decided. */
function ToolRow({ item }: { item: ChatItemView }) {
  const said = toolWords(item)
  return (
    <li className={`chat-tool ${said.tone ?? ''}`}>
      <Icon name={said.icon} size={15} />
      <span>{said.words}</span>
    </li>
  )
}

type ToolWords = { icon: IconName; words: ReactNode; tone?: 'wait' | 'bad' | 'running' }

function toolWords(item: ChatItemView): ToolWords {
  const args = item.args ?? {}
  const arg = (key: string) => (typeof args[key] === 'string' && args[key] ? (args[key] as string) : null)
  const running = item.decision === 'running'
  const failed = item.decision === 'failed' || item.decision === 'refused'
  const results = item.results !== undefined && item.results !== null ? `, ${count(item.results, 'result')}` : ''
  const tone = running ? 'running' : undefined
  switch (item.tool) {
    case 'search': {
      const query = arg('query')
      const folder = arg('folder')
      const what = (
        <>
          {query ? <> for <Quoted text={query} /></> : null}
          {folder && <> in <Quoted text={folder} /></>}
        </>
      )
      if (failed) return { icon: 'search', words: <>Searched{what}: that did not work</>, tone: 'bad' }
      return { icon: 'search', words: running ? <>Searching{what}…</> : <>Searched{what}{results}</>, tone }
    }
    case 'browse': {
      const folder = arg('folder')
      const where = folder ? <Quoted text={folder} /> : 'the top level'
      if (failed) return { icon: 'folder', words: <>Browsed {where}: that did not work</>, tone: 'bad' }
      return { icon: 'folder', words: running ? <>Browsing {where}…</> : <>Browsed {where}{results}</>, tone }
    }
    case 'recent':
      return { icon: 'history', words: running ? 'Listing recent documents…' : `Listed recent documents${results}`, tone }
    case 'vault_info':
      return { icon: 'info', words: running ? 'Looking at what it may see…' : 'Looked at what it may see', tone }
    case 'get_metadata':
      if (running) return { icon: 'file', words: 'Looking up a document…', tone }
      if (item.decision === 'hidden') return { icon: 'file', words: 'Asked about a document it may not see', tone: 'bad' }
      if (failed) return { icon: 'file', words: 'Asked about a document chiro does not have', tone: 'bad' }
      return { icon: 'file', words: <>Looked up <DocName item={item} /></> }
    case 'get_document':
    case 'reveal': {
      const clear = item.tool === 'reveal'
      const icon: IconName = clear ? 'eye' : 'fileText'
      const read = clear ? <>see values in clear in <DocName item={item} /></> : <>read <DocName item={item} /></>
      switch (item.decision) {
        case 'running':
          return { icon, words: clear ? 'Asking for values in clear…' : 'Reading a document…', tone }
        case 'released':
          return { icon, words: <>Read <DocName item={item} /></> }
        case 'redacted':
          return { icon, words: <>Read <DocName item={item} />, with personal data replaced</> }
        case 'approved':
          return { icon, words: <>Read <DocName item={item} />, which you approved</> }
        case 'revealed':
          return { icon, words: <>Saw values in clear in <DocName item={item} />, which you approved</> }
        case 'approval_required':
          return {
            icon: 'approvals',
            words: (
              <>
                Asked to {read}. It waits for your approval: <Link to="/requests">Approvals</Link>
              </>
            ),
            tone: 'wait',
          }
        case 'denied':
          return { icon, words: <>Asked to {read}. You denied it</>, tone: 'bad' }
        case 'hidden':
          return { icon, words: 'Asked for a document it may not see', tone: 'bad' }
        default:
          return { icon, words: <>Asked to {read}: that did not work</>, tone: 'bad' }
      }
    }
    case 'plan_changes':
      if (running) return { icon: 'plans', words: 'Proposing changes…', tone }
      if (item.decision === 'proposed') {
        return {
          icon: 'plans',
          words: (
            <>
              Proposed changes. Nothing changes until you apply them: <Link to="/plans">Plans</Link>
            </>
          ),
          tone: 'wait',
        }
      }
      return { icon: 'plans', words: 'Wanted to propose changes; chiro did not take them', tone: 'bad' }
    case 'get_plan':
      return { icon: 'plans', words: running ? 'Checking on a plan it proposed…' : 'Checked on a plan it proposed', tone }
    default:
      return { icon: 'plug', words: <code>{item.tool ?? 'tool'}</code>, tone: failed ? 'bad' : tone }
  }
}

/**
 * The field for the next question. Send is the way forward and stands at the right; while an
 * answer comes in, Stop stands there instead.
 */
function Composer({
  running,
  busy,
  onSend,
  onStop,
  note,
}: {
  /** An answer is coming in: it can be stopped. */
  running: boolean
  /** No question can be sent now: one is on its way or just ended. */
  busy: boolean
  onSend: (text: string) => Promise<string | null>
  onStop: () => Promise<string | null>
  note: string | null
}) {
  const [text, setText] = useState('')
  const [error, setError] = useState<string | null>(null)
  const [sending, run] = useFlight()
  const field = useRef<HTMLTextAreaElement>(null)
  // On a phone the keyboard's Enter makes a new line; with a keyboard it sends, Shift+Enter makes the line.
  const touch = useMedia('(pointer: coarse)')

  // The field grows with what is written, up to a few lines.
  useLayoutEffect(() => {
    const el = field.current
    if (!el) return
    el.style.height = 'auto'
    el.style.height = `${Math.min(el.scrollHeight, 200)}px`
  }, [text])

  function submit() {
    const question = text.trim()
    if (!question || busy || sending) return
    setError(null)
    void run(async () => {
      const problem = await onSend(question)
      if (problem) setError(problem)
      else setText('')
    })
  }

  return (
    <form
      className="chat-composer"
      onSubmit={(e) => {
        e.preventDefault()
        submit()
      }}
    >
      {error && <ErrorBox error={error} />}
      <div className="chat-composer-row">
        <textarea
          ref={field}
          value={text}
          rows={1}
          maxLength={20000}
          placeholder="Ask about your archive"
          aria-label="Your question"
          autoFocus={!touch}
          onChange={(e) => setText(e.target.value)}
          onKeyDown={(e) => {
            if (e.key === 'Enter' && !e.shiftKey && !touch && !e.nativeEvent.isComposing) {
              e.preventDefault()
              submit()
            }
          }}
        />
        {running ? (
          <button
            type="button"
            onClick={() =>
              void run(async () => {
                setError(await onStop())
              })
            }
            disabled={sending}
          >
            Stop
          </button>
        ) : (
          <button type="submit" className="primary" disabled={busy || sending || !text.trim()}>
            Send
          </button>
        )}
      </div>
      {note && <p className="chat-composer-note">{note}</p>}
    </form>
  )
}
