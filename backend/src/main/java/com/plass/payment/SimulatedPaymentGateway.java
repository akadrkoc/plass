package com.plass.payment;

import java.math.BigDecimal;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Demo implementation: every payment succeeds and no money moves. The refund dedupe is in memory only and
 * does not survive a restart; a real provider dedupes durably.
 */
@Component
public class SimulatedPaymentGateway implements PaymentGateway {

    private static final Logger log = LoggerFactory.getLogger(SimulatedPaymentGateway.class);

    private final ConcurrentHashMap<String, BigDecimal> refunded = new ConcurrentHashMap<>();

    @Override
    public PaymentResult charge(String orderReference, BigDecimal amount) {
        String transactionId = "SIM-" + UUID.randomUUID().toString().substring(0, 12).toUpperCase(Locale.ROOT);
        log.info("Simulated charge of {} NOK for {} -> {}", amount, orderReference, transactionId);
        return PaymentResult.success(transactionId);
    }

    @Override
    public void refund(String transactionId, BigDecimal amount) {
        // Idempotent per transaction id, like a real provider called with an idempotency key.
        if (refunded.putIfAbsent(transactionId, amount) != null) {
            log.info("Simulated refund for transaction {} already refunded, ignored", transactionId);
            return;
        }
        log.info("Simulated refund of {} NOK for transaction {}", amount, transactionId);
    }

    /** Total refunded so far for a transaction (zero if none). */
    public BigDecimal refundedAmount(String transactionId) {
        return refunded.getOrDefault(transactionId, BigDecimal.ZERO);
    }
}
