package com.plass.payment;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * The short database steps around a refund call: claim a row, then record the result. Every method runs in
 * its own transaction (REQUIRES_NEW), so none of them holds a lock while the provider is called.
 * <p>
 * Lock rule: a refund_requests row is locked only by a transaction that already holds its booking's lock
 * (here {@code claim}, and the cancel that upserts it), or by a single statement that holds nothing else.
 * Uses SQL on {@code bookings} instead of the booking classes, so payment does not depend on booking.
 */
@Component
public class RefundClaims {

    public enum Outcome { CLAIMED, KEPT, BUSY, NOT_DUE, FAILED }

    public record Claim(Outcome outcome, String transactionId, BigDecimal amount, int attempt) {

        static Claim of(Outcome outcome) {
            return new Claim(outcome, null, null, 0);
        }
    }

    private record BookingState(String status, String paymentReference, String reference) {
    }

    private record RefundRow(String status, int attempts, String source, String transactionId, BigDecimal amount,
            Instant nextAttemptAt) {
    }

    private static final Logger log = LoggerFactory.getLogger(RefundClaims.class);

    private final JdbcTemplate jdbc;
    private final RefundProperties properties;
    private final Clock clock;
    private final Duration dbLockTimeout;

    public RefundClaims(JdbcTemplate jdbc, RefundProperties properties, Clock clock,
            @Value("${app.db.lock-timeout}") Duration dbLockTimeout) {
        this.dbLockTimeout = dbLockTimeout;
        this.jdbc = jdbc;
        this.properties = properties;
        this.clock = clock;
    }

