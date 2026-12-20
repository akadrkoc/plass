import { useRef, useState, type ReactNode } from 'react'
import { Link } from 'react-router'
import { ApiError } from '../api/client'
import { api } from '../api/endpoints'
import type { Booking } from '../api/types'
import { ApiErrorNotice, EmptyState, PageLoader } from '../components/Feedback'
import { TicketStub } from '../components/TicketStub'
import { useI18n } from '../i18n/I18nContext'
import { useBookingRules } from '../lib/bookingRules'
import { useApi, useTicker } from '../lib/useApi'

export function MyTicketsPage() {
  const { t } = useI18n()
  // How far the server's clock is from this device's, measured when the bookings arrive, so a wrong
  // device clock (or a Retry minutes later) does not skew expiry and cancellation checks.
  const [clockOffset, setClockOffset] = useState(0)
  // Bumped whenever paging restarts, so a "show older" request started before that is dropped.
  const generation = useRef(0)
  // Pages after the first are appended here; the first page stays owned by useApi so Retry still works.
  const [extra, setExtra] = useState<Booking[]>([])
  const [nextPage, setNextPage] = useState(1)
  const [totalPages, setTotalPages] = useState<number | null>(null)
  const [loadingMore, setLoadingMore] = useState(false)
  const [loadMoreError, setLoadMoreError] = useState<unknown>(null)
  // Bookings cancelled on this page stay visible (in history) even when the refetched first page no
  // longer contains them. Deliberately not cleared when paging restarts.
  const [pinned, setPinned] = useState<Booking[]>([])
  const bookings = useApi('my-bookings', () =>
    api.bookings.mine().then((page) => {
      if (page.content[0]) setClockOffset(Date.parse(page.content[0].serverTime) - Date.now())
      // Fresh first page: restart paging in the same step, so the list never shows a half-reset state.
      generation.current++
      setExtra([])
      setNextPage(1)
      setTotalPages(null)
      setLoadingMore(false)
      setLoadMoreError(null)
      return page
    }),
  )
  // Re-evaluated every 30 s so finished shows and expired holds move on while the page stays open.
  const { now: deviceNow } = useTicker(30_000)
  const now = deviceNow + clockOffset
  const rules = useBookingRules()

  if (bookings.loading && !bookings.data) return <PageLoader label={t.myTickets.loading} />
  if (bookings.error && !bookings.data) return <ApiErrorNotice error={bookings.error} onRetry={bookings.reload} />

  const first = bookings.data?.content ?? []
  // A booking made meanwhile can shift pages, so the same booking may arrive twice: keep the first copy
  // (fresh server data wins over a pinned cancel result).
  const seen = new Set<Booking['id']>()
  const all = [...first, ...extra, ...pinned].filter((b) => {
    if (seen.has(b.id)) return false
    seen.add(b.id)
    return true
  })
  const hasMore = nextPage < (totalPages ?? bookings.data?.totalPages ?? 0)

  async function loadMore() {
    const started = generation.current
    setLoadingMore(true)
    setLoadMoreError(null)
    try {
      const page = await api.bookings.mine(nextPage)
      if (started !== generation.current) return
      if (page.content[0]) setClockOffset(Date.parse(page.content[0].serverTime) - Date.now())
      setExtra((items) => [...items, ...page.content])
      setTotalPages(page.totalPages)
      setNextPage((n) => n + 1)
    } catch (error) {
      if (started === generation.current) setLoadMoreError(error)
    } finally {
      if (started === generation.current) setLoadingMore(false)
    }
  }
  const awaitingPayment = all.filter(
    (b) => b.status === 'PENDING' && new Date(b.expiresAt).getTime() > now,
  )
  const upcoming = all
    .filter((b) => b.status === 'CONFIRMED' && new Date(b.event.startsAt).getTime() > now)
    .sort((a, b) => a.event.startsAt.localeCompare(b.event.startsAt))
  const history = all.filter((b) => !awaitingPayment.includes(b) && !upcoming.includes(b))

  // The server's flag stays the authority; the local check only hides Cancel once the cutoff passes
  // while the page is open (`now` is server-relative, so a wrong device clock is harmless).
  function canCancel(b: Booking) {
    const cutoff = new Date(b.event.startsAt).getTime() - rules.cancellationCutoffSeconds * 1000
    return b.cancellable && cutoff > now
  }

  function replace(updated: Booking) {
    const swap = (list: Booking[]) => list.map((b) => (b.id === updated.id ? updated : b))
    bookings.setData((current) => (current ? { ...current, content: swap(current.content) } : current))
    setExtra(swap)
    setPinned((list) => [...list.filter((b) => b.id !== updated.id), updated])
    // Cancelling moves a booking to the later group, which shifts offsets: drop in-flight "show older"
    // requests and refetch page 0 quietly. The swap above stays on screen until the fresh page arrives.
    generation.current++
    setLoadingMore(false)
    bookings.reload()
  }

  return (
    <div className="space-y-12">
      <div>
        <h1 className="text-6xl font-extrabold">{t.myTickets.title}</h1>
        <p className="mt-2 text-ink-soft">{t.myTickets.intro}</p>
      </div>

      {bookings.error && <ApiErrorNotice error={bookings.error} onRetry={bookings.reload} />}

      {all.length === 0 && (
        <EmptyState title={t.myTickets.emptyTitle}>
          <p>{t.myTickets.emptyBody}</p>
          <Link to="/" className="btn btn-primary mt-6">
            {t.myTickets.seeWhatsOn}
          </Link>
        </EmptyState>
      )}

      {awaitingPayment.length > 0 && (
        <TicketSection title={t.myTickets.awaitingPayment}>
          {awaitingPayment.map((booking) => (
            <TicketStub
              key={booking.id}
              booking={booking}
              actions={
                <Link to={`/checkout/${booking.id}`} className="btn btn-primary">
                  {t.myTickets.completePayment}
                </Link>
              }
            />
          ))}
        </TicketSection>
      )}

      {upcoming.length > 0 && (
        <TicketSection title={t.myTickets.upcoming}>
          {upcoming.map((booking) => (
            <TicketStub
              key={booking.id}
              booking={booking}
              actions={canCancel(booking) ? <CancelTicket booking={booking} onCancelled={replace} /> : null}
            />
          ))}
        </TicketSection>
      )}

      {history.length > 0 && (
        <TicketSection title={t.myTickets.history}>
          {history.map((booking) => (
            <TicketStub key={booking.id} booking={booking} />
          ))}
        </TicketSection>
      )}

      {hasMore && (
        <div className="space-y-4 text-center">
          {loadMoreError !== null ? (
            <ApiErrorNotice error={loadMoreError} onRetry={loadMore} />
          ) : (
            <button type="button" className="btn btn-quiet" onClick={loadMore} disabled={loadingMore} aria-busy={loadingMore}>
              {loadingMore ? t.common.loading : t.myTickets.showMore}
            </button>
          )}
        </div>
      )}
    </div>
  )
}

