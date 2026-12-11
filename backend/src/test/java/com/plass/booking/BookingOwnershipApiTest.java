package com.plass.booking;

import com.plass.event.Event;
import com.plass.payment.PaymentGateway;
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
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Someone else's booking looks like it does not exist (404, not 403) and nothing about it can be changed. */
class BookingOwnershipApiTest extends IntegrationTest {

    @Autowired
    private MockMvc mvc;

    @Autowired
    private BookingService bookingService;

    @Autowired
    private JdbcTemplate jdbc;

    @MockitoSpyBean
    private PaymentGateway paymentGateway;

    @Test
    void anotherUsersBookingCannotBeReadOverHttp() throws Exception {
        User owner = data.user();
        BookingResponse held = hold(owner, data.upcomingEvent(), "A1");

        mvc.perform(get("/api/bookings/{id}", held.id())
                        .header(HttpHeaders.AUTHORIZATION, data.bearerToken(data.user())))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND"));
    }

    @Test
    void anotherUserCannotPayForMyHoldAndNothingIsCharged() throws Exception {
        User owner = data.user();
        Event event = data.upcomingEvent();
        BookingResponse held = hold(owner, event, "A1");

        mvc.perform(post("/api/bookings/{id}/pay", held.id())
                        .header(HttpHeaders.AUTHORIZATION, data.bearerToken(data.user())))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND"));

        assertThat(statusOf(held.id())).isEqualTo("PENDING");
        assertThat(refundRows(held.id())).isZero();
        verify(paymentGateway, never()).charge(any(), any());
        verify(paymentGateway, never()).refund(any(), any());

        // The real owner can still pay, once.
        mvc.perform(post("/api/bookings/{id}/pay", held.id())
                        .header(HttpHeaders.AUTHORIZATION, data.bearerToken(owner)))
                .andExpect(status().isOk());
        verify(paymentGateway, times(1)).charge(eq(held.reference()), any());
    }

    @Test
    void anotherUserCannotCancelMyPaidTicketAndNothingIsRefunded() throws Exception {
        User owner = data.user();
        Event event = data.upcomingEvent();
        BookingResponse paid = bookingService.pay(owner.getId(), hold(owner, event, "A1").id());

        mvc.perform(post("/api/bookings/{id}/cancel", paid.id())
                        .header(HttpHeaders.AUTHORIZATION, data.bearerToken(data.user())))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND"));

        assertThat(statusOf(paid.id())).isEqualTo("CONFIRMED");
        assertThat(jdbc.queryForObject(
                "select status from seats where id = ?", String.class, paid.seats().getFirst().seatId()))
                .isEqualTo("BOOKED");
        assertThat(refundRows(paid.id())).isZero();
        verify(paymentGateway, never()).refund(any(), any());
    }

    @Test
    void anotherUserCannotCancelMyHold() throws Exception {
        User owner = data.user();
        BookingResponse held = hold(owner, data.upcomingEvent(), "A1");

        mvc.perform(post("/api/bookings/{id}/cancel", held.id())
                        .header(HttpHeaders.AUTHORIZATION, data.bearerToken(data.user())))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND"));

        assertThat(statusOf(held.id())).isEqualTo("PENDING");
        assertThat(jdbc.queryForObject("select status from seats where id = ?", String.class,
                held.seats().getFirst().seatId())).isEqualTo("HELD");
        verify(paymentGateway, never()).refund(any(), any());
    }

    private BookingResponse hold(User user, Event event, String... labels) {
        return bookingService.holdSeats(user.getId(), new HoldSeatsRequest(event.getId(), data.seatIds(event, labels)));
    }

    private String statusOf(Long bookingId) {
        return jdbc.queryForObject("select status from bookings where id = ?", String.class, bookingId);
    }

    private int refundRows(Long bookingId) {
        return jdbc.queryForObject("select count(*) from refund_requests where booking_id = ?", Integer.class,
                bookingId);
    }
}
