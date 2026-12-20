package com.plass.booking;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;

import com.jayway.jsonpath.JsonPath;
import com.plass.event.Event;
import com.plass.support.IntegrationTest;
import com.plass.user.User;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Every booking response carries the server's clock reading, so the frontend can count the hold down
 * without trusting the device clock.
 */
class BookingServerTimeApiTest extends IntegrationTest {

    @Autowired
    private MockMvc mvc;

    @Autowired
    private BookingProperties bookingProperties;

    private Instant start;

    @BeforeEach
    void freezeClock() {
        start = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        clock.set(start);
    }

    @Test
    void holdingSeatsReturnsTheServerTimeAndAHoldThatEndsOneHoldDurationLater() throws Exception {
        User user = data.user();
        Event event = data.upcomingEvent();

        String body = hold(user, event, "A1").andExpect(status().isCreated())
                .andExpect(jsonPath("$.serverTime").exists())
                .andReturn().getResponse().getContentAsString();

        assertThat(instant(body, "serverTime")).isEqualTo(start);
        assertThat(Duration.between(instant(body, "serverTime"), instant(body, "expiresAt")))
                .isEqualTo(bookingProperties.holdDuration());
    }

    @Test
    void fetchingABookingLaterReturnsTheNewServerTimeSoTheRemainingHoldShrinks() throws Exception {
        User user = data.user();
        Event event = data.upcomingEvent();
        String held = hold(user, event, "A2").andReturn().getResponse().getContentAsString();
        int id = JsonPath.read(held, "$.id");

        clock.advance(Duration.ofMinutes(3));
        String body = mvc.perform(get("/api/bookings/{id}", id).header(HttpHeaders.AUTHORIZATION, data.bearerToken(user)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.serverTime").exists())
                .andReturn().getResponse().getContentAsString();

        assertThat(instant(body, "serverTime")).isEqualTo(start.plus(Duration.ofMinutes(3)));
        assertThat(Duration.between(instant(body, "serverTime"), instant(body, "expiresAt")))
                .isEqualTo(bookingProperties.holdDuration().minusMinutes(3));
    }

    @Test
    void listingMyBookingsReturnsTheServerTimeOnEveryItem() throws Exception {
        User user = data.user();
        Event event = data.upcomingEvent();
        hold(user, event, "A3");
        Event other = data.upcomingEvent();
        hold(user, other, "B1");
        clock.advance(Duration.ofMinutes(2));

        String body = mvc.perform(get("/api/bookings").header(HttpHeaders.AUTHORIZATION, data.bearerToken(user)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        List<String> times = JsonPath.read(body, "$.content[*].serverTime");
        assertThat(times).hasSize(2).allSatisfy(
                time -> assertThat(Instant.parse(time)).isEqualTo(start.plus(Duration.ofMinutes(2))));
    }

    @Test
    void payingReturnsTheServerTime() throws Exception {
        User user = data.user();
        Event event = data.upcomingEvent();
        int id = JsonPath.read(hold(user, event, "B2").andReturn().getResponse().getContentAsString(), "$.id");
        clock.advance(Duration.ofMinutes(4));

        String body = mvc.perform(post("/api/bookings/{id}/pay", id).header(HttpHeaders.AUTHORIZATION, data.bearerToken(user)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CONFIRMED"))
                .andExpect(jsonPath("$.serverTime").exists())
                .andReturn().getResponse().getContentAsString();

        assertThat(instant(body, "serverTime")).isEqualTo(start.plus(Duration.ofMinutes(4)));
    }

    @Test
    void cancellingReturnsTheServerTime() throws Exception {
        User user = data.user();
        Event event = data.upcomingEvent();
        int id = JsonPath.read(hold(user, event, "B3").andReturn().getResponse().getContentAsString(), "$.id");
        mvc.perform(post("/api/bookings/{id}/pay", id).header(HttpHeaders.AUTHORIZATION, data.bearerToken(user)))
                .andExpect(status().isOk());
        clock.advance(Duration.ofMinutes(5));

        String body = mvc.perform(post("/api/bookings/{id}/cancel", id).header(HttpHeaders.AUTHORIZATION, data.bearerToken(user)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"))
                .andExpect(jsonPath("$.serverTime").exists())
                .andReturn().getResponse().getContentAsString();

        assertThat(instant(body, "serverTime")).isEqualTo(start.plus(Duration.ofMinutes(5)));
    }

    private ResultActions hold(User user, Event event, String seat) throws Exception {
        List<Long> seatIds = data.seatIds(event, seat);
        String json = "{\"eventId\":" + event.getId() + ",\"seatIds\":" + seatIds + "}";
        return mvc.perform(post("/api/bookings")
                .header(HttpHeaders.AUTHORIZATION, data.bearerToken(user))
                .contentType(MediaType.APPLICATION_JSON)
                .content(json));
    }

    private static Instant instant(String json, String field) {
        return Instant.parse(JsonPath.read(json, "$." + field));
    }
}
