package com.plass.common;

import java.time.Duration;
import java.util.function.Supplier;
import java.util.stream.Stream;

import jakarta.persistence.OptimisticLockException;

import com.plass.booking.HoldLimitReachedException;
import com.plass.booking.SeatLimitReachedException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DeadlockLoserDataAccessException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.orm.jpa.JpaOptimisticLockingFailureException;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** The stable error codes clients switch on when the database reports a lock problem (no Docker needed). */
@org.junit.jupiter.api.extension.ExtendWith(org.springframework.boot.test.system.OutputCaptureExtension.class)
class GlobalExceptionHandlerTest {

    private static Supplier<RuntimeException> thrown;

    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.standaloneSetup(new ThrowingController())
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    static Stream<Supplier<RuntimeException>> lockWaitFailures() {
        return Stream.of(
                () -> new PessimisticLockingFailureException("lock wait timeout"),
                () -> new CannotAcquireLockException("could not obtain lock"),
                () -> new DeadlockLoserDataAccessException("deadlock detected", null));
    }

    static Stream<Supplier<RuntimeException>> versionConflicts() {
        return Stream.of(
                () -> new JpaOptimisticLockingFailureException(
                        new OptimisticLockException("version mismatch")),
                () -> new ObjectOptimisticLockingFailureException("Booking", 1L),
                () -> new OptimisticLockingFailureException("version mismatch"));
    }

