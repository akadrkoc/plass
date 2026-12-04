package com.plass.booking;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

import javax.sql.DataSource;

import com.plass.payment.PaymentGateway;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionSynchronization;

/**
 * Gives the money back when the transaction that charged it rolls back.
 * <p>
 * The charge happens inside {@code pay()} before the commit. If the commit then fails, the booking stays
 * PENDING but the card was charged. This hook refunds exactly that charge. It is not a Spring bean and
 * keeps only immutable values, never the entity, because it runs after the transaction is over.
 * <p>
 * Spring also reports ROLLED_BACK when the commit succeeded in Postgres but the acknowledgement was lost.
 * Refunding then would pay back a CONFIRMED booking (and a later cancel would refund it again), so before
 * refunding we re-read the booking on a fresh connection and skip the refund if the charge was persisted.
 * <p>
 * Known limits: the re-check needs a second pool connection while the request still holds its first. Under
 * pool exhaustion, or if another payer holds the booking lock longer than lock_timeout, the read fails and
 * the charge is logged, not refunded. The refund outbox planned for PR 4 will make this durable and retried.
 * <p>
 * It must not use {@code RefundRequested}/{@code RefundListener}: those are for committed cancellations.
 */
class RefundChargeOnRollback implements TransactionSynchronization {

    private static final Logger log = LoggerFactory.getLogger(RefundChargeOnRollback.class);

    private final PaymentGateway gateway;
    private final DataSource dataSource;
    private final Long bookingId;
    private final String reference;
    private final String transactionId;
    private final BigDecimal amount;

    RefundChargeOnRollback(PaymentGateway gateway, DataSource dataSource, Long bookingId, String reference,
            String transactionId, BigDecimal amount) {
        this.gateway = gateway;
        this.dataSource = dataSource;
        this.bookingId = bookingId;
        this.reference = reference;
        this.transactionId = transactionId;
        this.amount = amount;
    }

    @Override
    public void afterCompletion(int status) {
        if (status == STATUS_ROLLED_BACK) {
            boolean persisted;
            try {
                persisted = chargeWasPersisted();
            }
            catch (Exception ex) {
                // Fail safe: refunding blind could double-refund a committed booking.
                log.error("Could not verify payment outcome, reconcile charge of {} for booking {} ({}) "
                        + "(transaction {})", amount, bookingId, reference, transactionId, ex);
                return;
            }
            if (persisted) {
                // Nothing to refund: the charge is kept and the booking is confirmed.
                log.warn("pay() reported failure but booking {} ({}) is CONFIRMED with transaction {}; "
                        + "the customer saw an error", bookingId, reference, transactionId);
                return;
            }
            try {
                gateway.refund(transactionId, amount);
            }
            catch (RuntimeException ex) {
                log.error("Refund of {} for booking {} ({}) (transaction {}) after a rolled-back payment failed "
                        + "and needs manual follow-up", amount, bookingId, reference, transactionId, ex);
            }
        }
        else if (status == STATUS_UNKNOWN) {
            // The database may have committed. Refunding now could pay out a confirmed booking, and a later
            // cancel would refund it a second time, so only flag it.
            log.error("Payment outcome unknown, reconcile charge of {} for booking {} ({}) (transaction {})",
                    amount, bookingId, reference, transactionId);
        }
    }

    /**
     * Reads on a fresh connection (not DataSourceUtils: the failed transaction's connection is still
     * bound here). FOR UPDATE waits, bounded by lock_timeout, for a backend that is still mid-commit,
     * instead of reading a pre-commit snapshot.
     */
    private boolean chargeWasPersisted() throws SQLException {
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "select payment_reference from bookings where id = ? for update")) {
            connection.setAutoCommit(true);
            statement.setLong(1, bookingId);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() && transactionId.equals(rows.getString(1));
            }
        }
    }
}
