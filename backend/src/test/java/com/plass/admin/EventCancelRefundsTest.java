package com.plass.admin;

import java.util.List;
import java.util.Map;

import com.plass.booking.BookingResponse;
import com.plass.booking.BookingService;
import com.plass.booking.HoldSeatsRequest;
import com.plass.event.Event;
import com.plass.payment.PaymentGateway;
import com.plass.support.IntegrationTest;
import com.plass.user.User;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** What an organiser's cancellation does to a mix of paid and unpaid bookings. */
class EventCancelRefundsTest extends IntegrationTest {

    @Autowired
    private MockMvc mvc;

    @Autowired
    private BookingService bookingService;

    @Autowired
    private JdbcTemplate jdbc;

    @MockitoSpyBean
    private PaymentGateway paymentGateway;

    @Test
    void cancellingAnEventRefundsEachPaidBookingOnceCancelsTheHoldWithoutRefundAndFreesEverySeat() throws Exception {
        Event event = data.upcomingEvent();
        User first = data.user();
        User second = data.user();
        User holder = data.user();
        BookingResponse paidOne = bookingService.pay(first.getId(), hold(first, event, "A1", "A2").id());
        BookingResponse paidTwo = bookingService.pay(second.getId(), hold(second, event, "C1").id());
        BookingResponse pending = hold(holder, event, "B1");
        String transactionOne = paymentReferenceOf(paidOne.id());
        String transactionTwo = paymentReferenceOf(paidTwo.id());
        String admin = data.bearerToken(data.admin());

        mvc.perform(post("/api/admin/events/{id}/cancel", event.getId()).header(HttpHeaders.AUTHORIZATION, admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"));

        // Two charges, two refunds: one gateway call and one DONE outbox row per charge.
        verify(paymentGateway, times(1)).refund(eq(transactionOne), eq(paidOne.totalAmount()));
        verify(paymentGateway, times(1)).refund(eq(transactionTwo), eq(paidTwo.totalAmount()));
        verify(paymentGateway, times(2)).refund(any(), any());
        List<Map<String, Object>> rows = jdbc.queryForList("""
                select r.transaction_id, r.status, r.source from refund_requests r
                join bookings b on b.id = r.booking_id where b.event_id = ?
                """, event.getId());
        assertThat(rows).extracting(row -> row.get("transaction_id"))
                .containsExactlyInAnyOrder(transactionOne, transactionTwo);
        assertThat(rows).allSatisfy(row -> {
            assertThat(row.get("status")).isEqualTo("DONE");
            assertThat(row.get("source")).isEqualTo("EVENT_CANCEL");
        });
        // The unpaid hold was never charged, so it has nothing to refund.
        assertThat(jdbc.queryForObject("select count(*) from refund_requests where booking_id = ?", Integer.class,
                pending.id())).isZero();
        assertThat(jdbc.queryForList("select status from bookings where event_id = ?", String.class, event.getId()))
                .containsExactly("CANCELLED", "CANCELLED", "CANCELLED");
        assertThat(jdbc.queryForList("select status from seats where event_id = ? and status <> 'AVAILABLE'",
                String.class, event.getId())).isEmpty();
    }

    @Test
    void cancellingAnAlreadyCancelledEventAnswers409AndRefundsNothingMore() throws Exception {
        Event event = data.upcomingEvent();
        User buyer = data.user();
        bookingService.pay(buyer.getId(), hold(buyer, event, "A1").id());
        String admin = data.bearerToken(data.admin());
        mvc.perform(post("/api/admin/events/{id}/cancel", event.getId()).header(HttpHeaders.AUTHORIZATION, admin))
                .andExpect(status().isOk());
        Mockito.clearInvocations(paymentGateway);
        String rowBefore = refundRowState(event);

        mvc.perform(post("/api/admin/events/{id}/cancel", event.getId()).header(HttpHeaders.AUTHORIZATION, admin))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("EVENT_ALREADY_CANCELLED"));

        verify(paymentGateway, Mockito.never()).refund(any(), any());
        assertThat(jdbc.queryForObject("""
                select count(*) from refund_requests r join bookings b on b.id = r.booking_id where b.event_id = ?
                """, Integer.class, event.getId())).isEqualTo(1);
        assertThat(rowBefore).startsWith("DONE:");
        assertThat(refundRowState(event)).isEqualTo(rowBefore);
    }

    private String refundRowState(Event event) {
        return jdbc.queryForObject("""
                select r.status || ':' || r.attempts from refund_requests r
                join bookings b on b.id = r.booking_id where b.event_id = ?
                """, String.class, event.getId());
    }

    private BookingResponse hold(User user, Event event, String... labels) {
        return bookingService.holdSeats(user.getId(), new HoldSeatsRequest(event.getId(), data.seatIds(event, labels)));
    }

    private String paymentReferenceOf(Long bookingId) {
        return jdbc.queryForObject("select payment_reference from bookings where id = ?", String.class, bookingId);
    }
}
