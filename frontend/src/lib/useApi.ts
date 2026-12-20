import { useCallback, useEffect, useRef, useState } from 'react'
import { ApiError } from '../api/client'

interface State<T> {
  data: T | undefined
  error: ApiError | undefined
  loading: boolean
}

/**
 * Loads data on mount and again whenever `key` changes (e.g. `event:42`).
 * `reload()` fetches again in the background, keeping the current data on screen (used for polling).
 */
export function useApi<T>(key: string, load: () => Promise<T>) {
  const loadRef = useRef(load)
  useEffect(() => {
    loadRef.current = load
  })

  const [state, setState] = useState<State<T>>({ data: undefined, error: undefined, loading: true })
  const [version, setVersion] = useState(0)

  useEffect(() => {
    let active = true
    loadRef.current()
      .then((data) => {
        if (active) setState({ data, error: undefined, loading: false })
      })
      .catch((error: unknown) => {
        if (!active) return
        const apiError = error instanceof ApiError ? error : new ApiError(0, 'Something went wrong.')
        setState((previous) => ({ ...previous, error: apiError, loading: false }))
      })
    return () => {
      active = false
    }
  }, [key, version])

  const reload = useCallback(() => setVersion((v) => v + 1), [])
  // Like React's setState: pass a value, or a function of the latest data so overlapping updates compose.
  const setData = useCallback(
    (next: T | ((previous: T | undefined) => T | undefined)) =>
      setState((previous) => ({
        data: typeof next === 'function' ? (next as (previous: T | undefined) => T | undefined)(previous.data) : next,
        error: undefined,
        loading: false,
      })),
    [],
  )

  return { ...state, reload, setData }
}

/** Current time, refreshed every `ms`; `elapsed` is the time since the component first rendered. */
export function useTicker(ms: number) {
  const [start] = useState(Date.now)
  const [now, setNow] = useState(start)
  useEffect(() => {
    const timer = window.setInterval(() => setNow(Date.now()), ms)
    return () => window.clearInterval(timer)
  }, [ms])
  return { now, elapsed: now - start }
}

/** The time the component first rendered; stable across re-renders. */
export function useNow() {
  const [now] = useState(Date.now)
  return now
}
