package com.plass.booking;

import java.math.BigDecimal;

import com.plass.payment.RefundOutbox;
import com.plass.payment.RefundProcessor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionSynchronization;

/**
 * Hands a possibly orphaned charge to the refund outbox when the transaction that charged it did not commit.
 * <p>
 * The charge happens inside {@code pay()} before the commit. If the commit then fails, the booking stays
 * PENDING but the card was charged. This hook writes a PAY_NOT_COMMITTED outbox row (on its own connection)
 * and asks the processor to handle it right away. It is not a Spring bean and keeps only immutable values,
 * never the entity, because it runs after the transaction is over.
 * <p>
 * Spring also reports ROLLED_BACK (or UNKNOWN) when the commit succeeded in Postgres but the acknowledgement
 * was lost. The hook does not guess: the processor re-reads the booking under a lock and marks the row KEPT
 * instead of refunding when the booking is CONFIRMED with this charge.
 * <p>
 * Known limit: if the hook cannot get a database connection at all, nothing is recorded and the charge is
 * only logged for manual reconciliation. A busy booking or a failing provider is not a problem: the row is
 * durable and the retry job finishes it.
 */
class RefundChargeOnRollback implements TransactionSynchronization {

    private static final Logger log = LoggerFactory.getLogger(RefundChargeOnRollback.class);

    private final RefundOutbox outbox;
    private final RefundProcessor processor;
    private final Long bookingId;
    private final String reference;
    private final String transactionId;
    private final BigDecimal amount;

    RefundChargeOnRollback(RefundOutbox outbox, RefundProcessor processor, Long bookingId, String reference,
            String transactionId, BigDecimal amount) {
        this.outbox = outbox;
        this.processor = processor;
        this.bookingId = bookingId;
        this.reference = reference;
        this.transactionId = transactionId;
        this.amount = amount;
    }

    @Override
    public void afterCompletion(int status) {
        if (status == STATUS_COMMITTED) {
            return;
        }
        try {
            // Empty means RefundOutbox already logged the charge for reconciliation, with the stack trace.
            outbox.recordUnconfirmedCharge(bookingId, transactionId, amount).ifPresent(processor::process);
        }
        catch (RuntimeException ex) {
            // Only reached when process() threw after the row was stored: the retry job takes over.
            log.warn("First refund attempt failed; the retry job will finish it: charge of {} for booking {} ({}) "
                    + "(transaction {})",
                    amount, bookingId, reference, transactionId, ex);
        }
    }
}
