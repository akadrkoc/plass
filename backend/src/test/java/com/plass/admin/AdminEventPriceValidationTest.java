package com.plass.admin;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.stream.Stream;

import com.plass.support.IntegrationTest;
import com.plass.venue.Venue;
import com.plass.venue.VenueRepository;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import static org.hamcrest.Matchers.anyOf;
import static org.hamcrest.Matchers.is;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Prices are whole kroner of at least 1: oere and zero are refused on every tier. */
class AdminEventPriceValidationTest extends IntegrationTest {

    private static final List<String> FIELDS = List.of("vipPrice", "premiumPrice", "standardPrice");

    @Autowired
    private MockMvc mvc;

    @Autowired
    private VenueRepository venueRepository;

    static Stream<Arguments> rejectedPrices() {
        return FIELDS.stream().flatMap(field -> Stream.of("100.50", "0.5", "0").map(value -> Arguments.of(field, value)));
    }

    static Stream<Arguments> acceptedPrices() {
        return FIELDS.stream().flatMap(field -> Stream.of("100", "1").map(value -> Arguments.of(field, value)));
    }

    @ParameterizedTest(name = "{0} = {1} is refused")
    @MethodSource("rejectedPrices")
    void aPriceWithOereOrBelowOneKroneIsRejected(String field, String value) throws Exception {
        ResultActions result = create(field, value)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.errors." + field).exists());

        if (value.equals("100.50")) {
            result.andExpect(jsonPath("$.errorCodes." + field).value("Digits"));
        }
        else if (value.equals("0")) {
            result.andExpect(jsonPath("$.errorCodes." + field).value("DecimalMin"));
        }
        else {
            // 0.5 breaks both rules; which one is reported first is not part of the contract.
            result.andExpect(jsonPath("$.errorCodes." + field).value(anyOf(is("Digits"), is("DecimalMin"))));
        }
    }

    @ParameterizedTest(name = "{0} = {1} is accepted")
    @MethodSource("acceptedPrices")
    void wholeKronerFromOneUpAreAccepted(String field, String value) throws Exception {
        create(field, value).andExpect(status().isCreated());
    }

    /** All three prices are 100 except {@code field}, which gets {@code value}. */
    private ResultActions create(String field, String value) throws Exception {
        Venue venue = venueRepository.save(new Venue("Price Hall", "Testville", "Main Street 1", 3, 4, Instant.now()));
        String vip = field.equals("vipPrice") ? value : "100";
        String premium = field.equals("premiumPrice") ? value : "100";
        String standard = field.equals("standardPrice") ? value : "100";
        return mvc.perform(post("/api/admin/events")
                .header(HttpHeaders.AUTHORIZATION, data.bearerToken(data.admin()))
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"title": "Price test", "description": "d", "category": "CONCERT", "venueId": %d,
                         "startsAt": "%s", "vipPrice": %s, "premiumPrice": %s, "standardPrice": %s}
                        """.formatted(venue.getId(), Instant.now().plus(Duration.ofDays(30)), vip, premium, standard)));
    }
}
