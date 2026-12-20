package com.plass.booking;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;

import com.jayway.jsonpath.JsonPath;
import com.plass.event.Event;
import com.plass.event.Seat;
import com.plass.support.IntegrationTest;
import com.plass.user.User;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.hibernate.SessionFactory;
import jakarta.persistence.EntityManagerFactory;

@TestPropertySource(properties = "spring.jpa.properties.hibernate.generate_statistics=true")
class MyBookingsPaginationTest extends IntegrationTest {

    @Autowired
    private MockMvc mvc;

    @Autowired
    private BookingRepository bookingRepository;

    @Autowired
    private EntityManagerFactory entityManagerFactory;

    @Autowired
    private BookingProperties properties;

    @Test
    void firstPageHasTwentyBookingsByDefaultAndTotalsCoverAllOfThem() throws Exception {
        User user = data.user();
        createBookings(user, 25);

        String body = list(user, "");

        assertThat(JsonPath.<List<Object>>read(body, "$.content")).hasSize(20);
        assertThat(JsonPath.<Integer>read(body, "$.page")).isZero();
        assertThat(JsonPath.<Integer>read(body, "$.size")).isEqualTo(20);
        assertThat(JsonPath.<Number>read(body, "$.totalElements").longValue()).isEqualTo(25);
        assertThat(JsonPath.<Integer>read(body, "$.totalPages")).isEqualTo(2);
    }

    @Test
    void sizeAboveTheMaximumIsClampedToFifty() throws Exception {
        User user = data.user();
        createBookings(user, 3);

        String body = list(user, "?size=500");

        assertThat(JsonPath.<Integer>read(body, "$.size")).isEqualTo(50);
        assertThat(JsonPath.<List<Object>>read(body, "$.content")).hasSize(3);
    }

    @Test
    void sizeZeroIsRaisedToOne() throws Exception {
        User user = data.user();
        createBookings(user, 3);

        String body = list(user, "?size=0");

        assertThat(JsonPath.<Integer>read(body, "$.size")).isEqualTo(1);
        assertThat(JsonPath.<List<Object>>read(body, "$.content")).hasSize(1);
        assertThat(JsonPath.<Integer>read(body, "$.totalPages")).isEqualTo(3);
    }

    @Test
    void negativePageIsTreatedAsTheFirstPage() throws Exception {
        User user = data.user();
        createBookings(user, 3);

        String body = list(user, "?page=-1");

        assertThat(JsonPath.<Integer>read(body, "$.page")).isZero();
        assertThat(JsonPath.<List<Object>>read(body, "$.content")).hasSize(3);
    }

    @Test
    void bookingsAreNewestFirstWithNoDuplicatesOrGapsAcrossPages() throws Exception {
        User user = data.user();
        List<String> oldestToNewest = createBookings(user, 7);

        List<String> seen = new ArrayList<>();
        for (int page = 0; page < 3; page++) {
            seen.addAll(JsonPath.read(list(user, "?size=3&page=" + page), "$.content[*].reference"));
        }

        List<String> expected = new ArrayList<>(oldestToNewest);
        java.util.Collections.reverse(expected);
        assertThat(seen).containsExactlyElementsOf(expected);
        assertThat(new HashSet<>(seen)).hasSameSizeAs(seen);
    }

    @Test
    void bookingsCreatedAtTheSameInstantAreOrderedByIdDescendingWithoutOverlap() throws Exception {
        User user = data.user();
        List<String> created = createBookings(user, 4, Duration.ZERO);

        List<String> seen = new ArrayList<>();
        seen.addAll(JsonPath.read(list(user, "?size=2&page=0"), "$.content[*].reference"));
        seen.addAll(JsonPath.read(list(user, "?size=2&page=1"), "$.content[*].reference"));

        List<String> expected = new ArrayList<>(created);
        java.util.Collections.reverse(expected); // created in id order, so newest id first
        assertThat(seen).containsExactlyElementsOf(expected);
    }

