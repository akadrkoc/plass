package com.plass.admin;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;

import com.jayway.jsonpath.JsonPath;
import com.plass.booking.BookingResponse;
import com.plass.booking.BookingService;
import com.plass.booking.HoldSeatsRequest;
import com.plass.event.Event;
import com.plass.payment.PaymentGateway;
import com.plass.user.User;
import com.plass.support.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class AdminApiTest extends IntegrationTest {

    @Autowired
    private MockMvc mvc;

    @Autowired
    private BookingService bookingService;

    @Autowired
    private JdbcTemplate jdbc;

    @MockitoSpyBean
    private PaymentGateway paymentGateway;

    @Test
    void adminCanCreateAVenueAndAnEventAndThenCancelIt() throws Exception {
        String token = data.bearerToken(data.admin());

        String venue = mvc.perform(post("/api/admin/venues")
                        .header(HttpHeaders.AUTHORIZATION, token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"name": "New Hall", "city": "Eskişehir", "address": "Odunpazarı", "rows": 5, "seatsPerRow": 10}
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.capacity").value(50))
                .andReturn().getResponse().getContentAsString();
        Integer venueId = JsonPath.read(venue, "$.id");

        String event = mvc.perform(post("/api/admin/events")
                        .header(HttpHeaders.AUTHORIZATION, token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"title": "Opening Night", "description": "First show", "category": "THEATRE",
                                 "venueId": %d, "startsAt": "%s",
                                 "vipPrice": 500, "premiumPrice": 350, "standardPrice": 200}
                                """.formatted(venueId, Instant.now().plus(Duration.ofDays(30)))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("PUBLISHED"))
                .andExpect(jsonPath("$.totalSeats").value(50))
                .andExpect(jsonPath("$.availableSeats").value(50))
                .andReturn().getResponse().getContentAsString();
        Integer eventId = JsonPath.read(event, "$.id");

        mvc.perform(post("/api/admin/events/{id}/cancel", eventId).header(HttpHeaders.AUTHORIZATION, token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"));

        mvc.perform(get("/api/events/{id}", eventId))
                .andExpect(jsonPath("$.bookable").value(false));
    }

    @Test
    void eventsMustBeValid() throws Exception {
        mvc.perform(post("/api/admin/events")
                        .header(HttpHeaders.AUTHORIZATION, data.bearerToken(data.admin()))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"title": "", "category": "THEATRE", "venueId": 1, "startsAt": "2001-01-01T10:00:00Z",
                                 "vipPrice": -5, "premiumPrice": 350, "standardPrice": 200}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors.title").exists())
                .andExpect(jsonPath("$.errors.description").exists())
                .andExpect(jsonPath("$.errors.startsAt").exists())
                .andExpect(jsonPath("$.errors.vipPrice").exists());
    }

    @Test
    void dashboardCoversTheLastFourteenDays() throws Exception {
        mvc.perform(get("/api/admin/dashboard").header(HttpHeaders.AUTHORIZATION, data.bearerToken(data.admin())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.salesLast14Days.length()").value(14))
                .andExpect(jsonPath("$.totalRevenue").exists());
    }

    @Test
    void cancellingAnEventExactlyWhenItStartsIsRefusedAndChangesNothing() throws Exception {
        assertCancelRefusedOnceTheEventHasStarted(Duration.ofHours(2), Duration.ofHours(2));
    }

    @Test
    void cancellingAnEventAfterItHasStartedIsRefusedAndChangesNothing() throws Exception {
        assertCancelRefusedOnceTheEventHasStarted(Duration.ofHours(2), Duration.ofHours(3));
    }

    @Test
    void cancellingAnEventOneSecondBeforeItStartsStillWorksAndRefundsPaidTickets() throws Exception {
        clock.set(Instant.now().truncatedTo(ChronoUnit.MILLIS));
        Event event = data.eventStartingIn(Duration.ofHours(2));
        User buyer = data.user();
        BookingResponse paid = bookingService.holdSeats(buyer.getId(),
                new HoldSeatsRequest(event.getId(), data.seatIds(event, "A1")));
        bookingService.pay(buyer.getId(), paid.id());
        clock.set(event.getStartsAt().minusSeconds(1));

        mvc.perform(post("/api/admin/events/{id}/cancel", event.getId())
                        .header(HttpHeaders.AUTHORIZATION, data.bearerToken(data.admin())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"));

        assertThat(bookingStatuses(event)).containsExactly("CANCELLED");
        verify(paymentGateway).refund(any(), any());
    }

    private void assertCancelRefusedOnceTheEventHasStarted(Duration startsIn, Duration timePassed) throws Exception {
        // Pin the clock first, so "now == startsAt" can be hit exactly.
        clock.set(Instant.now().truncatedTo(ChronoUnit.MILLIS));
        Event event = data.eventStartingIn(startsIn);
        User buyer = data.user();
        User holder = data.user();
        BookingResponse paid = bookingService.holdSeats(buyer.getId(),
                new HoldSeatsRequest(event.getId(), data.seatIds(event, "A1")));
        bookingService.pay(buyer.getId(), paid.id());
        bookingService.holdSeats(holder.getId(), new HoldSeatsRequest(event.getId(), data.seatIds(event, "A2")));
        clock.advance(timePassed);

        mvc.perform(post("/api/admin/events/{id}/cancel", event.getId())
                        .header(HttpHeaders.AUTHORIZATION, data.bearerToken(data.admin())))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("EVENT_ALREADY_STARTED"));

        assertThat(jdbc.queryForObject("select status from events where id = ?", String.class, event.getId()))
                .isEqualTo("PUBLISHED");
        assertThat(bookingStatuses(event)).containsExactlyInAnyOrder("CONFIRMED", "PENDING");
        assertThat(jdbc.queryForList(
                "select row_label || seat_number || ':' || status from seats where event_id = ? and status <> 'AVAILABLE'",
                String.class, event.getId())).containsExactlyInAnyOrder("A1:BOOKED", "A2:HELD");
        verify(paymentGateway, never()).refund(any(), any());
    }

    private List<String> bookingStatuses(Event event) {
        return jdbc.queryForList("select status from bookings where event_id = ?", String.class, event.getId());
    }
}
