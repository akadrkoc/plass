package com.plass.payment;

import java.math.BigDecimal;

/**
 * Port to an external payment provider. The app only depends on this interface, so a real
 * provider (iyzico, Stripe, ...) can replace the simulated one without touching booking logic.
 * <p>
 * {@code charge} runs while the booking row is locked, so real adapters must bound their call time
 * (connect and read timeouts) below {@code app.db.lock-timeout}; otherwise waiting requests give up first.
 * A charge that throws after the provider actually charged (e.g. a read timeout) is not compensated here;
 * real adapters need an idempotency key and reconciliation (PR 4).
 */
public interface PaymentGateway {

    PaymentResult charge(String orderReference, BigDecimal amount);

    void refund(String transactionId, BigDecimal amount);
}
