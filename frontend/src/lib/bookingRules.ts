import { useEffect, useState } from 'react'
import { api } from '../api/endpoints'
import type { BookingRules } from '../api/types'

/** Used while the rules load (or if they cannot be loaded). The server enforces the real limits anyway. */
export const DEFAULT_BOOKING_RULES: BookingRules = {
  maxSeatsPerBooking: 6,
  maxSeatsPerUserPerEvent: 6,
  holdDurationSeconds: 10 * 60,
  cancellationCutoffSeconds: 24 * 60 * 60,
}

// Fetched once per page load and shared by everything that needs them.
let loaded: BookingRules | undefined
let pending: Promise<BookingRules> | undefined

/** The rules if they have arrived, otherwise the defaults. */
export function currentBookingRules(): BookingRules {
  return loaded ?? DEFAULT_BOOKING_RULES
}

export function loadBookingRules(): Promise<BookingRules> {
  if (loaded) return Promise.resolve(loaded)
  pending ??= api.events
    .bookingRules()
    .then((rules) => (loaded = rules))
    .catch(() => {
      pending = undefined // try again the next time something asks
      return DEFAULT_BOOKING_RULES
    })
  return pending
}

export function useBookingRules(): BookingRules {
  const [rules, setRules] = useState(currentBookingRules)
  useEffect(() => {
    let active = true
    void loadBookingRules().then((r) => {
      if (active) setRules(r)
    })
    return () => {
      active = false
    }
  }, [])
  return rules
}
