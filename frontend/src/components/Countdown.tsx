import { useEffect, useState } from 'react'

function remainingAt(until: string | undefined, serverTime: string | undefined, elapsedMs: number) {
  if (!until) return 0
  const server = serverTime ? new Date(serverTime).getTime() : NaN
  // Without a usable serverTime, fall back to the device clock.
  const nowOnServer = Number.isNaN(server) ? Date.now() : server + elapsedMs
  return Math.max(0, new Date(until).getTime() - nowOnServer)
}

/**
 * Live mm:ss countdown to `until`, measured on the server's clock: it starts from `serverTime` (from the
 * response that carried `until`) and adds the time elapsed on this device since that response arrived, so a
 * wrong device clock cannot make a hold look expired or still valid. The error is at most one network
 * round trip, and the server re-checks expiry on every pay anyway.
 * `expired` only means the timer reached zero; the booking's real status comes from the server.
 */
export function useCountdown(until: string | undefined, serverTime?: string) {
  const [remainingMs, setRemainingMs] = useState(() => remainingAt(until, serverTime, 0))

  useEffect(() => {
    if (!until) return
    const arrived = Date.now()
    const tick = () => setRemainingMs(remainingAt(until, serverTime, Date.now() - arrived))
    const first = window.setTimeout(tick, 0)
    const timer = window.setInterval(tick, 1000)
    return () => {
      window.clearTimeout(first)
      window.clearInterval(timer)
    }
  }, [until, serverTime])

  const minutes = Math.floor(remainingMs / 60_000)
  const seconds = Math.floor((remainingMs % 60_000) / 1000)
  return {
    remainingMs,
    expired: Boolean(until) && remainingMs === 0,
    text: `${String(minutes).padStart(2, '0')}:${String(seconds).padStart(2, '0')}`,
  }
}
