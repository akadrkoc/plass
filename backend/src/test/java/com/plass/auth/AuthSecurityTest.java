package com.plass.auth;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.ArrayList;
import java.util.UUID;

import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;

import com.plass.seed.DemoDataSeeder;
import com.plass.support.IntegrationTest;
import com.plass.user.User;
import com.plass.user.UserRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Token verification and the registration race. */
class AuthSecurityTest extends IntegrationTest {

    private static final int THREADS = 10;

    @Autowired
    private MockMvc mvc;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private ApplicationContext context;

    @Autowired
    private JwtEncoder realEncoder;

    @Test
    void noDemoSeederExistsInTheContextWhenSeedingIsOff() {
        assertThat(context.getBeansOfType(DemoDataSeeder.class)).isEmpty();
    }

    @Test
    void aTokenIssuedByTheApplicationIsAccepted() throws Exception {
        User user = data.user();

        mvc.perform(get("/api/bookings").header(HttpHeaders.AUTHORIZATION, data.bearerToken(user)))
                .andExpect(status().isOk());
    }

    @Test
    void aTokenSignedWithADifferentKeyIsRejected() throws Exception {
        User user = data.user();
        String forged = token(otherKeyEncoder(), "plass", Instant.now().plusSeconds(3600), user);

        mvc.perform(get("/api/bookings").header(HttpHeaders.AUTHORIZATION, "Bearer " + forged))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void anExpiredTokenIsRejected() throws Exception {
        User user = data.user();
        String expired = token(realEncoder, "plass", Instant.now().minusSeconds(3600), user);

        mvc.perform(get("/api/bookings").header(HttpHeaders.AUTHORIZATION, "Bearer " + expired))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void aTokenWithTheWrongIssuerIsRejected() throws Exception {
        User user = data.user();
        String wrongIssuer = token(realEncoder, "someone-else", Instant.now().plusSeconds(3600), user);

        mvc.perform(get("/api/bookings").header(HttpHeaders.AUTHORIZATION, "Bearer " + wrongIssuer))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void aRequestWithoutATokenIsRejected() throws Exception {
        mvc.perform(get("/api/bookings")).andExpect(status().isUnauthorized());
    }

    @Test
    void concurrentRegistrationsWithTheSameEmailCreateExactlyOneAccount() throws Exception {
        String email = "race-" + UUID.randomUUID() + "@test.dev";
        List<Callable<Integer>> tasks = new ArrayList<>();
        List<String> bodies = java.util.Collections.synchronizedList(new ArrayList<>());
        for (int i = 0; i < THREADS; i++) {
            tasks.add(() -> {
                var result = mvc.perform(post("/api/auth/register").contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"fullName": "Racer", "email": "%s", "password": "Secret123"}
                                """.formatted(email))).andReturn().getResponse();
                if (result.getStatus() != 201) {
                    bodies.add(result.getStatus() + " " + result.getContentAsString());
                }
                return result.getStatus();
            });
        }

        List<Integer> statuses = runAtTheSameTime(tasks);

        assertThat(statuses).filteredOn(s -> s == 201).hasSize(1);
        assertThat(statuses).filteredOn(s -> s != 201).containsOnly(409);
        assertThat(bodies).allSatisfy(body -> assertThat(body).contains("EMAIL_TAKEN"));
        assertThat(userRepository.findAll()).filteredOn(u -> u.getEmail().equalsIgnoreCase(email)).hasSize(1);
    }

    private static JwtEncoder otherKeyEncoder() {
        SecretKey other = new SecretKeySpec("a-completely-different-key-0123456789-xyz".getBytes(), "HmacSHA256");
        return NimbusJwtEncoder.withSecretKey(other).algorithm(MacAlgorithm.HS256).build();
    }

    private static String token(JwtEncoder encoder, String issuer, Instant expiresAt, User user) {
        Instant issuedAt = expiresAt.minusSeconds(60);
        JwtClaimsSet claims = JwtClaimsSet.builder()
                .issuer(issuer)
                .subject(String.valueOf(user.getId()))
                .issuedAt(issuedAt)
                .expiresAt(expiresAt)
                .claim("roles", List.of(user.getRole().name()))
                .build();
        return encoder.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims))
                .getTokenValue();
    }

    private static <T> List<T> runAtTheSameTime(List<Callable<T>> tasks) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(tasks.size());
        CountDownLatch startSignal = new CountDownLatch(1);
        try {
            List<Future<T>> futures = new ArrayList<>();
            for (Callable<T> task : tasks) {
                futures.add(pool.submit(() -> {
                    startSignal.await();
                    return task.call();
                }));
            }
            startSignal.countDown();
            List<T> results = new ArrayList<>();
            for (Future<T> future : futures) {
                results.add(future.get(30, TimeUnit.SECONDS));
            }
            return results;
        }
        finally {
            pool.shutdownNow();
        }
    }
}
