package com.plass.common;

import java.util.LinkedHashMap;
import java.util.Map;

import com.plass.booking.HoldLimitReachedException;
import com.plass.booking.SeatLimitReachedException;
import com.plass.booking.SeatsUnavailableException;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.TypeMismatchException;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.web.ErrorResponse;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;
import org.springframework.web.util.DisconnectedClientHelper;

/**
 * Turns exceptions into RFC 9457 "problem detail" responses, e.g.
 * {@code {"status":409,"title":"Conflict","detail":"...","code":"SEATS_UNAVAILABLE"}}.
 * <p>
 * Known gap: errors raised before the DispatcherServlet (e.g. in a servlet filter or the container) go
 * through Boot's {@code /error} and have no {@code code}.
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

    /**
     * Anything unexpected: a generic 500 with a stable code. The exception goes to the log only, never
     * to the client. Exceptions that have their own handler never reach this method (Spring picks the
     * closest match, but only on the exception itself, so wrapped causes are unwrapped here), and security
     * exceptions are passed on untouched.
     */
    @ExceptionHandler(Exception.class)
    @Nullable ResponseEntity<Object> handleUnexpected(Exception ex, WebRequest request) throws Exception {
        // Security exceptions belong to the security filter chain (401 vs 403 depends on who is asking),
        // whose entry point and denied handler write the same problem+json with their own codes.
        if (ex instanceof AccessDeniedException || ex instanceof AuthenticationException) {
            throw ex;
        }
        // The helper also matches a DB failure wrapped in a transaction exception (EOFException in the
        // cause chain), so never return null here: that would be a 200 with an empty body. Only skip the
        // ERROR log; the base class writes nothing when the response is already committed (real disconnect).
        boolean disconnected = DisconnectedClientHelper.isClientDisconnectedException(ex);
        // The catch-all stops Spring from looking at causes, so do it here for the handlers above.
        Throwable cause = ex.getCause();
        for (int depth = 0; cause != null && depth < 10; depth++, cause = cause.getCause()) {
            if (cause instanceof ApiException apiEx) {
                return asObject(handleApiException(apiEx));
            }
            if (cause instanceof OptimisticLockingFailureException lockEx) {
                return asObject(handleOptimisticLock(lockEx));
            }
            if (cause instanceof PessimisticLockingFailureException lockEx) {
                return asObject(handlePessimisticLock(lockEx));
            }
        }
        // Defensive fallback: ErrorResponse types (e.g. ResponseStatusException) normally reach the base
        // class handler; if one gets here, keep its own status and body.
        if (ex instanceof ErrorResponse errorResponse) {
            return handleExceptionInternal(ex, null, errorResponse.getHeaders(), errorResponse.getStatusCode(),
                    request);
        }
        if (disconnected) {
            log.warn("Request failed, possibly client disconnect: {} (cause: {})", ex.toString(),
                    NestedExceptionUtils.getMostSpecificCause(ex).toString());
        } else {
            log.error("Unhandled exception", ex);
        }
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.INTERNAL_SERVER_ERROR,
                "Something went wrong. Please try again later.");
        problem.setTitle(HttpStatus.INTERNAL_SERVER_ERROR.getReasonPhrase());
        problem.setProperty("code", "INTERNAL_ERROR");
        return handleExceptionInternal(ex, problem, new HttpHeaders(), HttpStatus.INTERNAL_SERVER_ERROR, request);
    }

    private static ResponseEntity<Object> asObject(ResponseEntity<ProblemDetail> response) {
        return ResponseEntity.status(response.getStatusCode()).headers(response.getHeaders())
                .body(response.getBody());
    }

    /** Gives every framework-generated problem a {@code code}, without touching one that is already set. */
    @Override
    protected ResponseEntity<Object> handleExceptionInternal(Exception ex, @Nullable Object body,
            HttpHeaders headers, HttpStatusCode statusCode, WebRequest request) {
        Object resolved = body;
        if (resolved == null && ex instanceof ErrorResponse errorResponse) {
            resolved = errorResponse.updateAndGetBody(getMessageSource(), LocaleContextHolder.getLocale());
        }
        if (resolved instanceof ProblemDetail problem
                && (problem.getProperties() == null || !problem.getProperties().containsKey("code"))) {
            problem.setProperty("code", defaultCode(ex, statusCode));
        }
        return super.handleExceptionInternal(ex, resolved, headers, statusCode, request);
    }

    /** Explicit names, so a Spring upgrade can never change a code the frontend switches on. */
    private static String defaultCode(Exception ex, HttpStatusCode statusCode) {
        if (ex instanceof HttpMessageNotReadableException || ex instanceof TypeMismatchException) {
            return "MALFORMED_REQUEST";
        }
        return switch (statusCode.value()) {
            case 400 -> "BAD_REQUEST";
            case 401 -> "UNAUTHORIZED";
            case 403 -> "FORBIDDEN";
            case 404 -> "NOT_FOUND";
            case 405 -> "METHOD_NOT_ALLOWED";
            case 406 -> "NOT_ACCEPTABLE";
            case 409 -> "CONFLICT";
            case 413 -> "PAYLOAD_TOO_LARGE";
            case 415 -> "UNSUPPORTED_MEDIA_TYPE";
            case 429 -> "TOO_MANY_REQUESTS";
            case 503 -> "SERVICE_UNAVAILABLE";
            default -> statusCode.is4xxClientError() ? "BAD_REQUEST" : "INTERNAL_ERROR";
        };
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