    @ParameterizedTest
    @MethodSource("lockWaitFailures")
    void aDatabaseLockFailureAnswersConflictWithTryAgain(Supplier<RuntimeException> failure) throws Exception {
        thrown = failure;

        mvc.perform(get("/boom"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("TRY_AGAIN"));
    }

    @ParameterizedTest
    @MethodSource("versionConflicts")
    void anOptimisticLockFailureAnswersConflictWithConcurrentUpdate(Supplier<RuntimeException> failure)
            throws Exception {
        thrown = failure;

        mvc.perform(get("/boom"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CONCURRENT_UPDATE"));
    }

    @Test
    void aRateLimitedExceptionAnswers429WithRetryAfterHeaderAndProperty() throws Exception {
        thrown = () -> RateLimitedException.loginThrottled(Duration.ofSeconds(90));

        mvc.perform(get("/boom"))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().string("Retry-After", "90"))
                .andExpect(jsonPath("$.code").value("LOGIN_THROTTLED"))
                .andExpect(jsonPath("$.retryAfterSeconds").value(90));
    }

    @Test
    void aRetryAfterIsRoundedUpToWholeSecondsAndNeverBelowOne() throws Exception {
        thrown = () -> RateLimitedException.loginThrottled(Duration.ofMillis(1500));
        mvc.perform(get("/boom")).andExpect(header().string("Retry-After", "2"))
                .andExpect(jsonPath("$.retryAfterSeconds").value(2));

        thrown = () -> RateLimitedException.loginThrottled(Duration.ZERO);
        mvc.perform(get("/boom")).andExpect(header().string("Retry-After", "1"))
                .andExpect(jsonPath("$.retryAfterSeconds").value(1));
    }

    @Test
    void theHoldLimitAnswersConflictWithTheLimit() throws Exception {
        thrown = () -> new HoldLimitReachedException(3);

        mvc.perform(get("/boom"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("HOLD_LIMIT_REACHED"))
                .andExpect(jsonPath("$.limit").value(3));
    }

    @Test
    void theSeatLimitAnswersConflictWithTheLimitAndTheRemainingSeats() throws Exception {
        thrown = () -> new SeatLimitReachedException(6, 2);

        mvc.perform(get("/boom"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SEAT_LIMIT_REACHED"))
                .andExpect(jsonPath("$.limit").value(6))
                .andExpect(jsonPath("$.remaining").value(2));
    }

    @Test
    void aMissingRequiredParameterAnswersBadRequest() throws Exception {
        mvc.perform(get("/needs-param"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("BAD_REQUEST"));
    }

    @Test
    void anUnexpectedExceptionAnswers500WithAGenericBody() throws Exception {
        thrown = () -> new IllegalStateException("secret-internal-detail");

        String body = mvc.perform(get("/boom"))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value("INTERNAL_ERROR"))
                .andReturn().getResponse().getContentAsString();

        org.assertj.core.api.Assertions.assertThat(body).doesNotContain("secret-internal-detail");
    }

    @Test
    void anApiExceptionKeepsItsStatusAndCode() throws Exception {
        thrown = () -> ApiException.conflict("HOLD_EXPIRED", "gone");

        mvc.perform(get("/boom"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("HOLD_EXPIRED"));
    }

    @Test
    void aResponseStatusExceptionWithAMappedStatusKeepsItsStatusAndGetsThatStatusCode() throws Exception {
        thrown = () -> new org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.TOO_MANY_REQUESTS);

        mvc.perform(get("/boom"))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value("TOO_MANY_REQUESTS"));
    }

    @Test
    void aResponseStatusExceptionWithAnUnmappedClientStatusKeepsItsStatusAndGetsBadRequest() throws Exception {
        thrown = () -> new org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.I_AM_A_TEAPOT);

        mvc.perform(get("/boom"))
                .andExpect(status().isIAmATeapot())
                .andExpect(jsonPath("$.code").value("BAD_REQUEST"));
    }

    @Test
    void anApiExceptionWrappedInAnotherExceptionStillKeepsItsStatusAndCode() throws Exception {
        thrown = () -> new RuntimeException("outer", new IllegalStateException("middle",
                ApiException.conflict("X_CODE", "wrapped")));

        mvc.perform(get("/boom"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("X_CODE"));
    }

    @Test
    void aWrappedOptimisticLockFailureAnswersConflictWithConcurrentUpdate() throws Exception {
        thrown = () -> new RuntimeException("outer", new OptimisticLockingFailureException("version mismatch"));

        mvc.perform(get("/boom"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CONCURRENT_UPDATE"));
    }

    @Test
    void aWrappedPessimisticLockFailureAnswersConflictWithTryAgain() throws Exception {
        thrown = () -> new RuntimeException("outer", new PessimisticLockingFailureException("lock wait timeout"));

        mvc.perform(get("/boom"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("TRY_AGAIN"));
    }

    @Test
    void aWrappedUnrelatedCauseStillAnswers500WithoutLeakingIt() throws Exception {
        thrown = () -> new RuntimeException("outer-secret", new IllegalStateException("inner-secret"));

        String body = mvc.perform(get("/boom"))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value("INTERNAL_ERROR"))
                .andReturn().getResponse().getContentAsString();

        org.assertj.core.api.Assertions.assertThat(body).doesNotContain("outer-secret").doesNotContain("inner-secret");
    }

    @Test
    void aWrappedBrokenPipeAnswers500InternalErrorAndLogsAWarningNotAnError(
            org.springframework.boot.test.system.CapturedOutput output) throws Exception {
        thrown = () -> new RuntimeException("write failed", new java.io.IOException("Broken pipe"));

        mvc.perform(get("/boom"))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value("INTERNAL_ERROR"));

        assertWarnedNotErrored(output);
    }

    @Test
    void aDatabaseConnectionLostMidTransactionAnswers500InternalErrorAndLogsAWarningNotAnError(
            org.springframework.boot.test.system.CapturedOutput output) throws Exception {
        thrown = () -> new org.springframework.transaction.CannotCreateTransactionException("x",
                new org.postgresql.util.PSQLException("I/O error",
                        org.postgresql.util.PSQLState.CONNECTION_FAILURE, new java.io.EOFException()));

        mvc.perform(get("/boom"))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value("INTERNAL_ERROR"));

        assertWarnedNotErrored(output);
    }

    private static void assertWarnedNotErrored(org.springframework.boot.test.system.CapturedOutput output) {
        org.assertj.core.api.Assertions.assertThat(output.getAll())
                .doesNotContain("Unhandled exception")
                .doesNotContain("ERROR");
        long warnLines = output.getAll().lines().filter(l -> l.contains("WARN")
                && l.contains("possibly client disconnect")).count();
        org.assertj.core.api.Assertions.assertThat(warnLines).isEqualTo(1);
    }

    @RestController
    static class ThrowingController {

        @GetMapping("/needs-param")
        String needsParam(@org.springframework.web.bind.annotation.RequestParam String name) {
            return name;
        }

        @GetMapping("/boom")
        String boom() {
            throw thrown.get();
        }
    }
}
