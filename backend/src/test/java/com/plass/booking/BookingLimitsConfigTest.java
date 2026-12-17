package com.plass.booking;

import java.util.stream.Collectors;

import com.plass.event.Event;
import com.plass.support.IntegrationTest;
import com.plass.user.User;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** The limits come from app.booking.*, not from constants: here every value differs from the application.yml default (6 seats per booking, 24h cutoff, 10m hold). */
@TestPropertySource(properties = {
        "app.booking.max-active-holds-per-user=1",
        "app.booking.max-seats-per-user-per-event=2",
        "app.booking.max-seats-per-booking=9",
        "app.booking.hold-duration=15m",
        "app.booking.cancellation-cutoff=36h"
})
class BookingLimitsConfigTest extends IntegrationTest {

    @Autowired
    private MockMvc mvc;

    @Autowired
    private BookingProperties properties;

    @Test
    void thePropertiesAreBound() {
        assertThat(properties.maxActiveHoldsPerUser()).isEqualTo(1);
        assertThat(properties.maxSeatsPerUserPerEvent()).isEqualTo(2);
        assertThat(properties.maxSeatsPerBooking()).isEqualTo(9);
        assertThat(properties.cancellationCutoff()).isEqualTo(java.time.Duration.ofHours(36));
    }

    @Test
    void bookingRulesEndpointReflectsTheConfiguration() throws Exception {
        mvc.perform(get("/api/events/booking-rules"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.maxSeatsPerBooking").value(9))
                .andExpect(jsonPath("$.maxSeatsPerUserPerEvent").value(2))
                .andExpect(jsonPath("$.holdDurationSeconds").value(900))
                .andExpect(jsonPath("$.cancellationCutoffSeconds").value(129600));
    }

    @Test
    void theConfiguredHoldLimitIsEnforcedAndReported() throws Exception {
        User user = data.user();
        holdApi(user, data.upcomingEvent(), "A1").andExpect(status().isCreated());

        holdApi(user, data.upcomingEvent(), "A1")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("HOLD_LIMIT_REACHED"))
                .andExpect(jsonPath("$.limit").value(1));
    }

    @Test
    void theConfiguredSeatLimitIsEnforcedAndReported() throws Exception {
        User user = data.user();
        Event event = data.upcomingEvent();

        holdApi(user, event, "A1", "A2").andExpect(status().isCreated());
        holdApi(user, event, "B1", "B2", "B3")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SEAT_LIMIT_REACHED"))
                .andExpect(jsonPath("$.limit").value(2))
                .andExpect(jsonPath("$.remaining").value(2));
    }

    private ResultActions holdApi(User user, Event event, String... labels) throws Exception {
        String seatIds = data.seatIds(event, labels).stream().map(String::valueOf).collect(Collectors.joining(","));
        return mvc.perform(post("/api/bookings")
                .header(HttpHeaders.AUTHORIZATION, data.bearerToken(user))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"eventId\": %d, \"seatIds\": [%s]}".formatted(event.getId(), seatIds)));
    }
}
