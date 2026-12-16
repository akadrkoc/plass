package com.plass.booking;

import java.math.BigDecimal;
import java.time.LocalDate;

/** One day's confirmed ticket count and revenue, as returned by the dashboard aggregate query. */
public interface DailySalesRow {

    LocalDate getDay();

    long getTickets();

    BigDecimal getRevenue();
}
