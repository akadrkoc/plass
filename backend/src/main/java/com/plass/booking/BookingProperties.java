package com.plass.booking;

import java.time.Duration;

import jakarta.validation.constraints.Positive;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties(prefix = "app.booking")
public record BookingProperties(Duration holdDuration, int maxSeatsPerBooking, Duration cancellationCutoff,
        @Positive int maxActiveHoldsPerUser, @Positive int maxSeatsPerUserPerEvent) {

    private static final Logger log = LoggerFactory.getLogger(BookingProperties.class);

    public BookingProperties {
        // Not fatal: a request above the per-event limit is simply answered with SEAT_LIMIT_REACHED.
        if (maxSeatsPerBooking > maxSeatsPerUserPerEvent && maxSeatsPerUserPerEvent > 0) {
            log.warn("app.booking.max-seats-per-booking ({}) is above max-seats-per-user-per-event ({}): "
                    + "large requests can never succeed", maxSeatsPerBooking, maxSeatsPerUserPerEvent);
        }
    }
}
