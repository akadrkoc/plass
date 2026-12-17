package com.plass.booking;

import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.LongStream;

import com.plass.event.Event;
import com.plass.support.IntegrationTest;
import com.plass.user.User;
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

/** Public booking rules endpoint (default config) and the seat-count limits of POST /api/bookings. */
class BookingRulesApiTest extends IntegrationTest {

    @Autowired
    private MockMvc mvc;

    @Autowired
    private BookingProperties properties;

    @Test
    void bookingRulesArePublicAndContainExactlyTheFourFields() throws Exception {
        mvc.perform(get("/api/events/booking-rules"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(4))
                .andExpect(jsonPath("$.maxSeatsPerBooking").value(properties.maxSeatsPerBooking()))
                .andExpect(jsonPath("$.maxSeatsPerUserPerEvent").value(properties.maxSeatsPerUserPerEvent()))
                .andExpect(jsonPath("$.holdDurationSeconds").value(properties.holdDuration().toSeconds()))
                .andExpect(jsonPath("$.cancellationCutoffSeconds")
                        .value(properties.cancellationCutoff().toSeconds()));
    }

    @Test
    void bookingRulesHaveTheDocumentedDefaults() throws Exception {
        mvc.perform(get("/api/events/booking-rules"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.maxSeatsPerBooking").value(6))
                .andExpect(jsonPath("$.maxSeatsPerUserPerEvent").value(6))
                .andExpect(jsonPath("$.holdDurationSeconds").value(600))
                .andExpect(jsonPath("$.cancellationCutoffSeconds").value(86400));
    }

    @Test
    void bookingRulesIsNotTreatedAsAnEventId() throws Exception {
        mvc.perform(get("/api/events/booking-rules"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").doesNotExist());
    }

    @Test
    void filtersAndEventDetailsStillRoute() throws Exception {
        Event event = data.upcomingEvent();

        mvc.perform(get("/api/events/filters")).andExpect(status().isOk());
        mvc.perform(get("/api/events/{id}", event.getId()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(event.getId().intValue()));
    }

    @Test
    void sevenSeatsAreRefusedAsTooMany() throws Exception {
        User user = data.user();
        Event event = data.upcomingEvent();

        holdApi(user, event.getId(), LongStream.rangeClosed(1, 7).boxed().toList())
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("TOO_MANY_SEATS"));
    }

    @Test
    void twentyOneSeatsAreStillTooManyNotAValidationError() throws Exception {
        User user = data.user();
        Event event = data.upcomingEvent();

        holdApi(user, event.getId(), LongStream.rangeClosed(1, 21).boxed().toList())
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("TOO_MANY_SEATS"));
    }

    @Test
    void exactly100IdsPassValidationButMoreThanThatFailIt() throws Exception {
        User user = data.user();
        Event event = data.upcomingEvent();

        holdApi(user, event.getId(), LongStream.rangeClosed(1, 100).boxed().toList())
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("TOO_MANY_SEATS"));
        holdApi(user, event.getId(), LongStream.rangeClosed(1, 101).boxed().toList())
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
    }

    @Test
    void duplicateSeatIdsAreCountedOnce() throws Exception {
        User user = data.user();
        Event event = data.upcomingEvent();
        List<Long> six = data.seatIds(event, "A1", "A2", "A3", "B1", "B2", "B3");
        // 12 ids on the wire, 6 distinct seats.
        List<Long> withRepeats = new java.util.ArrayList<>(six);
        withRepeats.addAll(six);

        holdApi(user, event.getId(), withRepeats)
                .andExpect(status().isCreated());
    }

    private ResultActions holdApi(User user, Long eventId, List<Long> seatIds) throws Exception {
        String ids = seatIds.stream().map(String::valueOf).collect(Collectors.joining(","));
        return mvc.perform(post("/api/bookings")
                .header(HttpHeaders.AUTHORIZATION, data.bearerToken(user))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"eventId\": %d, \"seatIds\": [%s]}".formatted(eventId, ids)));
    }
}
