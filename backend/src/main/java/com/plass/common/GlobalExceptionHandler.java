package com.plass.common;

import java.util.LinkedHashMap;
import java.util.Map;

import com.plass.booking.HoldLimitReachedException;
import com.plass.booking.SeatLimitReachedException;
import com.plass.booking.SeatsUnavailableException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

/**
 * Turns exceptions into RFC 9457 "problem detail" responses, e.g.
 * {@code {"status":409,"title":"Conflict","detail":"...","code":"SEATS_UNAVAILABLE"}}.
 */
@RestControllerAdvice
public class GlobalExceptionHandler extends ResponseEntityExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(ApiException.class)
    ResponseEntity<ProblemDetail> handleApiException(ApiException ex) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(ex.getStatus(), ex.getMessage());
        problem.setTitle(ex.getStatus().getReasonPhrase());
        problem.setProperty("code", ex.getCode());
        if (ex instanceof SeatsUnavailableException seatsEx) {
            problem.setProperty("seats", seatsEx.getSeatLabels());
        }
        if (ex instanceof HoldLimitReachedException holdEx) {
            problem.setProperty("limit", holdEx.getLimit());
        }
        if (ex instanceof SeatLimitReachedException limitEx) {
            problem.setProperty("limit", limitEx.getLimit());
            problem.setProperty("remaining", limitEx.getRemaining());
        }
        ResponseEntity.BodyBuilder response = ResponseEntity.status(ex.getStatus());
        if (ex instanceof RateLimitedException rateEx) {
            problem.setProperty("retryAfterSeconds", rateEx.getRetryAfterSeconds());
            response.header(HttpHeaders.RETRY_AFTER, String.valueOf(rateEx.getRetryAfterSeconds()));
        }
        return response.body(problem);
    }

    /** Last line of defence when two transactions update the same row at the same time. */
    @ExceptionHandler(OptimisticLockingFailureException.class)
    ResponseEntity<ProblemDetail> handleOptimisticLock(OptimisticLockingFailureException ex) {
        log.info("Optimistic lock conflict: {}", ex.getMessage());
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT,
                "This record was changed by another request. Please refresh and try again.");
        problem.setTitle(HttpStatus.CONFLICT.getReasonPhrase());
        problem.setProperty("code", "CONCURRENT_UPDATE");
        return ResponseEntity.status(HttpStatus.CONFLICT).body(problem);
    }

    /** A row lock was not granted within app.db.lock-timeout, or we lost a deadlock: safe to retry. */
    @ExceptionHandler(PessimisticLockingFailureException.class)
    ResponseEntity<ProblemDetail> handlePessimisticLock(PessimisticLockingFailureException ex) {
        log.warn("Pessimistic lock failure: {}", ex.getMessage());
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT,
                "This is being updated by another request right now. Please try again in a moment.");
        problem.setTitle(HttpStatus.CONFLICT.getReasonPhrase());
        problem.setProperty("code", "TRY_AGAIN");
        return ResponseEntity.status(HttpStatus.CONFLICT).body(problem);
    }

    @Override
    protected ResponseEntity<Object> handleMethodArgumentNotValid(MethodArgumentNotValidException ex,
            HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        Map<String, String> errors = new LinkedHashMap<>();
        // The constraint that failed per field (e.g. "NotBlank", "Size"), so clients can show the
        // error in their own language instead of the English default message.
        Map<String, String> errorCodes = new LinkedHashMap<>();
        ex.getBindingResult().getFieldErrors().forEach(error -> {
            if (errors.putIfAbsent(error.getField(), error.getDefaultMessage()) == null) {
                errorCodes.put(error.getField(), error.getCode());
            }
        });

        ProblemDetail problem = ex.getBody();
        problem.setDetail("Some fields are invalid.");
        problem.setProperty("code", "VALIDATION_FAILED");
        problem.setProperty("errors", errors);
        problem.setProperty("errorCodes", errorCodes);
        return handleExceptionInternal(ex, problem, headers, status, request);
    }
}
