package com.plass.booking;

import java.util.List;

import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

public record HoldSeatsRequest(
        @NotNull Long eventId,
        // Only bounds the payload; the real limit is app.booking.max-seats-per-booking (TOO_MANY_SEATS).
        @NotEmpty @Size(max = 100) List<@NotNull Long> seatIds) {
}