    /**
     * @param waitForBooking false: skip a booking that is locked (job, rollback hook). true: wait for it, bounded
     *     by app.refund.first-attempt-lock-timeout (clamped to app.db.lock-timeout) (first attempt right after a cancel, which can only be blocked by a short transaction
     *     such as a concurrent cancel that touched the same booking row). A waiter holds no other lock.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Claim claim(long id, boolean waitForBooking) {
        if (waitForBooking) {
            // The first attempt runs on the cancel request's thread, so it must not wait the full
            // app.db.lock-timeout (10s, times N for an event cancel). SET LOCAL ends with this transaction,
            // so the pooled connection keeps its normal value. Milliseconds avoid unit mistakes.
            // Clamped: lock_timeout 0 means wait forever in Postgres, and the value must never exceed the
            // app-wide bound (a smaller DB_LOCK_TIMEOUT would otherwise be raised for this transaction).
            long millis = Math.max(1, Math.min(properties.firstAttemptLockTimeout().toMillis(),
                    dbLockTimeout.toMillis()));
            jdbc.execute("set local lock_timeout = '" + millis + "ms'");
        }
        List<Long> bookingIds = jdbc.queryForList("select booking_id from refund_requests where id = ?",
                Long.class, id);
        if (bookingIds.isEmpty()) {
            return Claim.of(Outcome.NOT_DUE);
        }
        long bookingId = bookingIds.getFirst();
        // Booking first (global order: booking, then refund row). SKIP LOCKED: a booking that is busy with a
        // pay or cancel is not waited for; the row stays due and the next run tries again. NO KEY UPDATE
        // conflicts with the FOR UPDATE of pay/cancel but not with the foreign-key check of an insert.
        List<BookingState> bookings = jdbc.query(
                "select status, payment_reference, reference from bookings where id = ? "
                        + "for no key update" + (waitForBooking ? "" : " skip locked"),
                (rs, n) -> new BookingState(rs.getString(1), rs.getString(2), rs.getString(3)), bookingId);
        if (bookings.isEmpty()) {
            return Claim.of(Outcome.BUSY);
        }
        BookingState booking = bookings.getFirst();
        List<RefundRow> rows = jdbc.query("""
                select status, attempts, source, transaction_id, amount, next_attempt_at
                from refund_requests where id = ? for update
                """, (rs, n) -> new RefundRow(rs.getString(1), rs.getInt(2), rs.getString(3), rs.getString(4),
                        rs.getBigDecimal(5), rs.getObject(6, OffsetDateTime.class).toInstant()), id);
        // Read the clock only after the locks: a wait must not leave us with a stale time.
        Instant now = Instant.now(clock);
        if (rows.isEmpty() || !rows.getFirst().status().equals("PENDING")
                || rows.getFirst().nextAttemptAt().isAfter(now)) {
            return Claim.of(Outcome.NOT_DUE);
        }
        RefundRow row = rows.getFirst();
        if (row.attempts() >= properties.maxAttempts()) {
            jdbc.update("update refund_requests set status = 'FAILED', completed_at = ? where id = ?",
                    at(now), id);
            log.error("Refund request {} for booking {} ({}) (transaction {}, {} NOK) gave up after {} attempts "
                    + "and needs manual follow-up", id, bookingId, booking.reference(), row.transactionId(),
                    row.amount(), row.attempts());
            return Claim.of(Outcome.FAILED);
        }
        if (booking.status().equals("CONFIRMED") && row.transactionId().equals(booking.paymentReference())) {
            jdbc.update("update refund_requests set status = 'KEPT', completed_at = ? where id = ?", at(now), id);
            if (row.source().equals(RefundSource.PAY_NOT_COMMITTED.name())) {
                log.warn("pay() reported failure but booking {} ({}) is CONFIRMED with transaction {}; "
                        + "the customer saw an error", bookingId, booking.reference(), row.transactionId());
            }
            else {
                log.warn("Refund request {} for booking {} ({}) skipped: it is CONFIRMED with transaction {}",
                        id, bookingId, booking.reference(), row.transactionId());
            }
            return Claim.of(Outcome.KEPT);
        }
        // The lease: if this worker dies, the row becomes due again after claim-lease.
        jdbc.update("update refund_requests set attempts = attempts + 1, next_attempt_at = ? where id = ?",
                at(now.plus(properties.claimLease())), id);
        return new Claim(Outcome.CLAIMED, row.transactionId(), row.amount(), row.attempts() + 1);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void markDone(long id) {
        jdbc.update("update refund_requests set status = 'DONE', completed_at = ?, last_error = null "
                + "where id = ? and status = 'PENDING'", at(Instant.now(clock)), id);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void markFailed(long id, String error) {
        // Unlocked read plus compare-and-set on attempts below: if another worker re-claimed the row after
        // the lease, attempts changed and we must not touch its schedule. One statement, no other lock.
        List<Integer> attemptsRead = jdbc.queryForList("select attempts from refund_requests where id = ?",
                Integer.class, id);
        if (attemptsRead.isEmpty()) {
            return;
        }
        int attempts = attemptsRead.getFirst();
        Instant now = Instant.now(clock);
        boolean giveUp = attempts >= properties.maxAttempts();
        Duration backoff = properties.initialBackoff().multipliedBy(1L << Math.min(Math.max(attempts - 1, 0), 20));
        if (backoff.compareTo(properties.maxBackoff()) > 0) {
            backoff = properties.maxBackoff();
        }
        List<Object[]> updated = jdbc.query("""
                update refund_requests
                set last_error = left(?, 500), status = ?, next_attempt_at = ?, completed_at = ?
                where id = ? and status = 'PENDING' and attempts = ?
                returning booking_id, transaction_id, amount
                """, (rs, n) -> new Object[] {rs.getLong(1), rs.getString(2), rs.getBigDecimal(3)},
                error, giveUp ? "FAILED" : "PENDING", at(now.plus(backoff)),
                giveUp ? at(now) : null, id, attempts);
        if (updated.isEmpty()) {
            // Another worker claimed the row again (our call outlived the lease): leave its lease alone.
            log.debug("Refund request {} changed while its failure was recorded, left as is", id);
        }
        else if (giveUp) {
            Object[] row = updated.getFirst();
            log.error("Refund request {} for booking {} (transaction {}, {} NOK) failed {} times and needs "
                    + "manual follow-up: {}", id, row[0], row[1], row[2], attempts, error);
        }
    }

    private static OffsetDateTime at(Instant instant) {
        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}
