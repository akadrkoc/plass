package com.plass.event;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.time.Clock;
import java.time.Instant;

import jakarta.validation.Constraint;
import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorContext;
import jakarta.validation.Payload;

/**
 * Like {@code jakarta.validation.constraints.Future}, but checked against the injected {@link Clock}
 * instead of the system clock. The name is deliberately the same: Bean Validation reports the
 * annotation's simple name as the error code ("Future"), which the frontend already translates.
 */
@Documented
@Constraint(validatedBy = Future.Validator.class)
@Target({ElementType.FIELD, ElementType.PARAMETER, ElementType.RECORD_COMPONENT})
@Retention(RetentionPolicy.RUNTIME)
public @interface Future {

    String message() default "must be a date in the future";

    Class<?>[] groups() default {};

    Class<? extends Payload>[] payload() default {};

    /** Spring's validator factory autowires constructor arguments of constraint validators. */
    class Validator implements ConstraintValidator<Future, Instant> {

        private final Clock clock;

        public Validator(Clock clock) {
            this.clock = clock;
        }

        @Override
        public boolean isValid(Instant value, ConstraintValidatorContext context) {
            return value == null || value.isAfter(Instant.now(clock));
        }
    }
}
