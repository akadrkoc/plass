package com.plass.auth;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import com.plass.support.MutableClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** The failed-login throttle on its own: no Spring, no database, time moved by a MutableClock. */
class LoginThrottleTest {

    private static final Instant T0 = Instant.parse("2026-03-01T12:00:00Z");
    private static final Duration WINDOW = Duration.ofMinutes(15);

    private MutableClock clock;
    private LoginThrottle throttle;

    @BeforeEach
    void setUp() {
        clock = new MutableClock();
        clock.set(T0);
        throttle = new LoginThrottle(new LoginThrottleProperties(5, WINDOW, 100_000), clock);
    }

    @Test
    void theFirstFiveAttemptsAreAllowedAndTheSixthIsThrottled() {
        for (int i = 0; i < 5; i++) {
            assertThat(throttle.tryAcquire("a@x.no")).as("attempt %d", i + 1).isEmpty();
        }

        assertThat(throttle.tryAcquire("a@x.no")).isPresent();
    }

    @Test
    void theRetryAfterIsTheTimeUntilTheOldestAttemptLeavesTheWindow() {
        acquire("a@x.no", 5);
        clock.advance(Duration.ofMinutes(5));

        assertThat(throttle.tryAcquire("a@x.no")).contains(Duration.ofMinutes(10));
    }

    @Test
    void theRetryAfterIsRoundedUpAndNeverLessThanOneSecond() {
        acquire("a@x.no", 5);

        clock.set(T0.plus(WINDOW).minusMillis(1500));
        Optional<Duration> fractional = throttle.tryAcquire("a@x.no");
        clock.set(T0.plus(WINDOW).minusMillis(1));
        Optional<Duration> almostOver = throttle.tryAcquire("a@x.no");

        assertThat(fractional).get().satisfies(wait ->
                assertThat(wait).isBetween(Duration.ofMillis(1500), Duration.ofSeconds(2)));
        assertThat(almostOver).contains(Duration.ofSeconds(1));
    }

    @Test
    void anAttemptIsAllowedAgainOnceTheWholeWindowHasPassedSinceTheOldestOne() {
        acquire("a@x.no", 5);

        clock.set(T0.plus(WINDOW).plusMillis(1));

        for (int i = 0; i < 5; i++) {
            assertThat(throttle.tryAcquire("a@x.no")).as("attempt %d after the window", i + 1).isEmpty();
        }
        assertThat(throttle.tryAcquire("a@x.no")).isPresent();
    }

    @Test
    void theWindowSlidesOnlyTheExpiredAttemptsFreeASlot() {
        for (int minute = 0; minute < 5; minute++) {
            clock.set(T0.plus(Duration.ofMinutes(minute)));
            assertThat(throttle.tryAcquire("a@x.no")).isEmpty();
        }
        clock.set(T0.plus(Duration.ofMinutes(5)));
        assertThat(throttle.tryAcquire("a@x.no")).isPresent();

        clock.set(T0.plus(WINDOW).plusMillis(1)); // only the attempt made at T0 has left the window
        assertThat(throttle.tryAcquire("a@x.no")).isEmpty();
        // The next one to leave the window is the attempt of minute 1, 59.999 s from now.
        assertThat(throttle.tryAcquire("a@x.no")).get().satisfies(wait ->
                assertThat(wait).isBetween(Duration.ofMillis(59_999), Duration.ofSeconds(60)));
    }

    @Test
    void throttledAttemptsAreNotRecordedSoTheyDoNotExtendTheLockout() {
        acquire("a@x.no", 5);
        clock.set(T0.plus(Duration.ofMinutes(14)));
        for (int i = 0; i < 3; i++) {
            assertThat(throttle.tryAcquire("a@x.no")).isPresent();
        }

        clock.set(T0.plus(WINDOW).plusMillis(1));

        // If the three throttled attempts had been recorded at minute 14, only two of these would pass.
        for (int i = 0; i < 5; i++) {
            assertThat(throttle.tryAcquire("a@x.no")).as("attempt %d", i + 1).isEmpty();
        }
    }

