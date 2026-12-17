package com.plass.booking;

import java.time.Duration;

import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties(prefix = "app.booking")
public record BookingProperties(@NotNull Duration holdDuration, @Positive int maxSeatsPerBooking,
        @NotNull Duration cancellationCutoff,
        @Positive int maxActiveHoldsPerUser, @Positive int maxSeatsPerUserPerEvent) {

    private static final Logger log = LoggerFactory.getLogger(BookingProperties.class);

    /** Matches the cap on seatIds in HoldSeatsRequest. */
    private static final int REQUEST_SEAT_CAP = 100;

    public BookingProperties {
        if (maxSeatsPerBooking > REQUEST_SEAT_CAP) {
            log.warn("app.booking.max-seats-per-booking ({}) is above the request cap of {} seat ids: "
                    + "the extra seats can never be requested", maxSeatsPerBooking, REQUEST_SEAT_CAP);
        }
        // Not fatal: a request above the per-event limit is simply answered with SEAT_LIMIT_REACHED.
        if (maxSeatsPerBooking > maxSeatsPerUserPerEvent && maxSeatsPerUserPerEvent > 0) {
            log.warn("app.booking.max-seats-per-booking ({}) is above max-seats-per-user-per-event ({}): "
                    + "large requests can never succeed", maxSeatsPerBooking, maxSeatsPerUserPerEvent);
        }
    }

    // A zero or negative hold would expire every booking at once. Null is reported by @NotNull.
    @AssertTrue(message = "app.booking.hold-duration must be positive")
    boolean isHoldDurationPositive() {
        return holdDuration == null || holdDuration.isPositive();
    }

    // A negative cutoff would allow cancels after the event started. Zero is allowed.
    @AssertTrue(message = "app.booking.cancellation-cutoff must not be negative")
    boolean isCancellationCutoffNotNegative() {
        return cancellationCutoff == null || !cancellationCutoff.isNegative();
    }
}
