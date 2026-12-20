package com.plass.booking;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.stream.Collectors;

import com.plass.event.Event;
import com.plass.event.SeatStatus;
import com.plass.support.IntegrationTest;
import com.plass.user.User;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Per-user limits on holds: at most 3 active holds (one per event, a new hold on the same event replaces
 * the old one) and at most 6 seats per event counting confirmed seats plus the new hold.
 * The test venue has 12 seats per event (A1-A4, B1-B4, C1-C4).
 */
class BookingLimitsTest extends IntegrationTest {

    /**
     * Real time, frozen: the clock is moved forward from it in the tests. JWTs are checked against the
     * system clock, so the MutableClock must not be set to a fixed date in the past.
     */
    private final Instant T0 = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);

    @Autowired
    private MockMvc mvc;

    @Autowired
    private BookingService bookingService;

    @Autowired
    private BookingExpiryJob expiryJob;

    @Autowired
    private JdbcTemplate jdbc;

    // ---- seats per event ----

    @Test
    void fourConfirmedSeatsPlusTwoNewOnesIsExactlyTheLimitAndAllowed() throws Exception {
        User user = data.user();
        Event event = data.upcomingEvent();
        confirm(user, event, "A1", "A2", "A3", "A4");

        holdApi(user, event, "B1", "B2").andExpect(status().isCreated());

        assertThat(statusOf(event, "B1")).isEqualTo(SeatStatus.HELD);
        assertThat(statusOf(event, "B2")).isEqualTo(SeatStatus.HELD);
    }

    @Test
    void fourConfirmedSeatsPlusThreeNewOnesIsRefusedAndSaysHowManyAreLeft() throws Exception {
        User user = data.user();
        Event event = data.upcomingEvent();
        confirm(user, event, "A1", "A2", "A3", "A4");

        holdApi(user, event, "B1", "B2", "B3")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SEAT_LIMIT_REACHED"))
                .andExpect(jsonPath("$.limit").value(6))
                .andExpect(jsonPath("$.remaining").value(2));

        assertThat(statusOf(event, "B1")).isEqualTo(SeatStatus.AVAILABLE);
    }

    @Test
    void withSixConfirmedSeatsNoMoreCanBeHeldOnThatEvent() throws Exception {
        User user = data.user();
        Event event = data.upcomingEvent();
        confirm(user, event, "A1", "A2", "A3", "A4", "B1", "B2");

        holdApi(user, event, "C1")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SEAT_LIMIT_REACHED"))
                .andExpect(jsonPath("$.remaining").value(0));
    }

    @Test
    void confirmedSeatsOfTwoSeparateBookingsOnOneEventBothCount() throws Exception {
        User user = data.user();
        Event event = data.upcomingEvent();
        confirm(user, event, "A1", "A2", "A3");
        confirm(user, event, "B1", "B2");

        holdApi(user, event, "C1", "C2")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SEAT_LIMIT_REACHED"))
                .andExpect(jsonPath("$.remaining").value(1));
    }

    @Test
    void confirmedSeatsOnAnotherEventDoNotCount() throws Exception {
        User user = data.user();
        Event other = data.upcomingEvent();
        Event event = data.upcomingEvent();
        confirm(user, other, "A1", "A2", "A3", "A4", "B1", "B2");

        holdApi(user, event, "A1", "A2", "A3", "A4", "B1", "B2").andExpect(status().isCreated());
    }

    @Test
    void anotherUsersConfirmedSeatsDoNotCount() throws Exception {
        Event event = data.upcomingEvent();
        confirm(data.user(), event, "A1", "A2", "A3", "A4", "B1");

        holdApi(data.user(), event, "C1", "C2", "C3", "C4").andExpect(status().isCreated());
    }

    @Test
    void aSixSeatHoldCanBeReplacedByADifferentSixSeatHold() throws Exception {
        User user = data.user();
        Event event = data.upcomingEvent();
        BookingResponse first = hold(user, event, "A1", "A2", "A3", "A4", "B1", "B2");

        holdApi(user, event, "B3", "B4", "C1", "C2", "C3", "C4").andExpect(status().isCreated());

        assertThat(bookingService.findMyBooking(user.getId(), first.id()).status()).isEqualTo(BookingStatus.CANCELLED);
        assertThat(statusOf(event, "A1")).isEqualTo(SeatStatus.AVAILABLE);
        assertThat(statusOf(event, "C4")).isEqualTo(SeatStatus.HELD);
        assertThat(countBookings(user, event, "PENDING")).isEqualTo(1);
    }

    @Test
    void cancelledBookingsDoNotCountTowardsTheSeatLimit() throws Exception {
        User user = data.user();
        Event event = data.upcomingEvent();
        BookingResponse paid = confirm(user, event, "A1", "A2", "A3", "A4", "B1", "B2");
        bookingService.cancel(user.getId(), paid.id());

        holdApi(user, event, "C1", "C2", "C3", "C4", "B3", "B4").andExpect(status().isCreated());
    }

    @Test
    void expiredHoldsDoNotCountTowardsTheSeatLimit() throws Exception {
        User user = data.user();
        Event event = data.upcomingEvent();
        BookingResponse expired = hold(user, event, "A1", "A2", "A3", "A4", "B1");
        clock.advance(Duration.ofMinutes(11));
        expiryJob.expireOverdueHolds();
        assertThat(bookingService.findMyBooking(user.getId(), expired.id()).status()).isEqualTo(BookingStatus.EXPIRED);

        holdApi(user, event, "C1", "C2", "C3", "C4", "B3", "B4").andExpect(status().isCreated());
    }

    // ---- active holds across events ----

    @Test
    void aFourthEventIsRefusedWhileThreeHoldsAreActive() throws Exception {
        User user = data.user();
        holdOnNewEvents(user, 3);

        holdApi(user, data.upcomingEvent(), "A1")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("HOLD_LIMIT_REACHED"))
                .andExpect(jsonPath("$.limit").value(3));
    }

    @Test
    void withThreeActiveHoldsANewHoldOnOneOfThoseEventsReplacesIt() throws Exception {
        User user = data.user();
        List<Event> events = holdOnNewEvents(user, 3);

        holdApi(user, events.get(1), "B1").andExpect(status().isCreated());

        assertThat(statusOf(events.get(1), "A1")).isEqualTo(SeatStatus.AVAILABLE);
        assertThat(statusOf(events.get(1), "B1")).isEqualTo(SeatStatus.HELD);
        assertThat(activeHolds(user)).isEqualTo(3);
    }

    @Test
    void anotherUserIsNotAffectedByTheHoldLimitOfThisUser() throws Exception {
        holdOnNewEvents(data.user(), 3);

        holdApi(data.user(), data.upcomingEvent(), "A1").andExpect(status().isCreated());
    }

    @Test
    void aHoldThatReachesItsExpiryInstantNoLongerCountsTowardsTheHoldLimit() throws Exception {
        User user = data.user();
        clock.set(T0);
        holdOnNewEvents(user, 3); // all expire at T0 + 10 min, none swept yet

        clock.set(T0.plus(Duration.ofMinutes(10)));

        holdApi(user, data.upcomingEvent(), "A1").andExpect(status().isCreated());
    }

    @Test
    void aHoldOneMillisecondBeforeItsExpiryInstantStillCountsTowardsTheHoldLimit() throws Exception {
        User user = data.user();
        clock.set(T0);
        holdOnNewEvents(user, 3);

        clock.set(T0.plus(Duration.ofMinutes(10)).minusMillis(1));

        holdApi(user, data.upcomingEvent(), "A1")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("HOLD_LIMIT_REACHED"));
    }

    @Test
    void aHoldOnAnEventThatHasAlreadyStartedDoesNotCountTowardsTheHoldLimit() throws Exception {
        User user = data.user();
        clock.set(T0);
        Event startsSoon = data.eventStartingIn(Duration.ofMinutes(5));
        BookingResponse soon = hold(user, startsSoon, "A1"); // expires at T0 + 10 min, after the event starts
        holdOnNewEvents(user, 2);

        clock.set(T0.plus(Duration.ofMinutes(6))); // the event has started, the hold has not expired
        assertThat(bookingService.findMyBooking(user.getId(), soon.id()).status()).isEqualTo(BookingStatus.PENDING);

        holdApi(user, data.upcomingEvent(), "A1").andExpect(status().isCreated());
    }

    @Test
    void expiredAndCancelledHoldsDoNotCountTowardsTheHoldLimit() throws Exception {
        User user = data.user();
        holdOnNewEvents(user, 3);
        BookingResponse toCancel = bookingService.findMyBookings(user.getId(), 0, 20).content().getFirst();
        bookingService.cancel(user.getId(), toCancel.id());
        clock.advance(Duration.ofMinutes(11));
        expiryJob.expireOverdueHolds();

        holdApi(user, data.upcomingEvent(), "A1").andExpect(status().isCreated());
    }

    @Test
    void confirmedBookingsDoNotCountAsActiveHolds() throws Exception {
        User user = data.user();
        for (int i = 0; i < 3; i++) {
            confirm(user, data.upcomingEvent(), "A1");
        }

        holdApi(user, data.upcomingEvent(), "A1").andExpect(status().isCreated());
    }

    // ---- a rejected hold changes nothing ----

    @Test
    void aHoldRefusedByTheSeatLimitLeavesThePreviousHoldPendingWithItsSeatsHeld() throws Exception {
        User user = data.user();
        Event event = data.upcomingEvent();
        confirm(user, event, "A1", "A2", "A3", "A4");
        BookingResponse previous = hold(user, event, "B1", "B2");

        holdApi(user, event, "C1", "C2", "C3").andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SEAT_LIMIT_REACHED"));

        assertThat(bookingService.findMyBooking(user.getId(), previous.id()).status()).isEqualTo(BookingStatus.PENDING);
        assertThat(statusOf(event, "B1")).isEqualTo(SeatStatus.HELD);
        assertThat(statusOf(event, "B2")).isEqualTo(SeatStatus.HELD);
        assertThat(statusOf(event, "C1")).isEqualTo(SeatStatus.AVAILABLE);
    }

    @Test
    void aHoldRefusedByTheHoldLimitLeavesTheOtherHoldsPending() throws Exception {
        User user = data.user();
        List<Event> events = holdOnNewEvents(user, 3);

        holdApi(user, data.upcomingEvent(), "B1").andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("HOLD_LIMIT_REACHED"));

        assertThat(activeHolds(user)).isEqualTo(3);
        for (Event event : events) {
            assertThat(statusOf(event, "A1")).isEqualTo(SeatStatus.HELD);
        }
    }

    @Test
    void aHoldRefusedBecauseASeatIsTakenLeavesThePreviousHoldPendingWithItsSeatsHeld() throws Exception {
        User user = data.user();
        Event event = data.upcomingEvent();
        BookingResponse previous = hold(user, event, "A1");
        hold(data.user(), event, "B1");

        holdApi(user, event, "B1", "B2").andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SEATS_UNAVAILABLE"));

        assertThat(bookingService.findMyBooking(user.getId(), previous.id()).status()).isEqualTo(BookingStatus.PENDING);
        assertThat(statusOf(event, "A1")).isEqualTo(SeatStatus.HELD);
        assertThat(statusOf(event, "B2")).isEqualTo(SeatStatus.AVAILABLE);
    }

    // ---- helpers ----

    private List<Event> holdOnNewEvents(User user, int count) {
        List<Event> events = new java.util.ArrayList<>();
        for (int i = 0; i < count; i++) {
            Event event = data.upcomingEvent();
            hold(user, event, "A1");
            events.add(event);
        }
        return events;
    }

    private BookingResponse hold(User user, Event event, String... labels) {
        return bookingService.holdSeats(user.getId(), new HoldSeatsRequest(event.getId(), data.seatIds(event, labels)));
    }

    private BookingResponse confirm(User user, Event event, String... labels) {
        return bookingService.pay(user.getId(), hold(user, event, labels).id());
    }

    private ResultActions holdApi(User user, Event event, String... labels) throws Exception {
        String seatIds = data.seatIds(event, labels).stream().map(String::valueOf).collect(Collectors.joining(","));
        return mvc.perform(post("/api/bookings")
                .header(HttpHeaders.AUTHORIZATION, data.bearerToken(user))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"eventId\": %d, \"seatIds\": [%s]}".formatted(event.getId(), seatIds)));
    }

    private SeatStatus statusOf(Event event, String label) {
        return data.seatsOf(event).stream().filter(seat -> seat.label().equals(label))
                .findFirst().orElseThrow().getStatus();
    }

    private int countBookings(User user, Event event, String status) {
        return jdbc.queryForObject("select count(*) from bookings where user_id = ? and event_id = ? and status = ?",
                Integer.class, user.getId(), event.getId(), status);
    }

    private int activeHolds(User user) {
        return jdbc.queryForObject(
                "select count(*) from bookings where user_id = ? and status = 'PENDING' and expires_at > ?",
                Integer.class, user.getId(), java.sql.Timestamp.from(Instant.now(clock)));
    }
}
