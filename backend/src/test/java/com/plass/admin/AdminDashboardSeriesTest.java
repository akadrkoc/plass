package com.plass.admin;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.jayway.jsonpath.JsonPath;
import com.plass.booking.Booking;
import com.plass.booking.BookingRepository;
import com.plass.event.Event;
import com.plass.event.Seat;
import com.plass.event.SeatRepository;
import com.plass.support.IntegrationTest;
import com.plass.user.User;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * The 14-day sales series of the dashboard, from the native grouped query on real rows. The event has
 * 3 x 4 seats: row A costs 300, row B 200, row C 100. Every test uses its own calendar window (a
 * different month or year, far from any other test's data), because the database is shared and the
 * series counts every confirmed booking in the window.
 */
class AdminDashboardSeriesTest extends IntegrationTest {

    private record Day(long tickets, BigDecimal revenue) {
    }

    @Autowired
    private MockMvc mvc;

    @Autowired
    private BookingRepository bookingRepository;

    @Autowired
    private SeatRepository seatRepository;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private TransactionTemplate tx;

    private final List<Long> createdBookings = new java.util.concurrent.CopyOnWriteArrayList<>();

    /** Removes only this test's bookings (items cascade, seats are released first): their far-future confirmed_at would top every later dashboard's recent list. */
    @AfterEach
    void removeOwnBookings() {
        for (Long id : createdBookings) {
            jdbc.update("update seats set status = 'AVAILABLE', version = version + 1 "
                    + "where id in (select seat_id from booking_items where booking_id = ?)", id);
            assertThat(jdbc.update("delete from bookings where id = ?", id)).isEqualTo(1);
        }
        createdBookings.clear();
    }

    @Test
    void aLateEveningSaleInWinterLandsOnTheNextOsloDay() throws Exception {
        Event event = data.upcomingEvent();
        String admin = data.bearerToken(data.admin());
        // Winter, Oslo = UTC+1: midnight Oslo is 23:00Z.
        confirmed(event, "2040-01-10T22:59:59Z", "A1");   // 23:59:59 on Jan 10
        confirmed(event, "2040-01-10T23:00:00Z", "A2");   // 00:00:00 on Jan 11
        confirmed(event, "2040-01-10T23:30:00Z", "B1");   // 00:30 on Jan 11
        clock.set(Instant.parse("2040-01-20T12:00:00Z"));

        Map<LocalDate, Day> series = series(admin, LocalDate.parse("2040-01-07"));

        assertThat(series.get(LocalDate.parse("2040-01-10"))).isEqualTo(day(1, "300"));
        assertThat(series.get(LocalDate.parse("2040-01-11"))).isEqualTo(day(2, "500"));
    }

    @Test
    void aLateEveningSaleInSummerLandsOnTheNextOsloDay() throws Exception {
        Event event = data.upcomingEvent();
        String admin = data.bearerToken(data.admin());
        // Summer, Oslo = UTC+2: midnight Oslo is 22:00Z, so 23:30Z is already the next day.
        confirmed(event, "2040-07-10T21:59:59Z", "A1");   // 23:59:59 on Jul 10
        confirmed(event, "2040-07-10T22:00:00Z", "A2");   // 00:00:00 on Jul 11
        confirmed(event, "2040-07-10T23:30:00Z", "B1");   // 01:30 on Jul 11
        clock.set(Instant.parse("2040-07-20T12:00:00Z"));

        Map<LocalDate, Day> series = series(admin, LocalDate.parse("2040-07-07"));

        assertThat(series.get(LocalDate.parse("2040-07-10"))).isEqualTo(day(1, "300"));
        assertThat(series.get(LocalDate.parse("2040-07-11"))).isEqualTo(day(2, "500"));
    }

    @Test
    void aSaleJustBeforeTheFirstOsloDayIsLeftOutAndOneExactlyAtItsStartIsCounted() throws Exception {
        Event event = data.upcomingEvent();
        String admin = data.bearerToken(data.admin());
        // Today is Jan 20, so the first day is Jan 7, which starts at 2042-01-06T23:00:00Z.
        confirmed(event, "2042-01-06T22:59:59.999Z", "A1");
        confirmed(event, "2042-01-06T23:00:00Z", "B1");
        clock.set(Instant.parse("2042-01-20T12:00:00Z"));

        Map<LocalDate, Day> series = series(admin, LocalDate.parse("2042-01-07"));

        assertThat(series.get(LocalDate.parse("2042-01-07"))).isEqualTo(day(1, "200"));
        assertThat(series.values().stream().mapToLong(Day::tickets).sum()).isEqualTo(1);
    }

    @Test
    void aBookingWithTwoSeatsCountsAsTwoTicketsAndAddsBothPrices() throws Exception {
        Event event = data.upcomingEvent();
        String admin = data.bearerToken(data.admin());
        confirmed(event, "2043-01-12T10:00:00Z", "A1", "B1", "C1");
        clock.set(Instant.parse("2043-01-20T12:00:00Z"));

        Map<LocalDate, Day> series = series(admin, LocalDate.parse("2043-01-07"));

        assertThat(series.get(LocalDate.parse("2043-01-12"))).isEqualTo(day(3, "600"));
    }

    @Test
    void cancelledAndPendingBookingsAreNotCounted() throws Exception {
        Event event = data.upcomingEvent();
        String admin = data.bearerToken(data.admin());
        confirmed(event, "2044-01-15T10:00:00Z", "A1");
        Instant at = Instant.parse("2044-01-15T11:00:00Z");
        // Cancelled keeps its confirmed_at; a pending one gets a confirmed_at by hand: status alone must exclude both.
        Booking cancelled = book(event, at, "A2");
        tx.executeWithoutResult(s -> bookingRepository.findById(cancelled.getId()).orElseThrow().cancel(at.plusSeconds(60)));
        Booking pending = hold(event, at, "A3");
        jdbc.update("update bookings set confirmed_at = ? where id = ?", java.sql.Timestamp.from(at), pending.getId());
        clock.set(Instant.parse("2044-01-20T12:00:00Z"));

        Map<LocalDate, Day> series = series(admin, LocalDate.parse("2044-01-07"));

        assertThat(series.get(LocalDate.parse("2044-01-15"))).isEqualTo(day(1, "300"));
    }

    @Test
    void daysWithoutSalesAreZeroAndTheSeriesHasFourteenConsecutiveDays() throws Exception {
        String admin = data.bearerToken(data.admin());
        clock.set(Instant.parse("2046-01-20T12:00:00Z"));

        Map<LocalDate, Day> series = series(admin, LocalDate.parse("2046-01-07"));

        assertThat(series).hasSize(14);
        assertThat(series.values()).containsOnly(day(0, "0"));
    }

    @Test
    void theSpringDstSwitchDayIsSplitAtOsloMidnightNotAtUtcMidnight() throws Exception {
        Event event = data.upcomingEvent();
        String admin = data.bearerToken(data.admin());
        // Oslo switches on Sunday 2040-03-25 at 01:00Z: before it Oslo is UTC+1, after it UTC+2.
        confirmed(event, "2040-03-24T22:59:59Z", "A1");   // 23:59:59 on Mar 24
        confirmed(event, "2040-03-24T23:00:00Z", "A2");   // 00:00:00 on Mar 25
        confirmed(event, "2040-03-25T21:59:59Z", "B1");   // 23:59:59 on Mar 25 (UTC+2)
        confirmed(event, "2040-03-25T22:00:00Z", "B2");   // 00:00:00 on Mar 26
        clock.set(Instant.parse("2040-03-28T12:00:00Z"));

        Map<LocalDate, Day> series = series(admin, LocalDate.parse("2040-03-15"));

        assertThat(series.get(LocalDate.parse("2040-03-24"))).isEqualTo(day(1, "300"));
        assertThat(series.get(LocalDate.parse("2040-03-25"))).isEqualTo(day(2, "500"));
        assertThat(series.get(LocalDate.parse("2040-03-26"))).isEqualTo(day(1, "200"));
    }

    @Test
    void theAutumnDstSwitchDayLastsTwentyFiveHours() throws Exception {
        Event event = data.upcomingEvent();
        String admin = data.bearerToken(data.admin());
        // Oslo switches on Sunday 2040-10-28 at 01:00Z, so Oct 28 runs from 22:00Z (Oct 27) to 23:00Z (Oct 28).
        confirmed(event, "2040-10-27T21:59:59Z", "A1");   // Oct 27
        confirmed(event, "2040-10-27T22:00:00Z", "A2");   // Oct 28 00:00 (UTC+2)
        confirmed(event, "2040-10-28T22:59:59Z", "B1");   // Oct 28 23:59:59 (UTC+1)
        confirmed(event, "2040-10-28T23:00:00Z", "B2");   // Oct 29 00:00
        clock.set(Instant.parse("2040-10-31T12:00:00Z"));

        Map<LocalDate, Day> series = series(admin, LocalDate.parse("2040-10-18"));

        assertThat(series.get(LocalDate.parse("2040-10-27"))).isEqualTo(day(1, "300"));
        assertThat(series.get(LocalDate.parse("2040-10-28"))).isEqualTo(day(2, "500"));
        assertThat(series.get(LocalDate.parse("2040-10-29"))).isEqualTo(day(1, "200"));
    }

    @Test
    void aWindowThatStartsOnTheSpringDstSwitchDayBeginsAtOsloMidnight() throws Exception {
        Event event = data.upcomingEvent();
        String admin = data.bearerToken(data.admin());
        // Today is Apr 13, so the first day is Sunday 2041-03-31 (the DST switch), which starts at 2041-03-30T23:00:00Z.
        confirmed(event, "2041-03-30T22:59:59Z", "A1");
        confirmed(event, "2041-03-30T23:00:00Z", "B1");
        clock.set(Instant.parse("2041-04-13T12:00:00Z"));

        Map<LocalDate, Day> series = series(admin, LocalDate.parse("2041-03-31"));

        assertThat(series.get(LocalDate.parse("2041-03-31"))).isEqualTo(day(1, "200"));
        assertThat(series.values().stream().mapToLong(Day::tickets).sum()).isEqualTo(1);
    }

    private static Day day(long tickets, String revenue) {
        return new Day(tickets, new BigDecimal(revenue).stripTrailingZeros());
    }

    /** Reads the series; checks it has 14 consecutive days starting at {@code firstDay}. */
    private Map<LocalDate, Day> series(String adminToken, LocalDate firstDay) throws Exception {
        String body = mvc.perform(get("/api/admin/dashboard").header(HttpHeaders.AUTHORIZATION, adminToken))
                .andReturn().getResponse().getContentAsString();
        List<Map<String, Object>> rows = JsonPath.read(body, "$.salesLast14Days");
        Map<LocalDate, Day> series = new LinkedHashMap<>();
        for (Map<String, Object> row : rows) {
            series.put(LocalDate.parse((String) row.get("date")),
                    new Day(((Number) row.get("tickets")).longValue(),
                            // BigDecimal equality includes the scale: normalise so 300.00 equals 300.
                            new BigDecimal(row.get("revenue").toString()).stripTrailingZeros()));
        }
        assertThat(series.keySet()).containsExactlyElementsOf(firstDay.datesUntil(firstDay.plusDays(14)).toList());
        return series;
    }

    private Booking hold(Event event, Instant at, String... labels) {
        return tx.execute(status -> {
            List<Seat> seats = seatRepository.findAllById(data.seatIds(event, labels));
            User user = data.user();
            Booking saved = bookingRepository.save(Booking.hold("T" + java.util.UUID.randomUUID().toString().replace("-", "").substring(0, 10),
                    user, event, seats, at.minusSeconds(60), java.time.Duration.ofMinutes(10)));
            createdBookings.add(saved.getId());
            return saved;
        });
    }

    private Booking book(Event event, Instant confirmedAt, String... labels) {
        Booking booking = hold(event, confirmedAt, labels);
        return tx.execute(status -> {
            Booking managed = bookingRepository.findById(booking.getId()).orElseThrow();
            managed.confirm("TEST-" + managed.getId(), confirmedAt);
            return managed;
        });
    }

    private void confirmed(Event event, String confirmedAt, String... labels) {
        book(event, Instant.parse(confirmedAt), labels);
    }
}
