package com.plass.booking;

/** Public booking limits, in seconds so each client formats durations for its own language. */
public record BookingRulesResponse(int maxSeatsPerBooking, int maxSeatsPerUserPerEvent,
        long holdDurationSeconds, long cancellationCutoffSeconds) {

    public static BookingRulesResponse from(BookingProperties p) {
        return new BookingRulesResponse(p.maxSeatsPerBooking(), p.maxSeatsPerUserPerEvent(),
                p.holdDuration().toSeconds(), p.cancellationCutoff().toSeconds());
    }
}
