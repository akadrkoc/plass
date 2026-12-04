package com.plass.common;

import java.util.function.Supplier;
import java.util.stream.Stream;

import jakarta.persistence.OptimisticLockException;

import org.junit.jupiter.api.BeforeEach;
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

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** The stable error codes clients switch on when the database reports a lock problem (no Docker needed). */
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

    @RestController
    static class ThrowingController {

        @GetMapping("/boom")
        String boom() {
            throw thrown.get();
        }
    }
}
