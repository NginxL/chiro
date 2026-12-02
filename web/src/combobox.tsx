import { useId, useRef, useState, type KeyboardEvent, type ReactNode, type RefObject } from 'react'
import { Icon } from './icons.tsx'
import { matchTerms } from './match.ts'
import type { Term } from './types.ts'

export type ComboOption = {
  key: string
  /** What the option shows. */
  label: ReactNode
  /** Its heading, shown above the first option of a run with the same one. */
  section?: string
}

/**
 * A text field with a list of options under it (the ARIA combobox pattern): the arrows move
 * through the list, Enter takes an option, Escape closes it. The caller filters the options for
 * the text; the field stays free text.
 */
export function Combobox({
  id,
  value,
  onChange,
  options,
  onPick,
  onKeyDown,
  onBlur,
  inputRef,
  placeholder,
  required,
  label,
  autoFocus,
  empty,
}: {
  id?: string
  value: string
  onChange: (text: string) => void
  options: ComboOption[]
  onPick: (option: ComboOption) => void
  /** Called for keys the list does not take; it may prevent the default. */
  onKeyDown?: (event: KeyboardEvent<HTMLInputElement>) => void
  onBlur?: () => void
  inputRef?: RefObject<HTMLInputElement | null>
  placeholder?: string
  required?: boolean
  /** The field's accessible name when no `<label for>` names it. */
  label?: string
  autoFocus?: boolean
  /** Shown in the open list when no option fits. */
  empty?: ReactNode
}) {
  const listId = useId()
  const [open, setOpen] = useState(false)
  const [active, setActive] = useState(-1)
  const showing = open && (options.length > 0 || empty !== undefined)
  const current = active >= 0 && active < options.length ? active : -1

  function pick(option: ComboOption) {
    onPick(option)
    setActive(-1)
    setOpen(false)
  }

  function keyDown(event: KeyboardEvent<HTMLInputElement>) {
    if (event.key === 'ArrowDown' || event.key === 'ArrowUp') {
      event.preventDefault()
      if (!open) {
        setOpen(true)
        setActive(event.key === 'ArrowDown' ? 0 : options.length - 1)
        return
      }
      const step = event.key === 'ArrowDown' ? 1 : -1
      setActive((a) => (options.length === 0 ? -1 : (a + step + options.length) % options.length))
      return
    }
    if (event.key === 'Enter' && showing && current >= 0) {
      event.preventDefault()
      pick(options[current])
      return
    }
    if (event.key === 'Escape' && showing) {
      event.preventDefault()
      event.stopPropagation()
      setOpen(false)
      return
    }
    onKeyDown?.(event)
  }

  // A heading above the first option of each run of one section.
  const headings = options.map((o, i) => (o.section && o.section !== options[i - 1]?.section ? o.section : null))
  return (
    <div className="combobox">
      <input
        ref={inputRef}
        id={id}
        role="combobox"
        aria-label={label}
        aria-autocomplete="list"
        aria-expanded={showing}
        aria-controls={listId}
        aria-activedescendant={current >= 0 ? `${listId}-${current}` : undefined}
        autoComplete="off"
        autoFocus={autoFocus}
        value={value}
        placeholder={placeholder}
        required={required}
        onChange={(e) => {
          onChange(e.target.value)
          setOpen(true)
          setActive(-1)
        }}
        onFocus={() => setOpen(true)}
        onClick={() => setOpen(true)}
        onBlur={() => {
          setOpen(false)
          setActive(-1)
          onBlur?.()
        }}
        onKeyDown={keyDown}
      />
      {/* The list keeps the focus in the field: a press on it would blur the field first. */}
      <ul id={listId} role="listbox" className="combobox-list" hidden={!showing} onMouseDown={(e) => e.preventDefault()}>
        {options.map((o, i) => {
          const heading = headings[i]
          return [
            heading && (
              <li key={`h-${heading}`} role="presentation" className="combobox-section">
                {heading}
              </li>
            ),
            <li
              key={o.key}
              id={`${listId}-${i}`}
              role="option"
              aria-selected={i === current}
              className={i === current ? 'active' : ''}
              onMouseEnter={() => setActive(i)}
              onClick={() => pick(o)}
            >
              {o.label}
            </li>,
          ]
        })}
        {options.length === 0 && empty !== undefined && (
          <li role="presentation" className="combobox-empty">
            {empty}
          </li>
        )}
      </ul>
    </div>
  )
}

