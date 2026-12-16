package com.plass.event;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;

import com.plass.support.IntegrationTest;
import com.plass.venue.Venue;
import com.plass.venue.VenueRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * "Starts in the future" is judged by the injected clock, not the system clock. The clock is frozen a year
 * in the past so that the events these tests create never show up as upcoming ones for other tests.
 */
class EventStartTimeClockTest extends IntegrationTest {

    @Autowired
    private MockMvc mvc;

    @Autowired
    private VenueRepository venueRepository;

    @Test
    void anEventStartingExactlyNowIsRejected() throws Exception {
        String token = token();
        Instant now = freezeClockAYearAgo();

        create(now.toString(), token)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors.startsAt").exists())
                .andExpect(jsonPath("$.errorCodes.startsAt").value("Future"));
    }

    @Test
    void anEventStartingBeforeNowIsRejected() throws Exception {
        String token = token();
        Instant now = freezeClockAYearAgo();

        create(now.minusSeconds(1).toString(), token)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCodes.startsAt").value("Future"));
    }

    @Test
    void anEventStartingOneSecondAfterNowIsAccepted() throws Exception {
        String token = token();
        Instant now = freezeClockAYearAgo();

        create(now.plusSeconds(1).toString(), token).andExpect(status().isCreated());
    }

    @Test
    void aStartTimeInTheRealPastButAfterTheInjectedClockIsAccepted() throws Exception {
        String token = token();
        Instant now = freezeClockAYearAgo();
        Instant startsAt = now.plus(Duration.ofDays(60)); // about ten months ago by the real clock

        create(startsAt.toString(), token).andExpect(status().isCreated());
    }

    /** The token is issued before the clock moves: the JWT decoder checks expiry against the real time. */
    private String token() {
        return data.bearerToken(data.admin());
    }

    private Instant freezeClockAYearAgo() {
        Instant now = Instant.now().minus(Duration.ofDays(365)).truncatedTo(ChronoUnit.SECONDS);
        clock.set(now);
        return now;
    }

    private ResultActions create(String startsAt, String token) throws Exception {
        Venue venue = venueRepository.save(new Venue("Clock Hall", "Testville", "Main Street 1", 2, 2, Instant.now()));
        return mvc.perform(post("/api/admin/events")
                .header(HttpHeaders.AUTHORIZATION, token)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"title": "Clock test", "description": "d", "category": "CONCERT", "venueId": %d,
                         "startsAt": "%s", "vipPrice": 3, "premiumPrice": 2, "standardPrice": 1}
                        """.formatted(venue.getId(), startsAt)));
    }
}
