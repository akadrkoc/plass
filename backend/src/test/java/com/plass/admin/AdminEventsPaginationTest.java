package com.plass.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import com.jayway.jsonpath.JsonPath;
import com.plass.event.Event;
import com.plass.support.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.test.web.servlet.MockMvc;

class AdminEventsPaginationTest extends IntegrationTest {

    @Autowired
    private MockMvc mvc;

    @Test
    void eventsWithTheSameStartTimeArePagedByIdDescendingWithoutDuplicatesOrGaps() throws Exception {
        // Far-future shared start: these events are the first rows of "startsAt desc", whatever other tests left behind.
        clock.set(Instant.parse("2100-01-01T00:00:00Z"));
        List<Long> created = new ArrayList<>();
        for (int i = 0; i < 7; i++) {
            created.add(data.eventStartingIn(Duration.ofDays(10)).getId());
        }
        List<Long> expected = created.stream().sorted(Comparator.reverseOrder()).toList();
        String token = data.bearerToken(data.admin());

        List<Long> seen = new ArrayList<>();
        for (int page = 0; page < 3; page++) { // 3 + 3 + 1, so the tie group crosses two page boundaries
            String body = mvc.perform(get("/api/admin/events?size=3&page=" + page)
                            .header(HttpHeaders.AUTHORIZATION, token))
                    .andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString();
            List<Number> ids = JsonPath.read(body, "$.content[*].id");
            ids.stream().map(Number::longValue).limit(page < 2 ? 3 : 1).forEach(seen::add);
        }

        assertThat(seen).containsExactlyElementsOf(expected);
    }
}
