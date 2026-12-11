package com.plass.auth;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import com.plass.support.IntegrationTest;
import com.plass.support.TestDataFactory;
import com.plass.user.User;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Failed logins per email are throttled (429 LOGIN_THROTTLED), for real and unknown accounts alike. */
class LoginThrottleApiTest extends IntegrationTest {

    @Autowired
    private MockMvc mvc;

    /** Frozen, so every attempt of a test happens at the same instant and the retry-after is exact. */
    @BeforeEach
    void freezeClock() {
        clock.set(Instant.now());
    }

    @Test
    void afterFiveWrongPasswordsEvenTheCorrectPasswordIsRefusedWithARetryAfter() throws Exception {
        User user = data.user();

        for (int i = 0; i < 5; i++) {
            assertThat(login(user.getEmail(), "wrong-" + i).getResponse().getStatus()).isEqualTo(401);
        }
        MvcResult sixth = login(user.getEmail(), TestDataFactory.PASSWORD);

        assertThat(sixth.getResponse().getStatus()).isEqualTo(429);
        assertThat(code(sixth)).isEqualTo("LOGIN_THROTTLED");
        assertThat(sixth.getResponse().getHeader("Retry-After")).isEqualTo("900");
        assertThat(com.jayway.jsonpath.JsonPath.<Integer>read(sixth.getResponse().getContentAsString(), "$.retryAfterSeconds")).isEqualTo(900);
    }

    @Test
    void theFirstFiveFailuresAnswerBadCredentials() throws Exception {
        User user = data.user();

        for (int i = 0; i < 5; i++) {
            MvcResult result = login(user.getEmail(), "wrong-" + i);
            assertThat(result.getResponse().getStatus()).isEqualTo(401);
            assertThat(code(result)).isEqualTo("BAD_CREDENTIALS");
        }
    }

    @Test
    void anUnknownEmailGetsExactlyTheSameStatusesAndBodiesAsARealOne() throws Exception {
        User user = data.user();
        String unknown = "nobody-" + UUID.randomUUID() + "@test.dev";

        for (int i = 0; i < 7; i++) {
            MvcResult real = login(user.getEmail(), "wrong-" + i);
            MvcResult fake = login(unknown, "wrong-" + i);

            assertThat(fake.getResponse().getStatus()).as("attempt %d", i + 1).isEqualTo(real.getResponse().getStatus());
            assertThat(fake.getResponse().getContentAsString()).as("body of attempt %d", i + 1)
                    .isEqualTo(real.getResponse().getContentAsString());
            assertThat(fake.getResponse().getHeader("Retry-After"))
                    .isEqualTo(real.getResponse().getHeader("Retry-After"));
        }
        assertThat(login(unknown, "again").getResponse().getStatus()).isEqualTo(429);
    }

    @Test
    void theCorrectPasswordWorksAgainOnceTheWindowHasPassed() throws Exception {
        User user = data.user();
        for (int i = 0; i < 5; i++) {
            login(user.getEmail(), "wrong-" + i);
        }
        assertThat(login(user.getEmail(), TestDataFactory.PASSWORD).getResponse().getStatus()).isEqualTo(429);

        clock.advance(Duration.ofMinutes(15).plusSeconds(1));

        MvcResult result = login(user.getEmail(), TestDataFactory.PASSWORD);
        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        assertThat(com.jayway.jsonpath.JsonPath.<String>read(result.getResponse().getContentAsString(), "$.token")).isNotBlank();
    }

    @Test
    void aSuccessfulLoginResetsTheFailureCount() throws Exception {
        User user = data.user();

        for (int i = 0; i < 4; i++) {
            assertThat(login(user.getEmail(), "wrong-" + i).getResponse().getStatus()).isEqualTo(401);
        }
        assertThat(login(user.getEmail(), TestDataFactory.PASSWORD).getResponse().getStatus()).isEqualTo(200);

        for (int i = 0; i < 5; i++) {
            assertThat(login(user.getEmail(), "wrong-again-" + i).getResponse().getStatus())
                    .as("failure %d after the success", i + 1).isEqualTo(401);
        }
    }

    @Test
    void theThrottleIgnoresCaseAndSurroundingSpacesOfTheEmail() throws Exception {
        User user = data.user();

        for (int i = 0; i < 5; i++) {
            login(i % 2 == 0 ? user.getEmail().toUpperCase() : " " + user.getEmail() + " ", "wrong-" + i);
        }

        assertThat(login(user.getEmail(), TestDataFactory.PASSWORD).getResponse().getStatus()).isEqualTo(429);
    }

    @Test
    void anAddressWrittenWithALookalikeLetterIsNotTheSameAccountAndThrottleKey() throws Exception {
        String email = "sofie." + UUID.randomUUID() + "@x.no";
        mvc.perform(post("/api/auth/register").contentType(MediaType.APPLICATION_JSON).content("""
                {"fullName": "Sofie", "email": "%s", "password": "%s"}
                """.formatted(email, TestDataFactory.PASSWORD))).andExpect(status().isCreated());
        for (int i = 0; i < 5; i++) {
            assertThat(login(email, "wrong-" + i).getResponse().getStatus()).isEqualTo(401);
        }

        // U+017F (long s) is not matched by an exact lookup, whatever case folding the database does.
        MvcResult lookalike = login(email.replace("s", "\u017F"), TestDataFactory.PASSWORD);

        assertThat(lookalike.getResponse().getStatus()).isEqualTo(401);
        assertThat(code(lookalike)).isEqualTo("BAD_CREDENTIALS");
        assertThat(login(email, TestDataFactory.PASSWORD).getResponse().getStatus()).isEqualTo(429);
    }

    @Test
    void failuresOfOneEmailDoNotThrottleAnother() throws Exception {
        User throttled = data.user();
        User other = data.user();
        for (int i = 0; i < 5; i++) {
            login(throttled.getEmail(), "wrong-" + i);
        }

        assertThat(login(throttled.getEmail(), TestDataFactory.PASSWORD).getResponse().getStatus()).isEqualTo(429);
        assertThat(login(other.getEmail(), TestDataFactory.PASSWORD).getResponse().getStatus()).isEqualTo(200);
    }

    @Test
    void ofTwentySimultaneousWrongLoginsExactlyFiveAreCheckedAndFifteenAreThrottled() throws Exception {
        User user = data.user();
        int threads = 20;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Integer> statuses = new ArrayList<>();
        try {
            List<Future<Integer>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                Callable<Integer> attempt = () -> {
                    start.await();
                    return login(user.getEmail(), "wrong").getResponse().getStatus();
                };
                futures.add(pool.submit(attempt));
            }
            start.countDown();
            for (Future<Integer> future : futures) {
                statuses.add(future.get(60, TimeUnit.SECONDS));
            }
        }
        finally {
            pool.shutdownNow();
        }

        assertThat(statuses).filteredOn(code -> code == 401).hasSize(5);
        assertThat(statuses).filteredOn(code -> code == 429).hasSize(15);
    }

    private MvcResult login(String email, String password) throws Exception {
        return mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON).characterEncoding("UTF-8").content("""
                {"email": "%s", "password": "%s"}
                """.formatted(email, password))).andReturn();
    }

    private static String code(MvcResult result) throws Exception {
        return com.jayway.jsonpath.JsonPath.read(result.getResponse().getContentAsString(), "$.code");
    }
}