/** One value with the vault's own as suggestions, most used first (correspondent, type). */
export function SuggestInput({
  id,
  value,
  onChange,
  terms,
  placeholder,
  hint,
}: {
  id: string
  value: string
  onChange: (text: string) => void
  terms: Term[]
  placeholder?: string
  /** A line under an option, e.g. a correspondent's usual folder. */
  hint?: (term: Term) => ReactNode
}) {
  const fits = matchTerms(terms, value)
  // The value itself, alone in the list, needs no list.
  const options = fits.length === 1 && fits[0].value === value ? [] : fits
  return (
    <Combobox
      id={id}
      value={value}
      onChange={onChange}
      placeholder={placeholder}
      options={options.map((t) => ({
        key: t.value,
        label: (
          <span className="term">
            <span className="term-main">
              <span className="term-value">{t.value}</span>
              {hint?.(t)}
            </span>
            <span className="term-count">{t.count}</span>
          </span>
        ),
      }))}
      onPick={(o) => onChange(o.key)}
    />
  )
}

/**
 * Tags as chips. Typing suggests the vault's tags; Enter, a comma or leaving the field adds what
 * was typed, Backspace in the empty field takes the last chip back.
 */
export function TagInput({
  id,
  tags,
  onChange,
  terms,
  placeholder,
}: {
  id: string
  tags: string[]
  onChange: (tags: string[]) => void
  terms: Term[]
  placeholder?: string
}) {
  const [text, setText] = useState('')
  const input = useRef<HTMLInputElement>(null)
  const typed = text.trim()

  function add(values: string[]) {
    const next = [...tags]
    for (const v of values.map((x) => x.trim()).filter(Boolean)) if (!next.includes(v)) next.push(v)
    if (next.length !== tags.length) onChange(next)
    setText('')
  }

  const fits = matchTerms(terms, typed, 8, tags)
  const options: ComboOption[] = fits.map((t) => ({
    key: t.value,
    label: (
      <span className="term">
        <Icon name="tag" size={13} />
        <span className="term-value">{t.value}</span>
        <span className="term-count">{t.count}</span>
      </span>
    ),
  }))
  if (typed && !fits.some((t) => t.value === typed) && !tags.includes(typed)) {
    options.push({
      key: `new:${typed}`,
      label: (
        <span className="term">
          <Icon name="plus" size={13} />
          <span className="term-value">Add “{typed}”</span>
          <span className="term-count">new</span>
        </span>
      ),
    })
  }

  return (
    // A press on the box's empty part types into it.
    // oxlint-disable-next-line jsx-a11y/click-events-have-key-events, jsx-a11y/no-static-element-interactions
    <div className="tag-input" onClick={() => input.current?.focus()}>
      {tags.map((tag) => (
        <span key={tag} className="tag-chip">
          {tag}
          <button
            type="button"
            className="tag-remove"
            aria-label={`Remove the tag ${tag}`}
            onClick={(e) => {
              e.stopPropagation()
              onChange(tags.filter((t) => t !== tag))
            }}
          >
            <Icon name="close" size={12} />
          </button>
        </span>
      ))}
      <Combobox
        id={id}
        inputRef={input}
        value={text}
        placeholder={tags.length === 0 ? placeholder : undefined}
        options={options}
        onChange={(v) => {
          // A comma ends a tag; pasted "a, b" adds both.
          if (v.includes(',')) {
            const parts = v.split(',')
            add(parts.slice(0, -1))
            setText(parts[parts.length - 1].trimStart())
          } else setText(v)
        }}
        onPick={(o) => add([o.key.startsWith('new:') ? o.key.slice(4) : o.key])}
        onKeyDown={(e) => {
          if (e.key === 'Enter' && typed) {
            e.preventDefault()
            add([typed])
          } else if (e.key === 'Backspace' && text === '' && tags.length > 0) {
            onChange(tags.slice(0, -1))
          }
        }}
        onBlur={() => typed && add([typed])}
      />
    </div>
  )
}