    @Test
    void onlyTheCallersBookingsAreReturnedAndCounted() throws Exception {
        User user = data.user();
        User other = data.user();
        List<String> mine = createBookings(user, 2);
        List<String> theirs = createBookings(other, 5);

        String body = list(user, "");

        List<String> refs = JsonPath.read(body, "$.content[*].reference");
        assertThat(refs).containsExactlyInAnyOrderElementsOf(mine).doesNotContainAnyElementsOf(theirs);
        assertThat(JsonPath.<Number>read(body, "$.totalElements").longValue()).isEqualTo(2);
        assertThat(JsonPath.<Integer>read(body, "$.totalPages")).isEqualTo(1);
    }

    @Test
    void aPageBeyondTheLastIsEmptyWithCorrectTotals() throws Exception {
        User user = data.user();
        createBookings(user, 4);

        String body = list(user, "?size=3&page=5");

        assertThat(JsonPath.<List<Object>>read(body, "$.content")).isEmpty();
        assertThat(JsonPath.<Integer>read(body, "$.page")).isEqualTo(5);
        assertThat(JsonPath.<Number>read(body, "$.totalElements").longValue()).isEqualTo(4);
        assertThat(JsonPath.<Integer>read(body, "$.totalPages")).isEqualTo(2);
    }

    @Test
    void aUserWithNoBookingsGetsAnEmptyPage() throws Exception {
        String body = list(data.user(), "");

        assertThat(JsonPath.<List<Object>>read(body, "$.content")).isEmpty();
        assertThat(JsonPath.<Number>read(body, "$.totalElements").longValue()).isZero();
        assertThat(JsonPath.<Integer>read(body, "$.totalPages")).isZero();
    }

    @Test
    void everyItemKeepsItsSeatsWhenPaged() throws Exception {
        User user = data.user();
        createBookings(user, 3);

        String body = list(user, "?size=2");

        assertThat(JsonPath.<List<Object>>read(body, "$.content[*].seats[*]")).hasSize(4);
    }

    @Test
    void loadingAFullPageDoesNotIssueAQueryPerBooking() throws Exception {
        User user = data.user();
        createBookings(user, 20);
        var statistics = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
        statistics.clear();

        String body = list(user, "");

        assertThat(JsonPath.<List<Object>>read(body, "$.content")).hasSize(20);
        // Count + page + batched items + batched seats: a handful, never one query per booking (20+).
        assertThat(statistics.getPrepareStatementCount()).isLessThanOrEqualTo(8);
    }

    // ---- active bookings first ----

    @Test
    void anOlderActiveBookingIsFirstEvenWhenTwentyOneNewerInactiveOnesExist() throws Exception {
        clock.set(Instant.now().truncatedTo(ChronoUnit.SECONDS));
        User user = data.user();
        Event future = data.upcomingEvent();
        String active = add(user, future, Kind.CONFIRMED);
        clock.advance(Duration.ofSeconds(1));
        for (int i = 0; i < 7; i++) {
            add(user, data.upcomingEvent(), Kind.CANCELLED);
            add(user, data.upcomingEvent(), Kind.PENDING); // expires 10 minutes in, inactive after the jump below
            add(user, data.eventStartingIn(Duration.ofMinutes(30)), Kind.CONFIRMED); // started after the jump
            clock.advance(Duration.ofSeconds(1));
        }
        clock.advance(Duration.ofHours(1));

        String body = list(user, "");

        List<String> refs = JsonPath.read(body, "$.content[*].reference");
        assertThat(refs).hasSize(20);
        assertThat(refs.get(0)).isEqualTo(active);
        assertThat(JsonPath.<Number>read(body, "$.totalElements").longValue()).isEqualTo(22);
        assertThat(JsonPath.<Integer>read(body, "$.totalPages")).isEqualTo(2);
    }

    @Test
    void anUnexpiredPendingHoldIsActiveButOneExpiringExactlyNowIsNot() throws Exception {
        clock.set(Instant.now().truncatedTo(ChronoUnit.SECONDS));
        User user = data.user();
        Event future = data.upcomingEvent();
        String pending = add(user, future, Kind.PENDING);
        Instant expiresAt = bookingRepository.findAll().stream()
                .filter(b -> b.getReference().equals(pending)).findFirst().orElseThrow().getExpiresAt();
        clock.advance(Duration.ofSeconds(1));
        String confirmed = add(user, data.upcomingEvent(), Kind.CONFIRMED);
        clock.advance(Duration.ofSeconds(1));
        String cancelled = add(user, data.upcomingEvent(), Kind.CANCELLED);

        clock.set(expiresAt.minusMillis(1));
        assertThat(refs(user)).containsExactly(confirmed, pending, cancelled);

        clock.set(expiresAt);
        assertThat(refs(user)).containsExactly(confirmed, cancelled, pending);
    }

