package com.plass.payment;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * Makes the first refund attempt once the cancellation is committed.
 * <p>
 * Refunding inside the transaction was wrong: if the commit failed afterwards, the booking stayed paid but
 * the money had already gone back. Running after commit means a rolled-back cancellation never refunds.
 * <p>
 * The refund request is already a durable row, so this is only the fast path: if it fails or the process
 * dies here, {@link RefundRetryJob} picks the row up later. Not {@code @Transactional}: the processor
 * opens its own short transactions and the provider call must not run inside one.
 * <p>
 * This first attempt waits for the booking lock (bounded by {@code app.refund.first-attempt-lock-timeout}),
 * while the job and the rollback hook skip a locked booking. It uses a second pool connection while the
 * request's finished one is still held.
 * <p>
 * Rule: never run a cancel in REQUIRES_NEW under a transaction that holds the same booking's lock; this
 * listener would wait on its own thread's lock until the timeout.
 */
@Component
public class RefundListener {

    private static final Logger log = LoggerFactory.getLogger(RefundListener.class);

    private final RefundProcessor processor;

    public RefundListener(RefundProcessor processor) {
        this.processor = processor;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void refund(RefundRequested request) {
        try {
            processor.processAfterCommit(request.refundRequestId());
        }
        catch (RuntimeException ex) {
            // The cancellation is committed and the row is durable: the retry job will finish it.
            log.warn("First refund attempt for refund request {} failed, the retry job will pick it up",
                    request.refundRequestId(), ex);
        }
    }
}
