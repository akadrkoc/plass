package com.plass.support;

import java.security.SecureRandom;
import java.util.Base64;

import com.plass.auth.LoginThrottle;
import com.plass.auth.TokenService;
import com.plass.event.EventService;
import com.plass.event.SeatRepository;
import com.plass.user.UserRepository;
import com.plass.venue.VenueRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Base class for tests that need the full application and a real PostgreSQL database.
 * <p>
 * The database runs in Docker via Testcontainers: one container is shared by all test classes. Spring
 * contexts are cached per configuration, so classes with different mock/spy beans get their own context
 * (all pointing at the same container). Without Docker these tests are skipped instead of failing.
 */
@SpringBootTest(properties = {
        "app.seed.enabled=false",
        "app.booking.expiry-check-interval-ms=3600000",
        // Same for the refund retry job: tests call retryDueRefunds() themselves, with the MutableClock.
        "app.refund.retry-interval-ms=3600000",
        // Generous so that tests which pause a payment on purpose are safe on slow CI; LockTimeoutTest
        // overrides it with a tiny value to prove that a blocked request gives up and answers 409.
        "app.db.lock-timeout=30s"
})
@AutoConfigureMockMvc
@Import(IntegrationTest.TestBeans.class)
@Testcontainers(disabledWithoutDocker = true)
public abstract class IntegrationTest {

    /** Random per JVM, never committed: a literal test secret could be copied into a real deployment. */
    private static final String JWT_SECRET = randomSecret();

    // Must match the postgres image pinned in docker-compose.yml.
    public static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(DockerImageName
            .parse("postgres:17.12-alpine@sha256:69bacad2d537e24ac7f3e54cf875c3f0c2e8a985a40db3f63d27ab777748cd67")
            .asCompatibleSubstituteFor("postgres"))
            // About ten cached Spring contexts, each with its own pool: stay well under the connection limit.
            .withCommand("postgres", "-c", "fsync=off", "-c", "max_connections=300");

    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry registry) {
        POSTGRES.start(); // no-op if already running
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("app.jwt.secret", () -> JWT_SECRET);
        // Pools start with one connection and grow on demand (maximum-pool-size is left alone: concurrency
        // tests need parallel connections), so idle cached contexts hold almost nothing.
        registry.add("spring.datasource.hikari.minimum-idle", () -> "1");
    }

    private static String randomSecret() {
        byte[] bytes = new byte[48];
        new SecureRandom().nextBytes(bytes);
        return Base64.getEncoder().encodeToString(bytes);
    }

    @Autowired
    protected TestDataFactory data;

    @Autowired
    protected MutableClock clock;

    @Autowired
    private LoginThrottle loginThrottle;

    /** The throttle is in-memory state shared by every test of a cached context: start each test clean. */
    @BeforeEach
    void clearLoginThrottle() {
        loginThrottle.clear();
    }

    @AfterEach
    void resetClock() {
        clock.reset();
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class TestBeans {

        @Bean
        @Primary
        MutableClock testClock() {
            return new MutableClock();
        }

        @Bean
        TestDataFactory testDataFactory(UserRepository userRepository, VenueRepository venueRepository,
                SeatRepository seatRepository, EventService eventService, TokenService tokenService,
                PasswordEncoder passwordEncoder, MutableClock clock) {
            return new TestDataFactory(userRepository, venueRepository, seatRepository, eventService,
                    tokenService, passwordEncoder, clock);
        }
    }
}
