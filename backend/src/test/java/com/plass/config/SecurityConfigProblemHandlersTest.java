package com.plass.config;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.server.resource.BearerTokenError;
import org.springframework.security.oauth2.server.resource.BearerTokenErrors;

import static org.assertj.core.api.Assertions.assertThat;

/** The problem+json writers of the security chain, called directly: no Spring context needed. */
class SecurityConfigProblemHandlersTest {

    private static final String PROBLEM_JSON = "application/problem+json";

    private final MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/bookings");
    private final MockHttpServletResponse response = new MockHttpServletResponse();

    @Test
    void anInvalidRequestBearerErrorAnswers400WithTheChallengeAndABadRequestProblem() throws Exception {
        var error = new BearerTokenError("invalid_request", HttpStatus.BAD_REQUEST, "d", null);

        SecurityConfig.problemEntryPoint().commence(request, response, new OAuth2AuthenticationException(error));

        assertThat(response.getStatus()).isEqualTo(400);
        assertThat(response.getContentType()).startsWith(PROBLEM_JSON);
        assertThat(response.getHeader("WWW-Authenticate")).contains("invalid_request");
        assertThat(response.getContentAsString()).contains("\"code\":\"BAD_REQUEST\"").contains("\"status\":400");
    }

    @Test
    void anInvalidTokenAnswers401WithABearerChallengeAndAnUnauthorizedProblem() throws Exception {
        SecurityConfig.problemEntryPoint().commence(request, response,
                new OAuth2AuthenticationException(BearerTokenErrors.invalidToken("expired")));

        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(response.getContentType()).startsWith(PROBLEM_JSON);
        assertThat(response.getHeader("WWW-Authenticate")).startsWith("Bearer").contains("invalid_token");
        assertThat(response.getContentAsString()).contains("\"code\":\"UNAUTHORIZED\"").contains("\"status\":401");
    }

    @Test
    void aMissingTokenAnswers401WithABareBearerChallenge() throws Exception {
        SecurityConfig.problemEntryPoint().commence(request, response, new BadCredentialsException("none"));

        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(response.getHeader("WWW-Authenticate")).startsWith("Bearer");
        assertThat(response.getContentAsString()).contains("\"code\":\"UNAUTHORIZED\"");
    }

    @Test
    void accessDeniedAnswers403WithAForbiddenProblem() throws Exception {
        SecurityConfig.problemAccessDeniedHandler().handle(request, response, new AccessDeniedException("no"));

        assertThat(response.getStatus()).isEqualTo(403);
        assertThat(response.getContentType()).startsWith(PROBLEM_JSON);
        assertThat(response.getContentAsString()).contains("\"code\":\"FORBIDDEN\"").contains("\"status\":403");
    }

    @Test
    void theEntryPointWritesNothingWhenTheResponseIsAlreadyCommitted() throws Exception {
        response.getWriter().write("partial");
        response.flushBuffer();

        SecurityConfig.problemEntryPoint().commence(request, response,
                new OAuth2AuthenticationException(BearerTokenErrors.invalidToken("x")));

        assertThat(response.getContentAsString()).isEqualTo("partial");
        assertThat(response.getStatus()).isEqualTo(200);
    }

    @Test
    void theAccessDeniedHandlerWritesNothingWhenTheResponseIsAlreadyCommitted() throws Exception {
        response.getWriter().write("partial");
        response.flushBuffer();

        SecurityConfig.problemAccessDeniedHandler().handle(request, response, new AccessDeniedException("no"));

        assertThat(response.getContentAsString()).isEqualTo("partial");
    }
}
