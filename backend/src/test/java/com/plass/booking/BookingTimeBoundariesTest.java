package com.plass.booking;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;

import com.plass.common.ApiException;
import com.plass.event.Event;
import com.plass.payment.PaymentGateway;
import com.plass.support.IntegrationTest;
import com.plass.user.User;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * The exact instants where behaviour flips, with a frozen clock at millisecond precision:
 * a hold lasts until expiresAt (exclusive), a paid ticket can be cancelled strictly before
 * startsAt - 24h.
 */
class BookingTimeBoundariesTest extends IntegrationTest {

    private static final Duration ONE_MS = Duration.ofMillis(1);

    @Autowired
    private BookingService bookingService;

    @Autowired
    private BookingExpiryJob expiryJob;

    @Autowired
    private BookingProperties properties;

    @Autowired
    private JdbcTemplate jdbc;

    @MockitoSpyBean
    private PaymentGateway paymentGateway;

    private Instant start;

    @BeforeEach
    void freezeClock() {
        start = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        clock.set(start);
    }

    // --- paying a hold -------------------------------------------------------------------------------

    @Test
    void aHoldCanBePaidOneMillisecondBeforeItExpires() {
        User user = data.user();
        BookingResponse held = hold(user, data.upcomingEvent(), "A1");
        assertThat(held.expiresAt()).isEqualTo(start.plus(properties.holdDuration()));
        clock.set(held.expiresAt().minus(ONE_MS));

        BookingResponse paid = bookingService.pay(user.getId(), held.id());

        assertThat(paid.status()).isEqualTo(BookingStatus.CONFIRMED);
        verify(paymentGateway, times(1)).charge(eq(held.reference()), any());
    }

    @Test
    void aHoldCannotBePaidExactlyWhenItExpiresAndNothingIsCharged() {
        User user = data.user();
        BookingResponse held = hold(user, data.upcomingEvent(), "A1");
        clock.set(held.expiresAt());

        assertThatThrownBy(() -> bookingService.pay(user.getId(), held.id()))
                .isInstanceOfSatisfying(ApiException.class, ex -> assertThat(ex.getCode()).isEqualTo("HOLD_EXPIRED"));

        verify(paymentGateway, never()).charge(any(), any());
        verify(paymentGateway, never()).refund(any(), any());
        assertThat(statusOf(held.id())).isEqualTo("PENDING"); // only the expiry job changes it
    }

    // --- expiry job ----------------------------------------------------------------------------------

    @Test
    void aHoldOneMillisecondBeforeItExpiresIsNotOverdueAndCannotBeExpired() {
        Event event = data.upcomingEvent();
        BookingResponse held = hold(data.user(), event, "A1");
        clock.set(held.expiresAt().minus(ONE_MS));

        assertThat(bookingService.findOverdueHoldIds(Integer.MAX_VALUE)).doesNotContain(held.id());
        assertThat(bookingService.expireHold(held.id())).isFalse();

        assertThat(statusOf(held.id())).isEqualTo("PENDING");
        assertThat(seatStatus(event, "A1")).isEqualTo("HELD");
    }

    @Test
    void theExpiryJobReleasesAHoldExactlyWhenItExpires() {
        Event event = data.upcomingEvent();
        BookingResponse held = hold(data.user(), event, "A1");
        clock.set(held.expiresAt());
        assertThat(bookingService.findOverdueHoldIds(Integer.MAX_VALUE)).contains(held.id());

        runExpiryJob();

        assertThat(statusOf(held.id())).isEqualTo("EXPIRED");
        assertThat(seatStatus(event, "A1")).isEqualTo("AVAILABLE");
    }

    @Test
    void expiringAHoldDirectlyFollowsTheSameBoundary() {
        BookingResponse held = hold(data.user(), data.upcomingEvent(), "A1");

        clock.set(held.expiresAt().minus(ONE_MS));
        assertThat(bookingService.expireHold(held.id())).isFalse();

        clock.set(held.expiresAt());
        assertThat(bookingService.expireHold(held.id())).isTrue();
        assertThat(statusOf(held.id())).isEqualTo("EXPIRED");
    }

    @Test
    void aHoldCanBeCancelledOneMillisecondBeforeItExpiresButNotExactlyAtExpiry() {
        User user = data.user();
        Event event = data.upcomingEvent();
        BookingResponse early = hold(user, event, "A1");
        clock.set(early.expiresAt().minus(ONE_MS));
        assertThat(bookingService.cancel(user.getId(), early.id()).status()).isEqualTo(BookingStatus.CANCELLED);

        clock.set(start);
        BookingResponse late = hold(user, event, "A2");
        clock.set(late.expiresAt());
        assertThatThrownBy(() -> bookingService.cancel(user.getId(), late.id()))
                .isInstanceOfSatisfying(ApiException.class, ex -> assertThat(ex.getCode()).isEqualTo("NOT_CANCELLABLE"));
        assertThat(statusOf(late.id())).isEqualTo("PENDING");
    }

