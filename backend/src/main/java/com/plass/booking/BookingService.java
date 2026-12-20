package com.plass.booking;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import com.plass.common.ApiException;
import com.plass.common.PageResponse;
import com.plass.event.Event;
import com.plass.event.EventRepository;
import com.plass.event.Seat;
import com.plass.event.SeatRepository;
import com.plass.payment.PaymentGateway;
import com.plass.payment.PaymentResult;
import com.plass.payment.RefundOutbox;
import com.plass.payment.RefundProcessor;
import com.plass.payment.RefundRequested;
import com.plass.payment.RefundSource;
import com.plass.user.User;
import com.plass.user.UserRepository;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.util.Assert;

/**
 * Global lock order: event, then user, then booking, then seat. Event cancel and holds start at the event row;
 * a hold also takes the user row (FOR NO KEY UPDATE NOWAIT) before any booking;
 * pay, expiry and user cancel start at the booking (FOR UPDATE) and never lock the event. Lock waits are
 * bounded by app.db.lock-timeout and surface as 409 TRY_AGAIN.
 * <p>
 * Never run a cancel in REQUIRES_NEW under a transaction that holds the same booking's lock: the refund
 * listener, which runs after the cancel commits, would wait on its own thread's lock until its timeout.
 */
@Service
public class BookingService {

    private static final int MAX_PAGE_SIZE = 50;

    private final BookingRepository bookingRepository;
    private final EventRepository eventRepository;
    private final SeatRepository seatRepository;
    private final UserRepository userRepository;
    private final PaymentGateway paymentGateway;
    private final BookingReferenceGenerator referenceGenerator;
    private final BookingProperties properties;
    private final ApplicationEventPublisher events;
    private final Clock clock;
    private final RefundOutbox refundOutbox;
    private final RefundProcessor refundProcessor;

    public BookingService(BookingRepository bookingRepository, EventRepository eventRepository,
            SeatRepository seatRepository, UserRepository userRepository, PaymentGateway paymentGateway,
            BookingReferenceGenerator referenceGenerator, BookingProperties properties,
            ApplicationEventPublisher events, Clock clock, RefundOutbox refundOutbox,
            RefundProcessor refundProcessor) {
        this.bookingRepository = bookingRepository;
        this.eventRepository = eventRepository;
        this.seatRepository = seatRepository;
        this.userRepository = userRepository;
        this.paymentGateway = paymentGateway;
        this.referenceGenerator = referenceGenerator;
        this.properties = properties;
        this.events = events;
        this.clock = clock;
        this.refundOutbox = refundOutbox;
        this.refundProcessor = refundProcessor;
    }

    /**
     * Step 1 of checkout: reserve seats for a few minutes while the user pays.
     * <p>
     * Double booking is prevented by optimistic locking on {@link Seat}: if another request changed
     * one of these seats after we read it, the flush below fails and we answer with 409 Conflict.
     */
    @Transactional
    public BookingResponse holdSeats(Long userId, HoldSeatsRequest request) {
        Set<Long> seatIds = new LinkedHashSet<>(request.seatIds());
        if (seatIds.size() > properties.maxSeatsPerBooking()) {
            throw ApiException.badRequest("TOO_MANY_SEATS",
                    "You can book at most " + properties.maxSeatsPerBooking() + " seats at once");
        }

        // FOR SHARE: holds do not block each other, but wait for an in-flight event cancel, which then
        // either sees this booking or makes this hold see CANCELLED. Must be the first DB statement.
        Event event = eventRepository.findByIdForShare(request.eventId())
                .orElseThrow(() -> ApiException.notFound("Event", request.eventId()));
        // One hold request per user at a time, so the limit counts below cannot be raced by two parallel
        // holds. NOWAIT: a second concurrent request fails at once (409 TRY_AGAIN). The result is ignored:
        // the user is authenticated, this is only a lock. Event before user keeps the global lock order.
        userRepository.lockForHold(userId);
        // Read the clock only after the locks: a hold that waited must use the current time.
        Instant now = Instant.now(clock);
        if (!event.isOpenForBooking(now)) {
            throw ApiException.conflict("EVENT_CLOSED", "This event is no longer open for booking");
        }

        if (bookingRepository.countActiveHoldsOnOtherEvents(userId, event.getId(), now)
                >= properties.maxActiveHoldsPerUser()) {
            throw new HoldLimitReachedException(properties.maxActiveHoldsPerUser());
        }

        // A user keeps at most one active hold per event: a new selection replaces the previous one.
        // Locked (ordered by id) so a payment in flight on the old hold finishes first; if it confirms,
        // the seat count below sees those seats.
        bookingRepository.findPendingByUserAndEventForUpdate(userId, event.getId())
                .forEach(previous -> previous.cancel(now));

        long confirmedSeats = bookingRepository.countConfirmedSeats(userId, event.getId());
        if (confirmedSeats + seatIds.size() > properties.maxSeatsPerUserPerEvent()) {
            throw new SeatLimitReachedException(properties.maxSeatsPerUserPerEvent(),
                    (int) Math.max(0, properties.maxSeatsPerUserPerEvent() - confirmedSeats));
        }

        List<Seat> seats = new ArrayList<>(seatRepository.findByEventIdAndIdIn(event.getId(), seatIds));
        seats.sort(Comparator.comparing(Seat::getRowLabel).thenComparingInt(Seat::getSeatNumber));
        if (seats.size() != seatIds.size()) {
            throw ApiException.badRequest("INVALID_SEATS", "Some of the selected seats do not belong to this event");
        }
        List<String> taken = seats.stream().filter(seat -> !seat.isAvailable()).map(Seat::label).sorted().toList();
        if (!taken.isEmpty()) {
            throw new SeatsUnavailableException(taken);
        }

        User user = userRepository.getReferenceById(userId);
        Booking booking = Booking.hold(newReference(), user, event, seats, now, properties.holdDuration());
        try {
            // Flush now (instead of at commit) so a lost race surfaces here as a clean 409.
            bookingRepository.saveAndFlush(booking);
        }
        catch (ObjectOptimisticLockingFailureException ex) {
            throw new SeatsUnavailableException(seats.stream().map(Seat::label).sorted().toList());
        }
        return BookingResponse.from(booking, true, now);
    }