    @Test
    void ordersByCreatedAtThenIdDescendingWithinTheActiveGroupAndWithinTheRest() throws Exception {
        clock.set(Instant.now().truncatedTo(ChronoUnit.SECONDS));
        User user = data.user();
        String r1 = add(user, data.upcomingEvent(), Kind.CANCELLED);
        String a1 = add(user, data.upcomingEvent(), Kind.CONFIRMED);
        clock.advance(Duration.ofSeconds(1));
        String r2 = add(user, data.upcomingEvent(), Kind.CANCELLED);
        String a2 = add(user, data.upcomingEvent(), Kind.PENDING);
        clock.advance(Duration.ofSeconds(1));
        String r3 = add(user, data.upcomingEvent(), Kind.CANCELLED);
        String r4 = add(user, data.upcomingEvent(), Kind.CANCELLED);
        String a3 = add(user, data.upcomingEvent(), Kind.CONFIRMED);
        String a4 = add(user, data.upcomingEvent(), Kind.CONFIRMED);

        assertThat(refs(user)).containsExactly(a4, a3, a2, a1, r4, r3, r2, r1);
    }

    @Test
    void aConfirmedBookingMovesToTheSecondGroupOnceItsEventHasStarted() throws Exception {
        clock.set(Instant.now().truncatedTo(ChronoUnit.SECONDS));
        User user = data.user();
        Event soon = data.eventStartingIn(Duration.ofHours(1));
        String confirmed = add(user, soon, Kind.CONFIRMED);
        clock.advance(Duration.ofSeconds(1));
        String cancelled = add(user, data.upcomingEvent(), Kind.CANCELLED);

        assertThat(refs(user)).containsExactly(confirmed, cancelled);

        clock.set(soon.getStartsAt().minusMillis(1));
        assertThat(refs(user)).containsExactly(confirmed, cancelled);

        clock.set(soon.getStartsAt());
        assertThat(refs(user)).containsExactly(cancelled, confirmed);

        clock.set(soon.getStartsAt().plus(Duration.ofMinutes(5)));
        assertThat(refs(user)).containsExactly(cancelled, confirmed);
    }

    private enum Kind { PENDING, CONFIRMED, CANCELLED }

    private List<String> refs(User user) throws Exception {
        return JsonPath.read(list(user, ""), "$.content[*].reference");
    }

    /** Inserts one booking (two seats) in the given state, created at the current clock time. */
    private String add(User user, Event event, Kind kind) {
        Instant now = Instant.now(clock);
        String reference = UUID.randomUUID().toString().replace("-", "").substring(0, 12).toUpperCase();
        Booking booking = bookingRepository.save(Booking.hold(reference, user, event,
                data.seatsOf(event).subList(0, 2), now, properties.holdDuration()));
        if (kind == Kind.CONFIRMED) {
            booking.confirm("PAY-" + reference, now);
            bookingRepository.save(booking);
        } else if (kind == Kind.CANCELLED) {
            booking.cancel(now);
            bookingRepository.save(booking);
        }
        return reference;
    }

    private String list(User user, String query) throws Exception {
        return mvc.perform(get("/api/bookings" + query).header(HttpHeaders.AUTHORIZATION, data.bearerToken(user)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
    }

    /** One second apart, so creation order is also createdAt order. Returns references oldest first. */
    private List<String> createBookings(User user, int count) {
        return createBookings(user, count, Duration.ofSeconds(1));
    }

    /**
     * Inserts bookings straight through the repository (the hold limits would otherwise cap a user at 3),
     * each on its own event with two seats.
     */
    private List<String> createBookings(User user, int count, Duration gap) {
        List<String> references = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            Event event = data.upcomingEvent();
            List<Seat> seats = data.seatsOf(event).subList(0, 2);
            String reference = UUID.randomUUID().toString().replace("-", "").substring(0, 12).toUpperCase();
            bookingRepository.save(Booking.hold(reference, user, event, seats, java.time.Instant.now(clock),
                    properties.holdDuration()));
            references.add(reference);
            clock.advance(gap);
        }
        return references;
    }
}