    // --- cancelling a paid ticket (cutoff = startsAt - 24h, strictly before) --------------------------

    @Test
    void aPaidTicketCanBeCancelledOneMillisecondBeforeTheCutoffAndIsRefunded() {
        User user = data.user();
        Event event = data.eventStartingIn(Duration.ofDays(3));
        BookingResponse paid = bookingService.pay(user.getId(), hold(user, event, "A1").id());
        Instant cutoff = event.getStartsAt().minus(properties.cancellationCutoff());
        assertThat(properties.cancellationCutoff()).isEqualTo(Duration.ofHours(24));
        clock.set(cutoff.minus(ONE_MS));
        assertThat(bookingService.findMyBooking(user.getId(), paid.id()).cancellable()).isTrue();

        BookingResponse cancelled = bookingService.cancel(user.getId(), paid.id());

        assertThat(cancelled.status()).isEqualTo(BookingStatus.CANCELLED);
        assertThat(seatStatus(event, "A1")).isEqualTo("AVAILABLE");
        verify(paymentGateway, times(1)).refund(eq(paymentReferenceOf(paid.id())), any());
        assertThat(jdbc.queryForList("select status || ':' || source from refund_requests where booking_id = ?",
                String.class, paid.id())).containsExactly("DONE:USER_CANCEL");
    }

    @Test
    void aPaidTicketCannotBeCancelledExactlyAtTheCutoffAndNothingIsRefunded() {
        User user = data.user();
        Event event = data.eventStartingIn(Duration.ofDays(3));
        BookingResponse paid = bookingService.pay(user.getId(), hold(user, event, "A1").id());
        clock.set(event.getStartsAt().minus(properties.cancellationCutoff()));
        assertThat(bookingService.findMyBooking(user.getId(), paid.id()).cancellable()).isFalse();

        assertThatThrownBy(() -> bookingService.cancel(user.getId(), paid.id()))
                .isInstanceOfSatisfying(ApiException.class, ex -> assertThat(ex.getCode()).isEqualTo("NOT_CANCELLABLE"));

        assertThat(statusOf(paid.id())).isEqualTo("CONFIRMED");
        assertThat(seatStatus(event, "A1")).isEqualTo("BOOKED");
        assertThat(jdbc.queryForObject("select count(*) from refund_requests where booking_id = ?", Integer.class,
                paid.id())).isZero();
        verify(paymentGateway, never()).refund(any(), any());
    }

    @Test
    void aPaidTicketCannotBeCancelledOneMillisecondAfterTheCutoff() {
        User user = data.user();
        Event event = data.eventStartingIn(Duration.ofDays(3));
        BookingResponse paid = bookingService.pay(user.getId(), hold(user, event, "A1").id());
        clock.set(event.getStartsAt().minus(properties.cancellationCutoff()).plus(ONE_MS));

        assertThatThrownBy(() -> bookingService.cancel(user.getId(), paid.id()))
                .isInstanceOfSatisfying(ApiException.class, ex -> assertThat(ex.getCode()).isEqualTo("NOT_CANCELLABLE"));

        verify(paymentGateway, never()).refund(any(), any());
    }

    private void runExpiryJob() {
        // This sweeps the shared database, so the suite must not run integration test classes in parallel.
        // Holds of earlier tests are overdue at this frozen instant too, and the job works in batches of 100,
        // oldest first: keep going until nothing is overdue so this test's own hold is certainly reached.
        int expired;
        do {
            expired = expiryJob.expireOverdueHolds();
        }
        while (expired > 0);
    }

    private BookingResponse hold(User user, Event event, String... labels) {
        return bookingService.holdSeats(user.getId(), new HoldSeatsRequest(event.getId(), data.seatIds(event, labels)));
    }

    private String statusOf(Long bookingId) {
        return jdbc.queryForObject("select status from bookings where id = ?", String.class, bookingId);
    }

    private String paymentReferenceOf(Long bookingId) {
        return jdbc.queryForObject("select payment_reference from bookings where id = ?", String.class, bookingId);
    }

    private String seatStatus(Event event, String label) {
        List<String> statuses = jdbc.queryForList(
                "select status from seats where event_id = ? and row_label || seat_number = ?", String.class,
                event.getId(), label);
        return statuses.getFirst();
    }
}