function TicketSection({ title, children }: { title: string; children: ReactNode }) {
  return (
    <section className="space-y-5">
      <h2 className="text-3xl font-bold">{title}</h2>
      <div className="space-y-5">{children}</div>
    </section>
  )
}

/** Two-step cancel so a stray click doesn't throw tickets away. */
function CancelTicket({ booking, onCancelled }: { booking: Booking; onCancelled: (booking: Booking) => void }) {
  const { t, errorText } = useI18n()
  const [confirming, setConfirming] = useState(false)
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<string | null>(null)
  // The server said this booking can no longer be cancelled: its answer wins over our cached flag.
  const [locked, setLocked] = useState(false)

  async function cancel() {
    setBusy(true)
    try {
      onCancelled(await api.bookings.cancel(booking.id))
    } catch (e) {
      setError(errorText(e, t.myTickets.cancelFailed))
      if (e instanceof ApiError && e.code === 'NOT_CANCELLABLE') {
        setLocked(true)
        setConfirming(false)
      }
      setBusy(false)
    }
  }

  if (locked) {
    return (
      <div className="space-y-2">
        <button type="button" className="btn btn-quiet" disabled>
          {t.myTickets.cancelTickets}
        </button>
        {error && (
          <p role="alert" className="text-sm text-curtain">
            {error}
          </p>
        )}
      </div>
    )
  }
  if (!confirming) {
    return (
      <button type="button" className="btn btn-quiet" onClick={() => setConfirming(true)}>
        {t.myTickets.cancelTickets}
      </button>
    )
  }
  return (
    <div className="flex flex-wrap items-center gap-3 rounded-xl bg-paper px-4 py-3">
      <span className="text-sm">{t.myTickets.confirmCancel(booking.seats.length)}</span>
      <button type="button" className="btn btn-primary px-4 py-2 text-sm" onClick={cancel} disabled={busy}>
        {busy ? t.myTickets.cancelling : t.myTickets.yesCancel}
      </button>
      <button type="button" className="text-sm font-semibold underline-offset-4 hover:underline" onClick={() => setConfirming(false)}>
        {t.myTickets.keep}
      </button>
      {error && (
        <p role="alert" className="w-full text-sm text-curtain">
          {error}
        </p>
      )}
    </div>
  )
}
