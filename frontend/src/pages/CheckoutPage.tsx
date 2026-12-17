import { useEffect, useState } from 'react'
import { Link, useNavigate, useParams } from 'react-router'
import { ApiError } from '../api/client'
import { api } from '../api/endpoints'
import type { Booking } from '../api/types'
import { useCountdown } from '../components/Countdown'
import { ApiErrorNotice, PageLoader } from '../components/Feedback'
import { TicketStub } from '../components/TicketStub'
import { useI18n } from '../i18n/I18nContext'
import { useBookingRules } from '../lib/bookingRules'
import { useApi } from '../lib/useApi'

export function CheckoutPage() {
  const bookingId = Number(useParams().bookingId)
  const booking = useApi(`booking:${bookingId}`, () => api.bookings.get(bookingId))

  if (booking.loading && !booking.data) return <PageLoader />
  if (booking.error) return <ApiErrorNotice error={booking.error} onRetry={booking.reload} />
  if (!booking.data) return null

  if (booking.data.status === 'CONFIRMED') return <Confirmed booking={booking.data} />
  if (booking.data.status !== 'PENDING') return <Closed booking={booking.data} />
  // The backend treats a PENDING hold at or past expiresAt as expired, even before its expiry job has run.
  if (holdRunOut(booking.data)) return <Closed booking={{ ...booking.data, status: 'EXPIRED' }} />
  return <Payment booking={booking.data} onChange={booking.setData} />
}

/** Decided on the server's clock (serverTime), never the device's. */
function holdRunOut(booking: Booking) {
  return new Date(booking.serverTime).getTime() >= new Date(booking.expiresAt).getTime()
}

// While the server still says PENDING after the timer hit zero, ask again a few times (the expiry job runs on a schedule).
const EXPIRY_RECHECK_MS = 5_000
const EXPIRY_RECHECKS = 6

