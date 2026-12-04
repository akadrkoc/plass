package com.plass.payment;

import java.math.BigDecimal;

/**
 * Port to an external payment provider. The app only depends on this interface, so a real
 * provider (iyzico, Stripe, ...) can replace the simulated one without touching booking logic.
 * <p>
 * {@code charge} runs while the booking row is locked, so real adapters must bound their call time
 * (connect and read timeouts) below {@code app.db.lock-timeout}; otherwise waiting requests give up first.
 * A charge that throws after the provider actually charged (e.g. a read timeout) is not compensated here: it needs
 * an idempotency key and provider reconciliation (out of scope).
 * <p>
 * {@code refund} must be idempotent per transaction id: refunding an already refunded charge returns normally
 * without moving money. The outbox may repeat a call (for example after a crash before it recorded the
 * result), so real adapters pass an idempotency key such as {@code refund-<transactionId>} and treat
 * "already refunded" as success.
 */
public interface PaymentGateway {

    PaymentResult charge(String orderReference, BigDecimal amount);

    void refund(String transactionId, BigDecimal amount);
}
