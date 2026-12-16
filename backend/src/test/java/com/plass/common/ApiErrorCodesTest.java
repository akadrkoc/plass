package com.plass.common;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import com.plass.event.Event;
import com.plass.payment.PaymentGateway;
import com.plass.support.IntegrationTest;
import com.plass.support.TestDataFactory;
import com.plass.user.User;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Every error answer is a problem+json with a stable `code`, on the real security and MVC stack. */
class ApiErrorCodesTest extends IntegrationTest {

    private static final String PROBLEM_JSON = "application/problem+json";

    @Autowired
    private MockMvc mvc;

    // The same spy as other test classes use, so this class shares their cached application context.
    @MockitoSpyBean
    private PaymentGateway paymentGateway;

    @Test
    void malformedJsonAnswersMalformedRequest() throws Exception {
        mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON).content("{not json"))
                .andExpect(status().isBadRequest())
                .andExpect(header().string("Content-Type", org.hamcrest.Matchers.startsWith(PROBLEM_JSON)))
                .andExpect(jsonPath("$.code").value("MALFORMED_REQUEST"));
    }

    @Test
    void anUnknownEnumValueInTheBodyAnswersMalformedRequest() throws Exception {
        mvc.perform(post("/api/admin/events")
                        .header(HttpHeaders.AUTHORIZATION, data.bearerToken(data.admin()))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"title": "t", "description": "d", "category": "NOT_A_CATEGORY", "venueId": 1,
                                 "startsAt": "%s", "vipPrice": 3, "premiumPrice": 2, "standardPrice": 1}
                                """.formatted(Instant.now().plus(Duration.ofDays(5)))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("MALFORMED_REQUEST"));
    }

    @Test
    void anUnknownEnumValueInTheQueryAnswersMalformedRequest() throws Exception {
        mvc.perform(get("/api/events").param("category", "NOT_A_CATEGORY"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("MALFORMED_REQUEST"));
    }

    @Test
    void aNonNumericPathVariableAnswersMalformedRequest() throws Exception {
        mvc.perform(get("/api/events/abc"))
                .andExpect(status().isBadRequest())
                .andExpect(header().string("Content-Type", org.hamcrest.Matchers.startsWith(PROBLEM_JSON)))
                .andExpect(jsonPath("$.code").value("MALFORMED_REQUEST"));
    }

    @Test
    void aNonNumericQueryParameterAnswersMalformedRequest() throws Exception {
        mvc.perform(get("/api/events").param("page", "first"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("MALFORMED_REQUEST"));
    }

    @Test
    void aWrongHttpMethodAnswers405() throws Exception {
        String token = data.bearerToken(data.user());

        mvc.perform(get("/api/auth/login").header(HttpHeaders.AUTHORIZATION, token))
                .andExpect(status().isMethodNotAllowed())
                .andExpect(jsonPath("$.code").value("METHOD_NOT_ALLOWED"));
        mvc.perform(delete("/api/bookings/1").header(HttpHeaders.AUTHORIZATION, token))
                .andExpect(status().isMethodNotAllowed())
                .andExpect(jsonPath("$.code").value("METHOD_NOT_ALLOWED"));
    }

    @Test
    void aWrongContentTypeAnswers415() throws Exception {
        mvc.perform(post("/api/auth/login").contentType(MediaType.TEXT_PLAIN).content("email=a&password=b"))
                .andExpect(status().isUnsupportedMediaType())
                .andExpect(jsonPath("$.code").value("UNSUPPORTED_MEDIA_TYPE"));
    }

    @Test
    void anUnknownApiRouteAnswersNotFound() throws Exception {
        mvc.perform(get("/api/does-not-exist").header(HttpHeaders.AUTHORIZATION, data.bearerToken(data.user())))
                .andExpect(status().isNotFound())
                .andExpect(header().string("Content-Type", org.hamcrest.Matchers.startsWith(PROBLEM_JSON)))
                .andExpect(jsonPath("$.code").value("NOT_FOUND"));
    }

    @Test
    void validationErrorsKeepTheirOwnCode() throws Exception {
        mvc.perform(post("/api/auth/register").contentType(MediaType.APPLICATION_JSON).content("""
                        {"fullName": "", "email": "nope", "password": "x"}
                        """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
    }

    @Test
    void applicationErrorsKeepTheirOwnCode() throws Exception {
        Event event = data.upcomingEvent();
        List<Long> seat = data.seatIds(event, "A1");
        String first = data.bearerToken(data.user());
        String second = data.bearerToken(data.user());
        String body = "{\"eventId\": %d, \"seatIds\": [%d]}".formatted(event.getId(), seat.get(0));
        mvc.perform(post("/api/bookings").header(HttpHeaders.AUTHORIZATION, first)
                .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isCreated());

        mvc.perform(post("/api/bookings").header(HttpHeaders.AUTHORIZATION, second)
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SEATS_UNAVAILABLE"));
        mvc.perform(get("/api/events/{id}", Long.MAX_VALUE))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").isNotEmpty());
    }

    @Test
    void anUnexpectedExceptionAnswers500WithoutLeakingItsMessage() throws Exception {
        Event event = data.upcomingEvent();
        String token = data.bearerToken(data.user());
        String hold = mvc.perform(post("/api/bookings").header(HttpHeaders.AUTHORIZATION, token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"eventId\": %d, \"seatIds\": [%d]}".formatted(event.getId(), data.seatIds(event, "A1").get(0))))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        Number bookingId = com.jayway.jsonpath.JsonPath.read(hold, "$.id");
        doThrow(new IllegalStateException("secret-internal-detail")).when(paymentGateway).charge(any(), any());

        MvcResult result = mvc.perform(post("/api/bookings/{id}/pay", bookingId).header(HttpHeaders.AUTHORIZATION, token))
                .andExpect(status().isInternalServerError())
                .andExpect(header().string("Content-Type", org.hamcrest.Matchers.startsWith(PROBLEM_JSON)))
                .andExpect(jsonPath("$.code").value("INTERNAL_ERROR"))
                .andReturn();

        assertThat(result.getResponse().getContentAsString()).doesNotContain("secret-internal-detail")
                .doesNotContain("IllegalStateException");
    }

    @Test
    void aMissingTokenAnswers401WithABearerChallenge() throws Exception {
        mvc.perform(get("/api/bookings"))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string("Content-Type", org.hamcrest.Matchers.startsWith(PROBLEM_JSON)))
                .andExpect(header().string("WWW-Authenticate", org.hamcrest.Matchers.startsWith("Bearer")))
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
    }

    @Test
    void aGarbageTokenAnswers401WithABearerChallenge() throws Exception {
        mvc.perform(get("/api/bookings").header(HttpHeaders.AUTHORIZATION, "Bearer not.a.jwt"))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string("Content-Type", org.hamcrest.Matchers.startsWith(PROBLEM_JSON)))
                .andExpect(header().string("WWW-Authenticate", org.hamcrest.Matchers.startsWith("Bearer")))
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
    }

    @Test
    void aClientThatOnlyAcceptsHtmlGets406() throws Exception {
        // A problem body is written anyway (the advice picks application/problem+json for it).
        mvc.perform(get("/api/events").accept(MediaType.TEXT_HTML))
                .andExpect(status().isNotAcceptable())
                .andExpect(header().string("Content-Type", org.hamcrest.Matchers.startsWith(PROBLEM_JSON)))
                .andExpect(jsonPath("$.code").value("NOT_ACCEPTABLE"));
    }

    @Test
    void aPlainUserOnAnAdminRouteAnswers403() throws Exception {
        mvc.perform(get("/api/admin/dashboard").header(HttpHeaders.AUTHORIZATION, data.bearerToken(data.user())))
                .andExpect(status().isForbidden())
                .andExpect(header().string("Content-Type", org.hamcrest.Matchers.startsWith(PROBLEM_JSON)))
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));
    }

    @Test
    void publicEndpointsStayOpenWithoutAToken() throws Exception {
        for (String path : List.of("/api/events", "/api/events/filters", "/actuator/health")) {
            mvc.perform(get(path)).andExpect(status().isOk());
        }
    }

    @Test
    void aWrongLoginStillAnswersItsOwnCodeNotTheSecurityOne() throws Exception {
        User user = data.user();

        mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON).content("""
                        {"email": "%s", "password": "wrong-%s"}
                        """.formatted(user.getEmail(), TestDataFactory.PASSWORD)))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("BAD_CREDENTIALS"));
    }
}
