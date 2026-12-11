package com.plass.auth;

import java.time.Duration;

import jakarta.validation.constraints.Positive;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/** Failed-login throttle per email: at most maxFailures failures inside window. */
@Validated
@ConfigurationProperties(prefix = "app.auth.login-throttle")
public record LoginThrottleProperties(@Positive int maxFailures, Duration window, @Positive int maxTrackedEmails) {

    public LoginThrottleProperties {
        if (window == null || window.isZero() || window.isNegative()) {
            throw new IllegalArgumentException("app.auth.login-throttle.window must be positive");
        }
    }
}