    /**
     * Step 2 of checkout: charge the (simulated) payment provider and confirm the seats.
     * <p>
     * The booking row is locked first, so two simultaneous "Pay" clicks cannot both see PENDING and
     * both charge the card: the second request waits, then finds the booking CONFIRMED and gets 409.
     */
    @Transactional
    public BookingResponse pay(Long userId, Long bookingId) {
        Booking booking = bookingRepository.findByIdForUpdate(bookingId)
                .filter(found -> found.isOwnedBy(userId))
                .orElseThrow(() -> ApiException.notFound("Booking", bookingId));
        // Read the clock only after the lock: a request that waited must use the current time.
        Instant now = Instant.now(clock);
        if (booking.getStatus() != BookingStatus.PENDING) {
            throw ApiException.conflict("BOOKING_NOT_PENDING", "This booking is not waiting for payment");
        }
        if (booking.isExpired(now)) {
            throw ApiException.conflict("HOLD_EXPIRED",
                    "Your seat reservation has expired. Please select your seats again.");
        }
        // A hold can outlive the event being open: it may have been cancelled, or have started.
        if (!booking.getEvent().isOpenForBooking(now)) {
            throw ApiException.conflict("EVENT_CLOSED", "This event is no longer open for booking");
        }

        String reference = booking.getReference();
        BigDecimal amount = booking.getTotalAmount();
        // Checked before any money moves: the rollback hook below needs an active transaction.
        Assert.state(TransactionSynchronizationManager.isSynchronizationActive(),
                "pay() must run in a transaction");

        PaymentResult payment = paymentGateway.charge(reference, amount);
        if (!payment.successful()) {
            throw new ApiException(HttpStatus.PAYMENT_REQUIRED, "PAYMENT_FAILED", payment.failureReason());
        }
        // Must be the very next statement after a successful charge: nothing that can fail may sit between
        // the charge and this registration, or a failure there would leave the card charged with no refund.
        // If the transaction rolls back from here on (confirm, flush, commit), the hook records the charge in the
        // refund outbox and it is refunded unless the booking turns out to be confirmed.
        TransactionSynchronizationManager.registerSynchronization(
                new RefundChargeOnRollback(refundOutbox, refundProcessor, bookingId, reference,
                        payment.transactionId(), amount));
        booking.confirm(payment.transactionId(), now);
        return BookingResponse.from(booking, isCancellable(booking, now), now);
    }

