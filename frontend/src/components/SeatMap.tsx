import { useEffect, useMemo, useRef, useState, type CSSProperties, type KeyboardEvent } from 'react'
import type { Seat, SeatTier } from '../api/types'
import { useI18n } from '../i18n/I18nContext'

interface SeatMapProps {
  seats: Seat[]
  prices: Record<SeatTier, number>
  selected: Set<number>
  onToggle: (seat: Seat) => void
  disabled?: boolean
}

/** The house plan: stage at the top, rows A, B, C... facing it, an aisle down the middle. */
export function SeatMap({ seats, prices, selected, onToggle, disabled }: SeatMapProps) {
  const { t, f } = useI18n()
  const rows = useMemo(() => {
    const byRow = new Map<string, Seat[]>()
    seats.forEach((seat) => byRow.set(seat.row, [...(byRow.get(seat.row) ?? []), seat]))
    return [...byRow.entries()].map(([row, rowSeats]) => ({
      row,
      seats: rowSeats.sort((a, b) => a.number - b.number),
    }))
  }, [seats])

  // Seats shrink with the container down to a tappable minimum; below that the map scrolls
  // sideways inside this box (never the page). Start centred on the stage.
  const scroller = useRef<HTMLDivElement>(null)
  const hasSeats = seats.length > 0
  useEffect(() => {
    const el = scroller.current
    if (el && hasSeats) el.scrollLeft = (el.scrollWidth - el.clientWidth) / 2
  }, [hasSeats])

  const perRow = rows.reduce((max, row) => Math.max(max, row.seats.length), 0)
  const aisleAfter = Math.ceil(perRow / 2)

  // Roving tabindex: the whole map is ONE Tab stop (the last pickable seat that had focus, else the
  // first selected seat, else the first available one). Arrow keys move to any seat, taken ones
  // too so their status can be read; a pickable seat that gets focus becomes the Tab stop.
  const [focusId, setFocusId] = useState<number | null>(null)
  const flat = rows.flatMap((row) => row.seats)
  const pickable = (seat: Seat) => seat.status === 'AVAILABLE' || selected.has(seat.id)
  const rovingId = (
    flat.find((seat) => seat.id === focusId && pickable(seat)) ??
    flat.find((seat) => selected.has(seat.id)) ??
    flat.find((seat) => seat.status === 'AVAILABLE') ??
    flat[0] // sold out: still one Tab stop (aria-disabled, so focusing it is safe)
  )?.id
  function onKeyDown(event: KeyboardEvent<HTMLDivElement>) {
    const target = event.target as HTMLElement
    const row = Number(target.dataset.row)
    const col = Number(target.dataset.col)
    if (target.dataset.row === undefined || target.dataset.col === undefined) return
    const delta: Record<string, [number, number]> = {
      ArrowLeft: [0, -1],
      ArrowRight: [0, 1],
      ArrowUp: [-1, 0],
      ArrowDown: [1, 0],
    }
    const move = delta[event.key]
    if (!move) return
    const next = event.currentTarget.querySelector<HTMLElement>(
      `[data-row="${row + move[0]}"][data-col="${col + move[1]}"]`,
    )
    if (next) {
      event.preventDefault()
      next.focus()
    }
  }

  return (
    <div ref={scroller} className="seat-scroll overflow-x-auto pb-2">
      <div className="seat-grid mx-auto w-max px-2" style={{ '--cols': perRow } as CSSProperties}>
        <div className="mx-auto mb-8 w-[85%]" aria-hidden>
          <svg viewBox="0 0 400 46" className="w-full">
            <path d="M8 6 Q200 58 392 6 L392 0 L8 0 Z" fill="var(--color-ink)" />
          </svg>
          <p className="-mt-1 text-center font-display text-lg font-semibold tracking-[0.12em] text-ink-soft">{t.seatMap.stage}</p>
        </div>

        <div role="group" aria-label={t.seatMap.label} className="space-y-1.5" onKeyDown={onKeyDown}>
          {rows.map(({ row, seats: rowSeats }, rowIndex) => (
            <div key={row} className="flex items-center gap-1">
              <RowLabel row={row} />
              {rowSeats.map((seat, index) => {
                const isSelected = selected.has(seat.id)
                const unavailable = seat.status !== 'AVAILABLE' && !isSelected
                // Held and sold read differently; "selected" comes from aria-pressed.
                const state = unavailable ? (seat.status === 'HELD' ? t.seatMap.heldByOthers : t.seatMap.soldSeat) : ''
                const description = `${t.common.seatName(seat.row, seat.number)}, ${t.tier[seat.tier]}, ${f.money(
                  prices[seat.tier],
                )}${state ? `, ${state}` : ''}`
                const inert = unavailable || disabled
                return (
                  <span key={seat.id} className={index === aisleAfter ? 'ml-4' : undefined}>
                    <button
                      type="button"
                      className="seat"
                      data-tier={seat.tier}
                      data-status={isSelected ? 'AVAILABLE' : seat.status}
                      data-row={rowIndex}
                      data-col={index}
                      aria-pressed={unavailable ? undefined : isSelected}
                      aria-label={description}
                      aria-disabled={inert ? true : undefined}
                      title={description}
                      tabIndex={!disabled && seat.id === rovingId ? 0 : -1}
                      onFocus={() => {
                        if (!unavailable) setFocusId(seat.id)
                      }}
                      onClick={() => {
                        if (!inert) onToggle(seat)
                      }}
                    >
                      {seat.number}
                    </button>
                  </span>
                )
              })}
              <RowLabel row={row} />
            </div>
          ))}
        </div>
      </div>
    </div>
  )
}

function RowLabel({ row }: { row: string }) {
  return (
    <span className="w-6 text-center font-display text-lg font-bold text-ink-soft" aria-hidden>
      {row}
    </span>
  )
}

export function SeatLegend({ prices }: { prices: Record<SeatTier, number> }) {
  const { t, f } = useI18n()
  const items: { key: string; label: string; tier?: SeatTier; status?: string; pressed?: boolean }[] = [
    { key: 'vip', label: `${t.tier.VIP} ${f.money(prices.VIP)}`, tier: 'VIP' },
    { key: 'premium', label: `${t.tier.PREMIUM} ${f.money(prices.PREMIUM)}`, tier: 'PREMIUM' },
    { key: 'standard', label: `${t.tier.STANDARD} ${f.money(prices.STANDARD)}`, tier: 'STANDARD' },
    { key: 'mine', label: t.seatMap.yourSeats, pressed: true },
    { key: 'held', label: t.seatMap.beingBooked, status: 'HELD' },
    { key: 'sold', label: t.seatMap.sold, status: 'BOOKED' },
  ]
  return (
    <ul className="flex flex-wrap gap-x-5 gap-y-2 text-sm">
      {items.map((item) => (
        <li key={item.key} className="flex items-center gap-2">
          <span
            className="seat inline-block"
            data-tier={item.tier}
            data-status={item.status}
            data-selected={item.pressed}
            style={{ '--seat-size': '1.35rem' } as CSSProperties}
            aria-hidden
          />
          {item.label}
        </li>
      ))}
    </ul>
  )
}
