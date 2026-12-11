package com.plass.booking;

import com.plass.common.ApiException;
import org.springframework.http.HttpStatus;

/** 409 HOLD_LIMIT_REACHED: the user already holds seats on the maximum number of other events. */
public class HoldLimitReachedException extends ApiException {

    public static final String CODE = "HOLD_LIMIT_REACHED";

    private final int limit;

    public HoldLimitReachedException(int limit) {
        super(HttpStatus.CONFLICT, CODE,
                "You can hold seats for at most " + limit + " events at the same time. Pay for or release one first.");
        this.limit = limit;
    }

    public int getLimit() {
        return limit;
    }
}
