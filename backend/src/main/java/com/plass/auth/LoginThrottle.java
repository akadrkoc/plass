package com.plass.auth;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Login attempt throttle per normalised email: at most {@code maxFailures} attempts inside a sliding
 * window. An attempt is recorded when it starts and forgotten by {@link #reset} on a successful login,
 * so only failures stay counted. Throttled attempts are not recorded, so they do not extend the lockout.
 * <p>
 * In memory and single instance only: state is not shared between instances and resets on restart.
 * nginx limits per IP as well. Memory is bounded by {@code maxTrackedEmails}; when full, new emails are
 * not tracked (fail open) rather than locking people out.
 */
@Component
public class LoginThrottle {

    private static final Logger log = LoggerFactory.getLogger(LoginThrottle.class);

    private final LoginThrottleProperties properties;
    private final Clock clock;
    private final AtomicReference<Instant> lastPrune = new AtomicReference<>(Instant.MIN);
    private final ConcurrentHashMap<String, Deque<Instant>> attempts = new ConcurrentHashMap<>();

    public LoginThrottle(LoginThrottleProperties properties, Clock clock) {
        this.properties = properties;
        this.clock = clock;
    }

    /**
     * Empty = allowed and the attempt is recorded. Present = throttled; the value is the time to wait
     * (at least 1 second, rounded up) and the attempt is not recorded.
     */
    public Optional<Duration> tryAcquire(String normalizedEmail) {
        Instant now = Instant.now(clock);
        Instant cutoff = now.minus(properties.window());
        if (attempts.size() >= properties.maxTrackedEmails() && !attempts.containsKey(normalizedEmail)) {
            // At most once a second: a full map must not cost O(n) for every new email.
            Instant previous = lastPrune.get();
            if (previous.plusSeconds(1).isBefore(now) && lastPrune.compareAndSet(previous, now)) {
                prune(cutoff);
            }
            if (attempts.size() >= properties.maxTrackedEmails()) {
                log.warn("Login throttle is full ({} emails); not tracking a new email", attempts.size());
                return Optional.empty();
            }
        }
        AtomicReference<Duration> retryAfter = new AtomicReference<>();
        // compute is atomic per key: concurrent attempts on one email cannot all slip under the limit.
        attempts.compute(normalizedEmail, (key, deque) -> {
            Deque<Instant> recent = deque != null ? deque : new ArrayDeque<>(properties.maxFailures());
            while (!recent.isEmpty() && !recent.peekFirst().isAfter(cutoff)) {
                recent.pollFirst();
            }
            if (recent.size() >= properties.maxFailures()) {
                Duration wait = Duration.between(now, recent.peekFirst().plus(properties.window()));
                long seconds = wait.toSeconds() + (wait.toNanosPart() > 0 ? 1 : 0);
                retryAfter.set(Duration.ofSeconds(Math.max(1, seconds)));
                return recent;
            }
            recent.addLast(now);
            return recent;
        });
        return Optional.ofNullable(retryAfter.get());
    }

    private void prune(Instant cutoff) {
        // computeIfPresent holds the key's bin lock, so this cannot interleave with tryAcquire on that key.
        for (String key : attempts.keySet()) {
            attempts.computeIfPresent(key, (k, deque) ->
                    deque.isEmpty() || !deque.peekLast().isAfter(cutoff) ? null : deque);
        }
    }

    /** Forget the failures of this email (called after a successful login). */
    public void reset(String normalizedEmail) {
        attempts.remove(normalizedEmail);
    }

    /** Forget everything (tests). */
    public void clear() {
        attempts.clear();
        lastPrune.set(Instant.MIN);
    }
}
