package com.plass.payment;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "app.refund")
public record RefundProperties(long retryIntervalMs, int batchSize, int maxAttempts, Duration initialBackoff,
        Duration maxBackoff, Duration claimLease,
        Duration firstAttemptLockTimeout) {
}
