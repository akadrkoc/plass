package com.plass.payment;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Refunds one outbox row. The only place that calls {@code PaymentGateway.refund}.
 * <p>
 * Deliberately not {@code @Transactional}: the claim, the provider call and the result are three separate
 * steps, so no database lock or connection is held while the provider is slow. If the process dies between
 * the provider call and {@code markDone}, the row stays PENDING and is retried after the claim lease; that
 * is safe because the gateway refund is idempotent per transaction id.
 */
@Component
public class RefundProcessor {

    private static final Logger log = LoggerFactory.getLogger(RefundProcessor.class);

    private final RefundClaims claims;
    private final PaymentGateway gateway;

    public RefundProcessor(RefundClaims claims, PaymentGateway gateway) {
        this.claims = claims;
        this.gateway = gateway;
    }

    /** Skips a booking that is locked right now; the row stays due for the next retry run. */
    public void process(long refundRequestId) {
        process(refundRequestId, false);
    }

    /**
     * First attempt after a cancel committed: waits (bounded by app.refund.first-attempt-lock-timeout, clamped to app.db.lock-timeout) for the booking lock, because a
     * concurrent transaction that merely touched the same booking row would otherwise postpone the refund to
     * the next retry run for no reason.
     */
    public void processAfterCommit(long refundRequestId) {
        process(refundRequestId, true);
    }

    private void process(long refundRequestId, boolean waitForBooking) {
        RefundClaims.Claim claim = claims.claim(refundRequestId, waitForBooking);
        if (claim.outcome() != RefundClaims.Outcome.CLAIMED) {
            return;
        }
        try {
            gateway.refund(claim.transactionId(), claim.amount());
        }
        catch (RuntimeException ex) {
            log.warn("Refund request {} (transaction {}, {} NOK, attempt {}) failed, will be retried",
                    refundRequestId, claim.transactionId(), claim.amount(), claim.attempt(), ex);
            claims.markFailed(refundRequestId, ex.toString());
            return;
        }
        try {
            claims.markDone(refundRequestId);
        }
        catch (RuntimeException ex) {
            log.warn("Refund request {} (transaction {}) was refunded but could not be marked DONE; "
                    + "it is retried after the claim lease and the gateway ignores the repeat",
                    refundRequestId, claim.transactionId(), ex);
        }
    }
}
