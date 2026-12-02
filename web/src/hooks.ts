import { useEffect, useRef, useState, useSyncExternalStore } from 'react'
import { message } from './api.ts'
import { Flight } from './flight.ts'

/**
 * Loads [fn] when [deps] change; `reload` runs it again. Keeps the last answer while the next one
 * loads, and drops answers that come in after their deps changed.
 */
export function useLoad<T>(fn: () => Promise<T>, deps: unknown[]) {
  const key = JSON.stringify(deps)
  const [tick, setTick] = useState(0)
  const [state, setState] = useState<{ at?: string; data?: T; error?: string }>({})
  const latest = useRef(fn)
  useEffect(() => {
    latest.current = fn
  })
  const at = `${tick}:${key}`
  useEffect(() => {
    let live = true
    latest.current().then(
      (data) => {
        if (live) setState({ at, data })
      },
      (error: unknown) => {
        if (live) setState((s) => ({ at, data: s.data, error: message(error) }))
      },
    )
    return () => {
      live = false
    }
  }, [at])
  return {
    data: state.data,
    error: state.at === at ? state.error : undefined,
    loading: state.at !== at,
    reload: () => setTick((t) => t + 1),
  }
}

/** Whether the media query [query] matches now, e.g. a phone's width. */
export function useMedia(query: string): boolean {
  return useSyncExternalStore(
    (changed) => {
      const list = window.matchMedia(query)
      list.addEventListener('change', changed)
      return () => list.removeEventListener('change', changed)
    },
    () => window.matchMedia(query).matches,
  )
}

/**
 * A small choice this browser remembers, such as the Vault's view. It lives in this browser only
 * and works without storage too (a private window): then it is the [initial] value each time.
 */
export function useRemembered<T extends string>(key: string, initial: T, allowed: readonly T[]): [T, (value: T) => void] {
  const [value, setValue] = useState<T>(() => {
    try {
      const stored = window.localStorage.getItem(key)
      return allowed.includes(stored as T) ? (stored as T) : initial
    } catch {
      return initial
    }
  })
  const remember = (next: T) => {
    setValue(next)
    try {
      window.localStorage.setItem(key, next)
    } catch {
      // No storage: the choice holds until the page reloads.
    }
  }
  return [value, remember]
}

/**
 * One request at a time for a form or a button (the [Flight] of a page): [busy] while it is on its
 * way, to disable the buttons that send it, and [run], which drops a second press instead of
 * sending twice.
 */
export function useFlight(): [boolean, (fn: () => Promise<void>) => Promise<boolean>] {
  const [busy, setBusy] = useState(false)
  const [flight] = useState(() => new Flight(setBusy))
  return [busy, (fn) => flight.run(fn)]
}