function Payment({ booking, onChange }: { booking: Booking; onChange: (booking: Booking) => void }) {
  const { t, f, errorText } = useI18n()
  const navigate = useNavigate()
  const [busy, setBusy] = useState<'pay' | 'release' | 'sync' | null>(null)
  const [error, setError] = useState<string | null>(null)
  // True when we could not learn the booking's state; Pay stays off until a reload shows PENDING.
  const [unsynced, setUnsynced] = useState(false)
  const [outcomeUnknown, setOutcomeUnknown] = useState(false)
  const countdown = useCountdown(booking.expiresAt, booking.serverTime)

  const holdMs = new Date(booking.expiresAt).getTime() - new Date(booking.createdAt).getTime()
  const share = holdMs > 0 ? countdown.remainingMs / holdMs : 0

  // Timer at zero is not proof the hold is gone: the server decides. Re-check a few times; stop as soon as
  // a response shows the server's own clock past expiresAt (the page then switches to Closed).
  const bookingId = booking.id
  const [recheckDone, setRecheckDone] = useState(false)
  useEffect(() => {
    if (!countdown.expired) return
    let active = true
    let checks = 0
    const check = () => {
      checks += 1
      api.bookings.get(bookingId).then(
        (latest) => {
          if (!active) return
          onChange(latest)
          if (latest.status !== 'PENDING' || holdRunOut(latest)) window.clearInterval(timer)
        },
        () => {},
      )
      if (checks >= EXPIRY_RECHECKS) {
        window.clearInterval(timer)
        setRecheckDone(true)
      }
    }
    const timer = window.setInterval(check, EXPIRY_RECHECK_MS)
    check()
    return () => {
      active = false
      window.clearInterval(timer)
      setRecheckDone(false) // the next round starts with the "checking" text
    }
  }, [countdown.expired, bookingId, onChange])
  const rechecking = countdown.expired && !recheckDone

  // Pay is pointless once the event has started or the server said EVENT_CLOSED; Release stays available.
  const [eventClosed, setEventClosed] = useState(false)
  const closed = eventClosed || new Date(booking.serverTime).getTime() >= new Date(booking.event.startsAt).getTime()

  /** Loads the booking from the server and renders from it; any non-PENDING status swaps the view. */
  async function sync(messageIfPending: string | null, unknownOutcome = false) {
    setBusy('sync')
    try {
      onChange(await api.bookings.get(bookingId))
      setUnsynced(false)
      setError(messageIfPending)
      setOutcomeUnknown(unknownOutcome)
    } catch {
      setUnsynced(true)
      setError(t.checkout.unconfirmed)
      setOutcomeUnknown(true)
    } finally {
      setBusy(null)
    }
  }

  async function pay() {
    setBusy('pay')
    setError(null)
    setOutcomeUnknown(false)
    try {
      onChange(await api.bookings.pay(bookingId))
      setBusy(null)
    } catch (e) {
      // A decline is a definite failure. Anything else (409, network, 5xx) may or may not have charged: ask the server.
      if (e instanceof ApiError && (e.status === 402 || e.code === 'PAYMENT_FAILED')) {
        setError(errorText(e, t.checkout.paymentFailed))
        setBusy(null)
        return
      }
      if (e instanceof ApiError && e.code === 'EVENT_CLOSED') setEventClosed(true)
      const unknown = !(e instanceof ApiError) || e.status === 0 || e.status >= 500
      await sync(unknown ? t.checkout.unconfirmed : errorText(e, t.checkout.paymentFailed), unknown)
    }
  }

  async function release() {
    setBusy('release')
    setError(null)
    try {
      await api.bookings.cancel(bookingId)
      navigate(`/events/${booking.event.id}`)
    } catch (e) {
      if (e instanceof ApiError && e.status === 409) {
        await sync(errorText(e, t.checkout.releaseFailed))
      } else {
        setError(errorText(e, t.checkout.releaseFailed))
        setBusy(null)
      }
    }
  }

  return (
    <div className="mx-auto grid max-w-5xl gap-8 lg:grid-cols-[1fr_22rem]">
      <section aria-labelledby="checkout-title" className="space-y-6">
        <div>
          <h1 id="checkout-title" className="text-6xl font-extrabold">
            {t.checkout.title}
          </h1>
          <p className="mt-2 text-ink-soft">{t.checkout.intro}</p>
        </div>

        <div className="rounded-3xl border border-line bg-card p-6" role="timer" aria-live="off">
          <div className="flex items-baseline justify-between gap-4">
            <span className="font-display text-7xl font-extrabold tabular-nums text-curtain">{countdown.text}</span>
            <span className="text-right text-ink-soft">{t.checkout.leftToPay}</span>
          </div>
          <div className="mt-4 h-2 overflow-hidden rounded-full bg-line" aria-hidden>
            <div className="h-full rounded-full bg-curtain transition-[width] duration-1000 ease-linear" style={{ width: `${share * 100}%` }} />
          </div>
        </div>

        <div className="rounded-3xl border border-line bg-card p-6">
          <h2 className="text-3xl font-bold">{booking.event.title}</h2>
          <p className="mt-1 font-semibold">{f.longDate(booking.event.startsAt)}</p>
          <p className="text-ink-soft">
            {booking.event.venueName}, {booking.event.city}
          </p>
          <ul className="mt-5 divide-y divide-line border-y border-line">
            {booking.seats.map((seat) => (
              <li key={seat.seatId} className="flex justify-between py-2.5">
                <span>
                  {t.common.seatName(seat.row, seat.number)}
                  <span className="text-ink-soft">, {t.tier[seat.tier]}</span>
                </span>
                <span>{f.money(seat.price)}</span>
              </li>
            ))}
          </ul>
          <div className="mt-4 flex items-baseline justify-between">
            <span className="font-semibold">{t.common.total}</span>
            <span className="font-display text-4xl font-bold">{f.money(booking.totalAmount)}</span>
          </div>
        </div>
      </section>

      <aside className="h-max rounded-3xl bg-ink p-6 text-white lg:sticky lg:top-24">
        <h2 className="text-3xl font-bold">{t.checkout.payment}</h2>
        <p className="mt-3 text-white/75">{t.checkout.demoNote}</p>
        {countdown.expired && !error && (
          <p role="status" className="mt-4 rounded-lg bg-white/10 px-3 py-2 text-sm">
            {rechecking ? t.checkout.holdRanOut : t.checkout.holdRanOutIdle}
          </p>
        )}
        {closed && !error && !countdown.expired && (
          <p role="alert" className="mt-4 rounded-lg bg-curtain px-3 py-2 text-sm">
            {t.errors.EVENT_CLOSED}
          </p>
        )}
        {error && (
          <p role="alert" className="mt-4 rounded-lg bg-curtain px-3 py-2 text-sm">
            {error}
            {outcomeUnknown && (
              <>
                {' '}
                <Link to="/tickets" className="font-semibold underline">
                  {t.checkout.goToTickets}
                </Link>
              </>
            )}
          </p>
        )}
        <button
          type="button"
          className="btn btn-light mt-6 w-full"
          onClick={pay}
          disabled={busy !== null || unsynced || countdown.expired || closed}
        >
          {busy === 'pay' ? t.checkout.paying : t.checkout.pay(f.money(booking.totalAmount))}
        </button>
        {(unsynced || countdown.expired) && (
          <button
            type="button"
            className="mt-3 w-full rounded-full border border-white/40 py-2 text-sm font-semibold hover:bg-white/10"
            onClick={() => sync(outcomeUnknown ? t.checkout.unconfirmed : null, outcomeUnknown)}
            disabled={busy !== null}
          >
            {busy === 'sync' ? t.checkout.checking : t.checkout.checkAgain}
          </button>
        )}
        <button
          type="button"
          className="mt-3 w-full rounded-full py-2 text-sm font-semibold text-white/75 hover:text-white hover:underline"
          onClick={release}
          disabled={busy !== null}
        >
          {t.checkout.release}
        </button>
        <p className="mt-6 text-sm text-white/60">{t.checkout.reference(booking.reference)}</p>
      </aside>
    </div>
  )
}

function Confirmed({ booking }: { booking: Booking }) {
  const { t } = useI18n()
  return (
    <div className="mx-auto max-w-3xl space-y-6">
      <div>
        <h1 className="text-6xl font-extrabold">{t.checkout.confirmedTitle}</h1>
        <p className="mt-2 text-ink-soft">{t.checkout.confirmedBody}</p>
      </div>
      <TicketStub booking={booking} />
      <div className="flex flex-wrap gap-3">
        <Link to="/tickets" className="btn btn-primary">
          {t.checkout.goToTickets}
        </Link>
        <Link to="/" className="btn btn-quiet">
          {t.checkout.findAnother}
        </Link>
      </div>
    </div>
  )
}

function Closed({ booking }: { booking: Booking }) {
  const { t } = useI18n()
  const rules = useBookingRules()
  const expired = booking.status === 'EXPIRED'
  return (
    <div className="mx-auto max-w-xl py-12 text-center">
      <h1 className="text-5xl font-extrabold">{expired ? t.checkout.releasedTitle : t.checkout.cancelledTitle}</h1>
      <p className="mt-3 text-ink-soft">{expired
          ? t.checkout.releasedBody(t.common.duration(rules.holdDurationSeconds))
          : t.checkout.cancelledBody}</p>
      <Link to={`/events/${booking.event.id}`} className="btn btn-primary mt-8">
        {t.checkout.chooseAgain}
      </Link>
    </div>
  )
}