    @Transactional
    public BookingResponse cancel(Long userId, Long bookingId) {
        // Locked as the first load of the booking (a later query would not refresh a managed entity), so a
        // concurrent pay or cancel finishes first and we re-check its status. The event is never locked.
        Booking booking = bookingRepository.findByIdForUpdate(bookingId)
                .filter(found -> found.isOwnedBy(userId))
                .orElseThrow(() -> ApiException.notFound("Booking", bookingId));
        Instant now = Instant.now(clock);
        if (!isCancellable(booking, now)) {
            throw ApiException.conflict("NOT_CANCELLABLE", booking.getStatus() == BookingStatus.CONFIRMED
                    ? "Tickets can only be cancelled until " + properties.cancellationCutoff().toHours()
                            + " hours before the event"
                    : "This booking can no longer be cancelled");
        }
        cancelAndRefund(booking, now, RefundSource.USER_CANCEL);
        return BookingResponse.from(booking, false, now);
    }

    @Transactional(readOnly = true)
    public PageResponse<BookingResponse> findMyBookings(Long userId, int page, int size) {
        Instant now = Instant.now(clock);
        PageRequest pageable = PageRequest.of(Math.max(page, 0), Math.clamp(size, 1, MAX_PAGE_SIZE));
        return PageResponse.of(bookingRepository.findByUserId(userId, now, pageable),
                booking -> BookingResponse.from(booking, isCancellable(booking, now), now));
    }

    @Transactional(readOnly = true)
    public BookingResponse findMyBooking(Long userId, Long bookingId) {
        Booking booking = findOwnedBooking(userId, bookingId);
        Instant now = Instant.now(clock);
        return BookingResponse.from(booking, isCancellable(booking, now), now);
    }

    /** Used by {@link BookingExpiryJob}: the oldest holds that were not paid in time. */
    @Transactional(readOnly = true)
    public List<Long> findOverdueHoldIds(int limit) {
        return bookingRepository.findOverdueHoldIds(Instant.now(clock), PageRequest.of(0, limit));
    }

    /**
     * Used by {@link BookingExpiryJob}: expires one overdue hold and releases its seats, in its own
     * transaction so a problem with one booking never rolls back the others.
     * <p>
     * The booking is locked and checked again, because it may have been paid or cancelled since its id
     * was read. Returns false in that case.
     */
    @Transactional
    public boolean expireHold(Long bookingId) {
        Optional<Booking> locked = bookingRepository.findByIdForUpdate(bookingId);
        // Read the clock only after the lock, so a wait does not leave us with a stale time.
        Instant now = Instant.now(clock);
        Optional<Booking> overdue = locked.filter(booking -> booking.isExpired(now));
        overdue.ifPresent(Booking::expire);
        return overdue.isPresent();
    }

    /** Used when an organiser cancels an event: every active booking is cancelled and refunded. */
    @Transactional
    public int cancelActiveBookingsForEvent(Long eventId) {
        Instant now = Instant.now(clock);
        // Locked, so a payment that is in progress finishes first; its booking is then cancelled and refunded.
        List<Booking> active = bookingRepository.findActiveByEventIdForUpdate(eventId);
        active.forEach(booking -> cancelAndRefund(booking, now, RefundSource.EVENT_CANCEL));
        return active.size();
    }

    /**
     * Cancels the booking and, if it was paid, writes a refund_requests row in this same transaction (the
     * booking is already locked; the row comes next, seats at flush). The refund call itself is made by
     * {@link com.plass.payment.RefundListener} only after this transaction commits, so a cancellation that
     * is rolled back never gives money back, and one that commits always leaves a durable row to retry.
     */
    private void cancelAndRefund(Booking booking, Instant now, RefundSource source) {
        boolean wasPaid = booking.getStatus() == BookingStatus.CONFIRMED;
        booking.cancel(now);
        if (wasPaid) {
            long refundRequestId = refundOutbox.request(booking.getId(), booking.getPaymentReference(),
                    booking.getTotalAmount(), source);
            events.publishEvent(new RefundRequested(refundRequestId));
        }
    }

    boolean isCancellable(Booking booking, Instant now) {
        return switch (booking.getStatus()) {
            case PENDING -> !booking.isExpired(now);
            case CONFIRMED -> now.isBefore(booking.getEvent().getStartsAt().minus(properties.cancellationCutoff()));
            case CANCELLED, EXPIRED -> false;
        };
    }

    private Booking findOwnedBooking(Long userId, Long bookingId) {
        Booking booking = bookingRepository.findWithEventById(bookingId)
                .orElseThrow(() -> ApiException.notFound("Booking", bookingId));
        if (!booking.isOwnedBy(userId)) {
            // 404 instead of 403: don't reveal that someone else's booking exists.
            throw ApiException.notFound("Booking", bookingId);
        }
        return booking;
    }

    private String newReference() {
        String reference;
        do {
            reference = referenceGenerator.next();
        }
        while (bookingRepository.existsByReference(reference));
        return reference;
    }
}
