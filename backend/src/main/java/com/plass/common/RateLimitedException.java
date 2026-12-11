package com.plass.common;

import java.time.Duration;

import org.springframework.http.HttpStatus;

/** 429 with a retry hint; GlobalExceptionHandler renders Retry-After and retryAfterSeconds. */
public class RateLimitedException extends ApiException {

    private final Duration retryAfter;

    public RateLimitedException(String code, String message, Duration retryAfter) {
        super(HttpStatus.TOO_MANY_REQUESTS, code, message);
        this.retryAfter = retryAfter;
    }

    public static RateLimitedException loginThrottled(Duration retryAfter) {
        return new RateLimitedException("LOGIN_THROTTLED",
                "Too many failed login attempts. Please try again later.", retryAfter);
    }

    public Duration getRetryAfter() {
        return retryAfter;
    }

    /** Whole seconds, rounded up, at least 1. */
    public long getRetryAfterSeconds() {
        long seconds = retryAfter.toSeconds() + (retryAfter.toNanosPart() > 0 ? 1 : 0);
        return Math.max(1, seconds);
    }
}
