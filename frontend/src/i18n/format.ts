// Events take place in Norway, so times are always shown in Oslo time and prices in kroner,
// whatever the visitor's own time zone is. Only the language of the formatting changes.
export const TIME_ZONE = 'Europe/Oslo'
export const CURRENCY = 'NOK'

export function createFormatters(locale: string) {
  const money = new Intl.NumberFormat(locale, {
    style: 'currency',
    currency: CURRENCY,
    currencyDisplay: 'narrowSymbol',
    maximumFractionDigits: 0,
  })
  const number = new Intl.NumberFormat(locale)

  const part = (date: Date, options: Intl.DateTimeFormatOptions) =>
    new Intl.DateTimeFormat(locale, { timeZone: TIME_ZONE, ...options }).format(date)
  const time = (date: Date) => part(date, { hour: '2-digit', minute: '2-digit', hour12: false })

  return {
    money: (amount: number) => money.format(amount),
    number: (value: number) => number.format(value),

    /** Pieces for the big date blocks. Norwegian writes "13." for a day on its own; the block drops the dot. */
    dateParts(iso: string) {
      const date = new Date(iso)
      return {
        day: part(date, { day: 'numeric' }).replace(/\.$/, ''),
        month: part(date, { month: 'short' }).replace(/\.$/, ''),
        weekday: part(date, { weekday: 'short' }).replace(/\.$/, ''),
        time: time(date),
      }
    },

    /** "Friday, 13 November 2026, 21:00" / "fredag 13. november 2026, 21:00" */
    longDate(iso: string) {
      const date = new Date(iso)
      return `${part(date, { weekday: 'long', day: 'numeric', month: 'long', year: 'numeric' })}, ${time(date)}`
    },

    /** "13 Nov, 21:00" / "13. nov., 21:00" */
    shortDate(iso: string) {
      const date = new Date(iso)
      return `${part(date, { day: 'numeric', month: 'short' })}, ${time(date)}`
    },

    /** Formats a calendar day such as "2026-11-13" (no time, no zone shift). */
    day(isoDate: string, options: Intl.DateTimeFormatOptions) {
      return new Intl.DateTimeFormat(locale, { timeZone: 'UTC', ...options }).format(new Date(`${isoDate}T00:00:00Z`))
    },
  }
}

export type Formatters = ReturnType<typeof createFormatters>

const osloParts = new Intl.DateTimeFormat('en-US', {
  timeZone: TIME_ZONE,
  hourCycle: 'h23',
  year: 'numeric',
  month: 'numeric',
  day: 'numeric',
  hour: 'numeric',
  minute: 'numeric',
  second: 'numeric',
})

/** Oslo's offset from UTC in minutes at the given instant (60 in winter, 120 in summer). */
function osloOffsetMinutes(ms: number): number {
  const p: Record<string, number> = {}
  for (const { type, value } of osloParts.formatToParts(new Date(ms))) p[type] = Number(value)
  const wallAsUtc = Date.UTC(p.year, p.month - 1, p.day, p.hour, p.minute, p.second)
  return Math.round((wallAsUtc - Math.floor(ms / 1000) * 1000) / 60000)
}

/**
 * Turns the value of a `datetime-local` input ("2026-11-13T19:00"), which has no zone, into the
 * UTC instant (ISO string) at which that wall-clock time occurs in Oslo, whatever the browser's
 * own time zone is. The offset is looked up for that exact date, so daylight saving is right.
 *
 * Two wall-clock hours are special:
 *  - Overlap (last Sunday of October, 02:00-03:00 happens twice): the EARLIER instant is used
 *    (the summer-time one, offset +02:00).
 *  - Gap (last Sunday of March, 02:00-03:00 does not exist): returns { error: 'gap' } so the form can ask for
 *    another time instead of silently moving the show.
 * Returns `{ error: 'invalid' }` when the text is not a real date and time.
 */
export function osloLocalToInstant(local: string): { instant: string } | { error: 'invalid' | 'gap' } {
  const match = /^(\d{4})-(\d{2})-(\d{2})T(\d{2}):(\d{2})(?::(\d{2}))?$/.exec(local)
  if (!match) return { error: 'invalid' }
  const [year, month, day, hour, minute, second] = match.slice(1).map((v) => Number(v ?? 0))
  const wall = Date.UTC(year, month - 1, day, hour, minute, second)
  // Reject values Date.UTC would silently roll over (2026-02-31, 19:00:60) or remap (years 0-99 become 19xx).
  const check = new Date(wall)
  if (
    check.getUTCFullYear() !== year ||
    check.getUTCMonth() !== month - 1 ||
    check.getUTCDate() !== day ||
    check.getUTCHours() !== hour ||
    check.getUTCMinutes() !== minute ||
    check.getUTCSeconds() !== second
  ) {
    return { error: 'invalid' }
  }

  // The offset can only change once in a day, so the offsets a day before and after cover both
  // sides of a transition. An offset is valid when it is the one actually in force at the result.
  const DAY = 24 * 60 * 60 * 1000
  const offsets = new Set([osloOffsetMinutes(wall - DAY), osloOffsetMinutes(wall + DAY)])
  const instants = [...offsets]
    .map((offset) => ({ offset, ms: wall - offset * 60000 }))
    .filter(({ offset, ms }) => osloOffsetMinutes(ms) === offset)
    .map(({ ms }) => ms)
  if (instants.length === 0) return { error: 'gap' }
  return { instant: new Date(Math.min(...instants)).toISOString() }
}
