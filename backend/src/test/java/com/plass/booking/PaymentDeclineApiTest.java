package com.plass.booking;

import java.util.List;

import com.plass.event.Event;
import com.plass.payment.PaymentGateway;
import com.plass.payment.PaymentResult;
import com.plass.support.IntegrationTest;
import com.plass.user.User;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** A card that is declined must cost nothing and change nothing; the customer can simply try again. */
class PaymentDeclineApiTest extends IntegrationTest {

    @Autowired
    private MockMvc mvc;

    @Autowired
    private BookingService bookingService;

    @Autowired
    private JdbcTemplate jdbc;

    @MockitoSpyBean
    private PaymentGateway paymentGateway;

    @Test
    void aDeclinedPaymentAnswers402LeavesTheHoldIntactAndALaterRetrySucceedsOnce() throws Exception {
        User user = data.user();
        Event event = data.upcomingEvent();
        BookingResponse held = bookingService.holdSeats(user.getId(),
                new HoldSeatsRequest(event.getId(), data.seatIds(event, "A1", "A2")));
        // The provider declines the first attempt and accepts every later one.
        doReturn(PaymentResult.failure("Card declined")).doCallRealMethod()
                .when(paymentGateway).charge(any(), any());

        mvc.perform(post("/api/bookings/{id}/pay", held.id())
                        .header(HttpHeaders.AUTHORIZATION, data.bearerToken(user)))
                .andExpect(status().isPaymentRequired())
                .andExpect(jsonPath("$.code").value("PAYMENT_FAILED"));

        assertThat(bookingStatus(held.id())).isEqualTo("PENDING");
        assertThat(jdbc.queryForObject("select payment_reference from bookings where id = ?", String.class,
                held.id())).isNull();
        assertThat(seatStatuses(event)).containsExactlyInAnyOrder("A1:HELD", "A2:HELD");
        assertThat(refundRows(held.id())).isZero();
        verify(paymentGateway, never()).refund(any(), any());

        mvc.perform(post("/api/bookings/{id}/pay", held.id())
                        .header(HttpHeaders.AUTHORIZATION, data.bearerToken(user)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CONFIRMED"));

        assertThat(bookingStatus(held.id())).isEqualTo("CONFIRMED");
        assertThat(jdbc.queryForObject("select payment_reference from bookings where id = ?", String.class,
                held.id())).isNotNull();
        assertThat(seatStatuses(event)).containsExactlyInAnyOrder("A1:BOOKED", "A2:BOOKED");
        assertThat(refundRows(held.id())).isZero();
        verify(paymentGateway, times(2)).charge(any(), any()); // the decline and the successful retry
        verify(paymentGateway, never()).refund(any(), any());

        // A third click finds the booking already paid: no further charge.
        mvc.perform(post("/api/bookings/{id}/pay", held.id())
                        .header(HttpHeaders.AUTHORIZATION, data.bearerToken(user)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("BOOKING_NOT_PENDING"));
        verify(paymentGateway, times(2)).charge(any(), any());
    }

    private String bookingStatus(Long bookingId) {
        return jdbc.queryForObject("select status from bookings where id = ?", String.class, bookingId);
    }

    private List<String> seatStatuses(Event event) {
        return jdbc.queryForList(
                "select row_label || seat_number || ':' || status from seats where event_id = ? and status <> 'AVAILABLE'",
                String.class, event.getId());
    }

    private int refundRows(Long bookingId) {
        return jdbc.queryForObject("select count(*) from refund_requests where booking_id = ?", Integer.class,
                bookingId);
    }
}
