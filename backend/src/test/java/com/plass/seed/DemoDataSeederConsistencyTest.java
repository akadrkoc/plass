package com.plass.seed;

import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Base64;
import java.util.UUID;

import com.plass.support.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Runs the real seeder against a fresh, empty database of its own (the seeder skips a database that
 * already has users, and the shared one is full of other tests' data) and checks that the demo data is
 * internally consistent: seats, bookings, items and prices agree with each other.
 */
@SpringBootTest(properties = {
        "app.seed.enabled=true",
        "app.booking.expiry-check-interval-ms=3600000",
        "app.refund.retry-interval-ms=3600000"
})
// Closes this context (and its connection pool) afterwards: the shared Postgres has a connection limit.
@DirtiesContext
@Testcontainers(disabledWithoutDocker = true)
class DemoDataSeederConsistencyTest {

    private static final String DATABASE = "seed_" + UUID.randomUUID().toString().replace("-", "");

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) throws SQLException {
        IntegrationTest.POSTGRES.start(); // no-op if already running
        try (Connection admin = DriverManager.getConnection(IntegrationTest.POSTGRES.getJdbcUrl(),
                IntegrationTest.POSTGRES.getUsername(), IntegrationTest.POSTGRES.getPassword());
                Statement statement = admin.createStatement()) {
            statement.execute("create database " + DATABASE);
        }
        String url = IntegrationTest.POSTGRES.getJdbcUrl().replaceFirst(
                "/" + IntegrationTest.POSTGRES.getDatabaseName() + "(\\?|$)", "/" + DATABASE + "$1");
        registry.add("spring.datasource.url", () -> url);
        registry.add("spring.datasource.username", IntegrationTest.POSTGRES::getUsername);
        registry.add("spring.datasource.password", IntegrationTest.POSTGRES::getPassword);
        registry.add("spring.datasource.hikari.maximum-pool-size", () -> "2");
        byte[] secret = new byte[48];
        new SecureRandom().nextBytes(secret);
        registry.add("app.jwt.secret", () -> Base64.getEncoder().encodeToString(secret));
    }

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private DemoDataSeeder seeder;

    @Test
    void theSeederCreatesAnAdminAndPaidBookings() {
        assertThat(count("select count(*) from users where email = 'admin@plass.dev' and role = 'ADMIN'")).isEqualTo(1);
        assertThat(count("select count(*) from users where email = 'demo@plass.dev' and role = 'USER'")).isEqualTo(1);
        assertThat(count("select count(*) from bookings where status = 'CONFIRMED'")).isPositive();
        assertThat(count("select count(*) from events")).isPositive();
    }

    @Test
    void everyConfirmedBookingHasSoldSeatsAndEveryPendingOneHasHeldSeats() {
        assertThat(count("""
                select count(*) from booking_items i join bookings b on b.id = i.booking_id
                join seats s on s.id = i.seat_id
                where b.status = 'CONFIRMED' and s.status <> 'BOOKED'""")).isZero();
        assertThat(count("""
                select count(*) from booking_items i join bookings b on b.id = i.booking_id
                join seats s on s.id = i.seat_id
                where b.status = 'PENDING' and s.status <> 'HELD'""")).isZero();
    }

    @Test
    void noAvailableSeatIsReferencedByAnActiveBooking() {
        assertThat(count("""
                select count(*) from booking_items i join bookings b on b.id = i.booking_id
                join seats s on s.id = i.seat_id
                where b.status in ('CONFIRMED', 'PENDING') and s.status = 'AVAILABLE'""")).isZero();
    }

    @Test
    void everySoldOrHeldSeatBelongsToAnActiveBooking() {
        assertThat(count("""
                select count(*) from seats s
                where s.status = 'BOOKED' and not exists (
                    select 1 from booking_items i join bookings b on b.id = i.booking_id
                    where i.seat_id = s.id and b.status = 'CONFIRMED')""")).isZero();
        assertThat(count("""
                select count(*) from seats s
                where s.status = 'HELD' and not exists (
                    select 1 from booking_items i join bookings b on b.id = i.booking_id
                    where i.seat_id = s.id and b.status = 'PENDING')""")).isZero();
    }

    @Test
    void noSeatIsInTwoActiveBookings() {
        assertThat(count("""
                select count(*) from (
                    select i.seat_id from booking_items i join bookings b on b.id = i.booking_id
                    where b.status in ('CONFIRMED', 'PENDING')
                    group by i.seat_id having count(*) > 1) duplicated""")).isZero();
    }

    @Test
    void everyBookingTotalIsTheSumOfItsItems() {
        assertThat(count("""
                select count(*) from bookings b
                where b.total_amount <> (select coalesce(sum(i.price), 0) from booking_items i where i.booking_id = b.id)"""))
                .isZero();
        assertThat(count("select count(*) from bookings b where not exists (select 1 from booking_items i where i.booking_id = b.id)"))
                .isZero();
    }

    @Test
    void itemPricesMatchTheEventTierPricesAndAreWholeKroner() {
        assertThat(count("""
                select count(*) from booking_items i join bookings b on b.id = i.booking_id
                join seats s on s.id = i.seat_id join events e on e.id = b.event_id
                where s.event_id <> b.event_id
                   or i.price <> case s.tier when 'VIP' then e.vip_price when 'PREMIUM' then e.premium_price
                                             else e.standard_price end""")).isZero();
        assertThat(count("select count(*) from booking_items where price <> trunc(price)")).isZero();
        assertThat(count("""
                select count(*) from events where vip_price <> trunc(vip_price)
                   or premium_price <> trunc(premium_price) or standard_price <> trunc(standard_price)""")).isZero();
    }

    @Test
    void runningTheSeederAgainOnANonEmptyDatabaseChangesNothing() {
        long users = count("select count(*) from users");
        long bookings = count("select count(*) from bookings");
        long seats = count("select count(*) from seats");

        seeder.run(null);

        assertThat(count("select count(*) from users")).isEqualTo(users);
        assertThat(count("select count(*) from bookings")).isEqualTo(bookings);
        assertThat(count("select count(*) from seats")).isEqualTo(seats);
    }

    private long count(String sql) {
        Long value = jdbc.queryForObject(sql, Long.class);
        return value == null ? 0 : value;
    }
}
