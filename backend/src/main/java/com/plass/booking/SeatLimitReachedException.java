package com.plass.booking;

import com.plass.common.ApiException;
import org.springframework.http.HttpStatus;

/** 409 SEAT_LIMIT_REACHED: confirmed seats plus the requested ones exceed the per-event limit. */
public class SeatLimitReachedException extends ApiException {

    public static final String CODE = "SEAT_LIMIT_REACHED";

    private final int limit;
    private final int remaining;

    public SeatLimitReachedException(int limit, int remaining) {
        super(HttpStatus.CONFLICT, CODE,
                "You can have at most " + limit + " seats per event. You can still add " + remaining + ".");
        this.limit = limit;
        this.remaining = remaining;
    }

    public int getLimit() {
        return limit;
    }

    public int getRemaining() {
        return remaining;
    }
}