    @Test
    void resetForgetsTheFailuresOfThatEmailOnly() {
        acquire("a@x.no", 5);
        acquire("b@x.no", 5);

        throttle.reset("a@x.no");

        acquire("a@x.no", 5);
        assertThat(throttle.tryAcquire("a@x.no")).isPresent();
        assertThat(throttle.tryAcquire("b@x.no")).isPresent();
    }

    @Test
    void clearForgetsEveryEmail() {
        acquire("a@x.no", 5);
        acquire("b@x.no", 5);

        throttle.clear();

        assertThat(throttle.tryAcquire("a@x.no")).isEmpty();
        assertThat(throttle.tryAcquire("b@x.no")).isEmpty();
    }

    @Test
    void emailsAreThrottledIndependently() {
        acquire("a@x.no", 5);

        assertThat(throttle.tryAcquire("a@x.no")).isPresent();
        assertThat(throttle.tryAcquire("b@x.no")).isEmpty();
    }

    @Test
    void ofManyConcurrentAttemptsOnOneEmailExactlyFiveAreAllowed() throws Exception {
        int threads = 20;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Optional<Duration>> results = new ArrayList<>();
        try {
            List<Future<Optional<Duration>>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                Callable<Optional<Duration>> attempt = () -> {
                    start.await();
                    return throttle.tryAcquire("race@x.no");
                };
                futures.add(pool.submit(attempt));
            }
            start.countDown();
            for (Future<Optional<Duration>> future : futures) {
                results.add(future.get(30, TimeUnit.SECONDS));
            }
        }
        finally {
            pool.shutdownNow();
        }

        assertThat(results).filteredOn(Optional::isEmpty).hasSize(5);
        assertThat(results).filteredOn(Optional::isPresent).hasSize(15);
    }

    @Test
    void whenTheMapIsFullOfLiveEntriesNewEmailsAreAllowedWithoutBeingTrackedAndTrackedOnesStayThrottled() {
        LoginThrottle small = new LoginThrottle(new LoginThrottleProperties(5, WINDOW, 2), clock);
        acquire(small, "a@x.no", 5);
        acquire(small, "b@x.no", 1);

        // A third email does not fit: fail open (never lock people out because of our memory bound).
        for (int i = 0; i < 10; i++) {
            assertThat(small.tryAcquire("c@x.no")).as("untracked attempt %d", i + 1).isEmpty();
        }

        assertThat(small.tryAcquire("a@x.no")).isPresent();
    }

    @Test
    void whenTheMapIsFullExpiredEntriesArePrunedSoANewEmailIsTrackedAgain() {
        LoginThrottle small = new LoginThrottle(new LoginThrottleProperties(5, WINDOW, 2), clock);
        acquire(small, "a@x.no", 1);
        acquire(small, "b@x.no", 1);
        clock.set(T0.plus(WINDOW).plusMillis(1));

        acquire(small, "c@x.no", 5);

        assertThat(small.tryAcquire("c@x.no")).isPresent();
    }

    @Test
    void aFullMapIsPrunedAtMostOncePerSecond() {
        LoginThrottle small = new LoginThrottle(new LoginThrottleProperties(5, Duration.ofMillis(500), 2), clock);
        acquire(small, "a@x.no", 1);
        acquire(small, "b@x.no", 1);
        acquire(small, "c@x.no", 1); // full: the first prune pass runs now and finds nothing expired

        clock.set(T0.plusMillis(600)); // a and b are expired, but the last pass was only 600 ms ago
        for (int i = 0; i < 6; i++) {
            assertThat(small.tryAcquire("d@x.no")).as("d, attempt %d, map not pruned yet", i + 1).isEmpty();
        }

        clock.set(T0.plusMillis(1100)); // a second since the last pass: pruned, so e is tracked from now on
        acquire(small, "e@x.no", 5);
        assertThat(small.tryAcquire("e@x.no")).isPresent();
    }

    private void acquire(String email, int times) {
        acquire(throttle, email, times);
    }

    private static void acquire(LoginThrottle target, String email, int times) {
        for (int i = 0; i < times; i++) {
            assertThat(target.tryAcquire(email)).as("setup attempt %d for %s", i + 1, email).isEmpty();
        }
    }
}
