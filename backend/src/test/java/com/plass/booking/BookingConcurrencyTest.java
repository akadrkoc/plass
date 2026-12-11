package com.plass.booking;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.sql.DataSource;

import com.jayway.jsonpath.JsonPath;
import com.plass.admin.AdminService;
import com.plass.common.ApiException;
import com.plass.event.Event;
import com.plass.event.SeatStatus;
import com.plass.payment.PaymentGateway;
import com.plass.support.DbLocks;
import com.plass.support.IntegrationTest;
import com.plass.user.User;
import org.junit.jupiter.api.Test;
import org.postgresql.util.PSQLException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * The key guarantees of the system: a seat can never be sold twice, even when many people
 * click "Reserve" on the same seat at exactly the same moment, and a booking is never charged twice,
 * even when "Pay" is clicked several times at once.
 */
class BookingConcurrencyTest extends IntegrationTest {

    private static final int THREADS = 20;

    @Autowired
    private BookingService bookingService;

    @Autowired
    private AdminService adminService;

    @MockitoSpyBean
    private PaymentGateway paymentGateway;

    @MockitoSpyBean
    private BookingReferenceGenerator referenceGenerator;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private DataSource dataSource;

    @Autowired
    private MockMvc mvc;

    @Test
    void onlyOneOfManySimultaneousRequestsGetsTheSeat() throws Exception {
        Event event = data.upcomingEvent();
        List<Long> seat = data.seatIds(event, "A1");
        List<User> users = new ArrayList<>();
        for (int i = 0; i < THREADS; i++) {
            users.add(data.user());
        }

        List<Boolean> results = runAtTheSameTime(users.stream()
                .map(user -> (Callable<Boolean>) () -> tryToHold(user, event, seat))
                .toList());

        assertThat(results).filteredOn(success -> success).hasSize(1);
        assertThat(data.seatsOf(event)).filteredOn(s -> s.label().equals("A1"))
                .singleElement().extracting(s -> s.getStatus()).isEqualTo(SeatStatus.HELD);
    }

    @Test
    void differentSeatsCanBeBookedInParallel() throws Exception {
        Event event = data.upcomingEvent();
        List<String> labels = List.of("A1", "A2", "B1", "B2", "C1", "C2");

        List<Callable<Boolean>> tasks = new ArrayList<>();
        for (String label : labels) {
            User user = data.user();
            List<Long> seat = data.seatIds(event, label);
            tasks.add(() -> tryToHold(user, event, seat));
        }

        assertThat(runAtTheSameTime(tasks)).containsOnly(true);
    }

    @Test
    void simultaneousPayClicksChargeTheCustomerOnlyOnce() throws Exception {
        Event event = data.upcomingEvent();
        User user = data.user();
        BookingResponse booking = bookingService.holdSeats(user.getId(),
                new HoldSeatsRequest(event.getId(), data.seatIds(event, "A1", "A2")));

        List<Callable<String>> clicks = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            clicks.add(() -> tryToPay(user, booking.id()));
        }

        assertThat(runAtTheSameTime(clicks))
                .containsOnlyOnce("PAID")
                .filteredOn(result -> !result.equals("PAID"))
                .containsOnly("BOOKING_NOT_PENDING");
        verify(paymentGateway, times(1)).charge(eq(booking.reference()), any());
        verify(paymentGateway, never()).refund(any(), any());
    }

    @Test
    void cancellingAnEventWhilePeopleArePayingRefundsEveryCharge() throws Exception {
        Event event = data.upcomingEvent();
        List<User> users = new ArrayList<>();
        List<Long> bookingIds = new ArrayList<>();
        for (String seat : List.of("A1", "A2", "A3", "A4", "B1", "B2")) {
            User user = data.user();
            users.add(user);
            bookingIds.add(bookingService.holdSeats(user.getId(),
                    new HoldSeatsRequest(event.getId(), data.seatIds(event, seat))).id());
        }

        List<Callable<String>> tasks = new ArrayList<>();
        tasks.add(() -> {
            adminService.cancelEvent(event.getId());
            return "EVENT_CANCELLED";
        });
        for (int i = 0; i < users.size(); i++) {
            User user = users.get(i);
            Long bookingId = bookingIds.get(i);
            tasks.add(() -> tryToPay(user, bookingId));
        }

        List<String> results = runAtTheSameTime(tasks);

        // The organiser's cancellation must always succeed, whatever the timing ...
        assertThat(results.getFirst()).isEqualTo("EVENT_CANCELLED");
        assertThat(results.subList(1, results.size())).allMatch(
                result -> List.of("PAID", "BOOKING_NOT_PENDING", "EVENT_CLOSED").contains(result));
        // ... every booking ends up cancelled ...
        for (int i = 0; i < users.size(); i++) {
            assertThat(bookingService.findMyBooking(users.get(i).getId(), bookingIds.get(i)).status())
                    .isEqualTo(BookingStatus.CANCELLED);
        }
        // ... and everyone who managed to pay gets their money back.
        assertThat(invocations("refund")).isEqualTo(invocations("charge"));
    }

    /**
     * The race behind "a paid ticket for a cancelled event that is never refunded": the organiser's cancel
     * has scanned the bookings (and is waiting for one payment), and only then does someone hold and pay
     * a new seat. Once the cancel is running, the event must already be closed for new holds.
     */
    @Test
    void aHoldRequestedWhileTheEventIsBeingCancelledIsRefusedAndNothingStaysPaid() throws Exception {
        Event event = data.upcomingEvent();
        User payer = data.user();
        User latecomer = data.user();
        BookingResponse slow = bookingService.holdSeats(payer.getId(),
                new HoldSeatsRequest(event.getId(), data.seatIds(event, "A1")));
        PausedCharge pause = pauseChargeOf(slow.reference());
        ExecutorService pool = Executors.newFixedThreadPool(3);
        try {
            Future<String> paying = pool.submit(() -> tryToPay(payer, slow.id()));
            assertThat(pause.entered.await(10, TimeUnit.SECONDS)).as("payment reached the gateway").isTrue();

            Future<String> cancelling = pool.submit(() -> tryToCancelEvent(event));
            DbLocks.awaitLockWaiters(jdbc, 1, DbLocks.BOOKINGS); // the cancel waits for the payment in progress

            Future<String> holdingAndPaying = pool.submit(() -> {
                try {
                    BookingResponse hold = bookingService.holdSeats(latecomer.getId(),
                            new HoldSeatsRequest(event.getId(), data.seatIds(event, "A2")));
                    return tryToPay(latecomer, hold.id());
                }
                catch (ApiException ex) {
                    return ex.getCode();
                }
            });
            // Either the late hold runs to the end (the bug), or it waits behind the cancel (the fix).
            boolean settled = DbLocks.pollUntil(() -> holdingAndPaying.isDone()
                    || DbLocks.lockWaiters(jdbc, DbLocks.EVENTS) >= 1);
            assertThat(settled).as("late hold finished or waits on the event row; lock waiters: %s",
                    DbLocks.currentWaiters(jdbc)).isTrue();
            pause.release.countDown();

            assertThat(paying.get(30, TimeUnit.SECONDS)).isEqualTo("PAID");
            assertThat(cancelling.get(30, TimeUnit.SECONDS)).isEqualTo("OK");
            assertThat(holdingAndPaying.get(30, TimeUnit.SECONDS)).isEqualTo("EVENT_CLOSED");
        }
        finally {
            pause.release.countDown();
            pool.shutdownNow();
        }

        assertThat(countBookings(event, "CONFIRMED") + countBookings(event, "PENDING")).isZero();
        assertThat(invocations("charge")).isEqualTo(1);
        assertThat(invocations("refund")).isEqualTo(1);
    }

    @Test
    void ofTwoSimultaneousEventCancellationsOnlyOneSucceedsAndEveryChargeIsRefundedOnce() throws Exception {
        Event event = data.upcomingEvent();
        User user = data.user();
        BookingResponse alreadyPaid = bookingService.holdSeats(user.getId(),
                new HoldSeatsRequest(event.getId(), data.seatIds(event, "A1")));
        bookingService.pay(user.getId(), alreadyPaid.id());
        User payer = data.user();
        BookingResponse slow = bookingService.holdSeats(payer.getId(),
                new HoldSeatsRequest(event.getId(), data.seatIds(event, "A2")));
        PausedCharge pause = pauseChargeOf(slow.reference());
        ExecutorService pool = Executors.newFixedThreadPool(3);
        String first;
        String second;
        try {
            Future<String> paying = pool.submit(() -> tryToPay(payer, slow.id()));
            assertThat(pause.entered.await(10, TimeUnit.SECONDS)).as("payment reached the gateway").isTrue();
            Future<String> firstCancel = pool.submit(() -> tryToCancelEvent(event));
            DbLocks.awaitLockWaiters(jdbc, 1, DbLocks.BOOKINGS);
            Future<String> secondCancel = pool.submit(() -> tryToCancelEvent(event));
            DbLocks.awaitLockWaiters(jdbc, 1, DbLocks.EVENTS);
            pause.release.countDown();

            assertThat(paying.get(30, TimeUnit.SECONDS)).isEqualTo("PAID");
            first = firstCancel.get(30, TimeUnit.SECONDS);
            second = secondCancel.get(30, TimeUnit.SECONDS);
        }
        finally {
            pause.release.countDown();
            pool.shutdownNow();
        }

        assertThat(first).isEqualTo("OK");
        assertThat(second).isEqualTo("EVENT_ALREADY_CANCELLED");
        assertThat(countBookings(event, "CANCELLED")).isEqualTo(2);
        assertThat(invocations("charge")).isEqualTo(2);
        List<String> charged = jdbc.queryForList(
                "select payment_reference from bookings where event_id = ? and payment_reference is not null",
                String.class, event.getId());
        List<Object> refunded = mockingDetails(paymentGateway).getInvocations().stream()
                .filter(invocation -> invocation.getMethod().getName().equals("refund"))
                .map(invocation -> invocation.getArgument(0))
                .toList();
        assertThat(charged).hasSize(2);
        assertThat(refunded).containsExactlyInAnyOrderElementsOf(charged);
    }

    /** A cancel arriving while a hold is in flight waits for it, then cancels the new hold as well. */
    @Test
    void cancellingAnEventWaitsForAHoldInProgressAndCancelsItToo() throws Exception {
        Event event = data.upcomingEvent();
        User user = data.user();
        BookingResponse previous = bookingService.holdSeats(user.getId(),
                new HoldSeatsRequest(event.getId(), data.seatIds(event, "A1")));
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(invocation -> {
            entered.countDown();
            release.await();
            return invocation.callRealMethod();
        }).when(referenceGenerator).next();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        BookingResponse replacement;
        try {
            Future<BookingResponse> holding = pool.submit(() -> bookingService.holdSeats(user.getId(),
                    new HoldSeatsRequest(event.getId(), data.seatIds(event, "A2"))));
            assertThat(entered.await(10, TimeUnit.SECONDS)).as("hold reached the reference generator").isTrue();

            Future<String> cancelling = pool.submit(() -> tryToCancelEvent(event));
            DbLocks.awaitLockWaiters(jdbc, 1, DbLocks.EVENTS);
            release.countDown();

            replacement = holding.get(30, TimeUnit.SECONDS);
            assertThat(cancelling.get(30, TimeUnit.SECONDS)).isEqualTo("OK");
        }
        finally {
            release.countDown();
            pool.shutdownNow();
        }

        assertThat(bookingService.findMyBooking(user.getId(), replacement.id()).status())
                .isEqualTo(BookingStatus.CANCELLED);
        assertThat(bookingService.findMyBooking(user.getId(), previous.id()).status())
                .isEqualTo(BookingStatus.CANCELLED);
        assertThat(jdbc.queryForObject("select count(*) from seats where event_id = ? and status <> 'AVAILABLE'",
                Integer.class, event.getId())).isZero();
        assertThat(tryToPay(user, replacement.id())).isEqualTo("BOOKING_NOT_PENDING");
    }

    /**
     * Foreign-key checks of booking inserts take FOR KEY SHARE on the event row. The cancel must hold a
     * real FOR UPDATE (not FOR NO KEY UPDATE), so that even an insert that skips the hold's FOR SHARE waits.
     */
    @Test
    void cancellingAnEventBlocksEvenForeignKeyChecksOnTheEventRow() throws Exception {
        Event event = data.upcomingEvent();
        User payer = data.user();
        BookingResponse slow = bookingService.holdSeats(payer.getId(),
                new HoldSeatsRequest(event.getId(), data.seatIds(event, "A1")));
        PausedCharge pause = pauseChargeOf(slow.reference());
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<String> paying = pool.submit(() -> tryToPay(payer, slow.id()));
            assertThat(pause.entered.await(10, TimeUnit.SECONDS)).as("payment reached the gateway").isTrue();
            Future<String> cancelling = pool.submit(() -> tryToCancelEvent(event));
            DbLocks.awaitLockWaiters(jdbc, 1, DbLocks.BOOKINGS); // the cancel now holds the event lock

            assertThatThrownBy(() -> jdbc.queryForList(
                    "select 1 from events where id = ? for key share nowait", event.getId()))
                    .hasRootCauseInstanceOf(PSQLException.class)
                    .rootCause().extracting(cause -> ((PSQLException) cause).getSQLState()).isEqualTo("55P03");

            pause.release.countDown();
            assertThat(paying.get(30, TimeUnit.SECONDS)).isEqualTo("PAID");
            assertThat(cancelling.get(30, TimeUnit.SECONDS)).isEqualTo("OK");
        }
        finally {
            pause.release.countDown();
            pool.shutdownNow();
        }
    }

    /**
     * A user cancel must queue behind a payment in flight on the booking row lock (not fail on a version
     * conflict), then see the PAID booking and cancel and refund it: exactly one refund of the one charge.
     */
    @Test
    void aUserCancelRacingAPaymentWaitsForItAndThenRefundsTheCharge() throws Exception {
        Event event = data.upcomingEvent();
        User user = data.user();
        BookingResponse booking = bookingService.holdSeats(user.getId(),
                new HoldSeatsRequest(event.getId(), data.seatIds(event, "A1", "A2")));
        PausedCharge pause = pauseChargeOf(booking.reference());
        ExecutorService pool = Executors.newFixedThreadPool(2);
        String payResult;
        String cancelResult;
        try {
            Future<String> paying = pool.submit(() -> tryToPay(user, booking.id()));
            assertThat(pause.entered.await(10, TimeUnit.SECONDS)).as("payment reached the gateway").isTrue();
            Future<String> cancelling = pool.submit(() -> tryToCancel(user, booking.id()));
            DbLocks.awaitLockWaiters(jdbc, 1, "%bookings%");
            pause.release.countDown();

            payResult = paying.get(10, TimeUnit.SECONDS);
            cancelResult = cancelling.get(10, TimeUnit.SECONDS);
        }
        finally {
            pause.release.countDown();
            pool.shutdownNow();
        }

        assertThat(payResult).isEqualTo("PAID");
        assertThat(cancelResult).isEqualTo("OK");
        assertThat(countBookings(event, "CANCELLED")).isEqualTo(1);
        assertThat(jdbc.queryForObject("select count(*) from seats where event_id = ? and status <> 'AVAILABLE'",
                Integer.class, event.getId())).isZero();
        assertThat(invocations("charge")).isEqualTo(1);
        assertThat(refundedTransactionIds()).containsExactlyInAnyOrderElementsOf(chargedReferences(event));
        assertThat(refundedTransactionIds()).hasSize(1);
    }

    @Test
    void ofTwoSimultaneousUserCancelsOnlyOneSucceedsAndTheChargeIsRefundedOnce() throws Exception {
        Event event = data.upcomingEvent();
        User user = data.user();
        BookingResponse paid = bookingService.holdSeats(user.getId(),
                new HoldSeatsRequest(event.getId(), data.seatIds(event, "A1", "A2")));
        bookingService.pay(user.getId(), paid.id());
        ExecutorService pool = Executors.newFixedThreadPool(2);
        List<String> results;
        try (DbLocks.HeldLock lock = DbLocks.holdRowLock(dataSource,
                "select 1 from bookings where id = ? for update", paid.id())) {
            Future<String> first = pool.submit(() -> tryToCancel(user, paid.id()));
            Future<String> second = pool.submit(() -> tryToCancel(user, paid.id()));
            DbLocks.awaitLockWaiters(jdbc, 2, "%bookings%");
            lock.close();

            results = List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS));
        }
        finally {
            pool.shutdownNow();
        }

        assertThat(results).containsExactlyInAnyOrder("OK", "NOT_CANCELLABLE");
        assertThat(refundedTransactionIds()).containsExactlyElementsOf(chargedReferences(event));
        assertThat(refundedTransactionIds()).hasSize(1);
    }

    @Test
    void aUserCancelThenAnEventCancelOnTheSameBookingRefundTheChargeOnce() throws Exception {
        aUserCancelAndAnEventCancelRaceForOneBooking(true);
    }

    @Test
    void anEventCancelThenAUserCancelOnTheSameBookingRefundTheChargeOnce() throws Exception {
        aUserCancelAndAnEventCancelRaceForOneBooking(false);
    }

    private void aUserCancelAndAnEventCancelRaceForOneBooking(boolean userCancelStartsFirst) throws Exception {
        Event event = data.upcomingEvent();
        User user = data.user();
        BookingResponse paid = bookingService.holdSeats(user.getId(),
                new HoldSeatsRequest(event.getId(), data.seatIds(event, "A1", "A2")));
        bookingService.pay(user.getId(), paid.id());
        ExecutorService pool = Executors.newFixedThreadPool(2);
        String eventCancel;
        String userCancel;
        try (DbLocks.HeldLock lock = DbLocks.holdRowLock(dataSource,
                "select 1 from bookings where id = ? for update", paid.id())) {
            Future<String> userCancelling;
            Future<String> eventCancelling;
            if (userCancelStartsFirst) {
                userCancelling = pool.submit(() -> tryToCancel(user, paid.id()));
                DbLocks.awaitLockWaiters(jdbc, 1, "%bookings%");
                eventCancelling = pool.submit(() -> tryToCancelEvent(event));
            }
            else {
                eventCancelling = pool.submit(() -> tryToCancelEvent(event));
                DbLocks.awaitLockWaiters(jdbc, 1, "%bookings%");
                userCancelling = pool.submit(() -> tryToCancel(user, paid.id()));
            }
            DbLocks.awaitLockWaiters(jdbc, 2, "%bookings%");
            lock.close();

            eventCancel = eventCancelling.get(10, TimeUnit.SECONDS);
            userCancel = userCancelling.get(10, TimeUnit.SECONDS);
        }
        finally {
            pool.shutdownNow();
        }

        assertThat(eventCancel).isEqualTo("OK");
        assertThat(userCancel).isIn("OK", "NOT_CANCELLABLE");
        assertThat(countBookings(event, "CANCELLED")).isEqualTo(1);
        assertThat(refundedTransactionIds()).containsExactlyElementsOf(chargedReferences(event));
        assertThat(refundedTransactionIds()).hasSize(1);
    }

    /**
     * The clock must be read after the booking lock is obtained: a payment that waited for the lock past
     * the end of the hold must be refused, not charged.
     */
    @Test
    void aPaymentThatWaitedForTheLockUntilAfterTheHoldExpiredIsRefusedAndNotCharged() throws Exception {
        Event event = data.upcomingEvent();
        User user = data.user();
        BookingResponse booking = bookingService.holdSeats(user.getId(),
                new HoldSeatsRequest(event.getId(), data.seatIds(event, "A1")));
        ExecutorService pool = Executors.newFixedThreadPool(1);
        String result;
        try (DbLocks.HeldLock lock = DbLocks.holdRowLock(dataSource,
                "select 1 from bookings where id = ? for update", booking.id())) {
            Future<String> paying = pool.submit(() -> tryToPay(user, booking.id()));
            DbLocks.awaitLockWaiters(jdbc, 1, "%from bookings%");
            clock.set(booking.expiresAt().plus(Duration.ofSeconds(1)));
            lock.close();

            result = paying.get(10, TimeUnit.SECONDS);
        }
        finally {
            pool.shutdownNow();
        }

        assertThat(result).isEqualTo("HOLD_EXPIRED");
        verify(paymentGateway, never()).charge(any(), any());
    }

    // ---- per-user hold limits: races ----

    /**
     * Two parallel holds of one user on one event used to both pass the "replace my previous hold" step
     * (neither saw the other's uncommitted hold) and leave two PENDING holds. The user lock serialises them:
     * losers get 409 TRY_AGAIN at once, never SEATS_UNAVAILABLE or a 500.
     */
    @Test
    void parallelHoldsOfOneUserOnOneEventLeaveExactlyOnePendingHold() throws Exception {
        Event event = data.upcomingEvent();
        User user = data.user();
        List<String> labels = List.of("A1", "A2", "A3", "A4", "B1", "B2", "B3", "B4", "C1", "C2");
        List<Callable<String>> tasks = new ArrayList<>();
        for (String label : labels) {
            tasks.add(() -> holdViaApi(user, event, label));
        }

        List<String> results = runAtTheSameTime(tasks);

        assertThat(jdbc.queryForObject("select count(*) from bookings where user_id = ? and event_id = ? and status = 'PENDING'",
                Integer.class, user.getId(), event.getId())).isEqualTo(1);
        assertThat(jdbc.queryForObject("select count(*) from seats where event_id = ? and status = 'HELD'",
                Integer.class, event.getId())).isEqualTo(1);
        assertThat(jdbc.queryForObject("""
                select count(*) from seats s join booking_items i on i.seat_id = s.id join bookings b on b.id = i.booking_id
                where s.event_id = ? and s.status = 'HELD' and b.status = 'PENDING' and b.user_id = ?
                """, Integer.class, event.getId(), user.getId())).isEqualTo(1);
        assertThat(results).contains("CREATED").isSubsetOf("CREATED", "TRY_AGAIN");
    }

    @Test
    void parallelHoldsOfOneUserOnDifferentEventsNeverExceedTheActiveHoldLimit() throws Exception {
        User user = data.user();
        for (int i = 0; i < 2; i++) {
            Event event = data.upcomingEvent();
            bookingService.holdSeats(user.getId(), new HoldSeatsRequest(event.getId(), data.seatIds(event, "A1")));
        }
        List<Callable<String>> tasks = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            Event event = data.upcomingEvent();
            tasks.add(() -> holdViaApi(user, event, "A1"));
        }

        List<String> results = runAtTheSameTime(tasks);

        // The first request to lock the user takes the one free slot; every other one is refused.
        assertThat(jdbc.queryForObject("select count(*) from bookings where user_id = ? and status = 'PENDING'",
                Integer.class, user.getId())).isEqualTo(3);
        assertThat(results).isSubsetOf("CREATED", "HOLD_LIMIT_REACHED", "TRY_AGAIN");
        assertThat(results).filteredOn(result -> result.equals("CREATED")).hasSize(1);
    }

    /** The user lock is NOWAIT: while another hold of the same user is in flight, this one fails at once. */
    @Test
    void aSecondHoldOfTheSameUserFailsImmediatelyWhileAnotherIsInProgress() throws Exception {
        User user = data.user();
        Event first = data.upcomingEvent();
        Event second = data.upcomingEvent();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean pausedOnce = new AtomicBoolean();
        doAnswer(invocation -> {
            if (pausedOnce.compareAndSet(false, true)) {
                entered.countDown();
                release.await();
            }
            return invocation.callRealMethod();
        }).when(referenceGenerator).next();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        String firstResult;
        String secondResult;
        try {
            Future<String> holding = pool.submit(() -> holdViaApi(user, first, "A1"));
            assertThat(entered.await(10, TimeUnit.SECONDS)).as("hold reached the reference generator").isTrue();

            // Bounded wait much shorter than app.db.lock-timeout (30s): NOWAIT must not queue.
            secondResult = pool.submit(() -> holdViaApi(user, second, "A1")).get(5, TimeUnit.SECONDS);
            release.countDown();
            firstResult = holding.get(30, TimeUnit.SECONDS);
        }
        finally {
            release.countDown();
            pool.shutdownNow();
        }

        assertThat(secondResult).isEqualTo("TRY_AGAIN");
        assertThat(firstResult).isEqualTo("CREATED");
        assertThat(data.seatsOf(second)).allMatch(seat -> seat.getStatus() == SeatStatus.AVAILABLE);
    }

    @Test
    void twoParallelHoldsCannotPushConfirmedPlusHeldSeatsOverTheSeatLimit() throws Exception {
        Event event = data.upcomingEvent();
        User user = data.user();
        BookingResponse confirmed = bookingService.holdSeats(user.getId(),
                new HoldSeatsRequest(event.getId(), data.seatIds(event, "A1", "A2", "A3", "A4")));
        bookingService.pay(user.getId(), confirmed.id());

        List<String> results = runAtTheSameTime(List.of(
                () -> holdViaApi(user, event, "B1", "B2"),
                () -> holdViaApi(user, event, "B3", "B4")));

        assertThat(jdbc.queryForObject("""
                select count(*) from booking_items i join bookings b on b.id = i.booking_id
                where b.user_id = ? and b.event_id = ? and b.status in ('CONFIRMED', 'PENDING')
                """, Integer.class, user.getId(), event.getId())).isLessThanOrEqualTo(6);
        assertThat(results).contains("CREATED").isSubsetOf("CREATED", "TRY_AGAIN");
    }

    /**
     * A new hold on the same event must wait for the payment of the user's previous hold (it locks that
     * booking), not cancel a hold that is being paid. Afterwards the paid seats count towards the limit.
     */
    @Test
    void aNewHoldWaitsForThePaymentOfThePreviousHoldAndThenCountsItsSeats() throws Exception {
        Event event = data.upcomingEvent();
        User user = data.user();
        BookingResponse paying = bookingService.holdSeats(user.getId(),
                new HoldSeatsRequest(event.getId(), data.seatIds(event, "A1", "A2", "A3", "A4")));
        PausedCharge pause = pauseChargeOf(paying.reference());
        ExecutorService pool = Executors.newFixedThreadPool(2);
        String payResult;
        String holdResult;
        try {
            Future<String> payment = pool.submit(() -> tryToPay(user, paying.id()));
            assertThat(pause.entered.await(10, TimeUnit.SECONDS)).as("payment reached the gateway").isTrue();

            Future<String> holding = pool.submit(() -> holdViaApi(user, event, "B1", "B2", "B3"));
            DbLocks.awaitLockWaiters(jdbc, 1, DbLocks.BOOKINGS); // the hold waits for the booking being paid
            pause.release.countDown();

            payResult = payment.get(30, TimeUnit.SECONDS);
            holdResult = holding.get(30, TimeUnit.SECONDS);
        }
        finally {
            pause.release.countDown();
            pool.shutdownNow();
        }

        assertThat(payResult).isEqualTo("PAID");
        assertThat(holdResult).isEqualTo("SEAT_LIMIT_REACHED"); // 4 paid + 3 new > 6
        assertThat(countBookings(event, "CONFIRMED")).isEqualTo(1);
        assertThat(countBookings(event, "CANCELLED")).isZero();
        assertThat(jdbc.queryForObject("select count(*) from seats where event_id = ? and status = 'BOOKED'",
                Integer.class, event.getId())).isEqualTo(4);
        assertThat(invocations("charge")).isEqualTo(1);
        assertThat(invocations("refund")).isZero();
        assertThat(jdbc.queryForObject("select count(*) from refund_requests where booking_id = ?",
                Integer.class, paying.id())).isZero();
    }

    /**
     * A raw FOR NO KEY UPDATE on the user's row (it does not block the booking insert's foreign-key check,
     * so only the hold's own NOWAIT lock can run into it) is reported by the API as 409 TRY_AGAIN, at once.
     */
    @Test
    void aHoldWhileTheUserRowIsLockedAnswersTryAgainAndHoldsNothing() throws Exception {
        Event event = data.upcomingEvent();
        User user = data.user();
        String result;
        try (DbLocks.HeldLock lock = DbLocks.holdRowLock(dataSource,
                "select 1 from users where id = ? for no key update", user.getId())) {
            result = holdViaApi(user, event, "A1");
        }

        assertThat(result).isEqualTo("TRY_AGAIN");
        assertThat(data.seatsOf(event)).allMatch(seat -> seat.getStatus() == SeatStatus.AVAILABLE);
        assertThat(holdViaApi(user, event, "A1")).isEqualTo("CREATED");
    }

    /** Result of POST /api/bookings: "CREATED" or the problem-detail code ("HTTP_<status>" if it has none). */
    private String holdViaApi(User user, Event event, String... labels) throws Exception {
        String seatIds = data.seatIds(event, labels).stream().map(String::valueOf)
                .collect(java.util.stream.Collectors.joining(","));
        MvcResult result = mvc.perform(post("/api/bookings")
                .header(HttpHeaders.AUTHORIZATION, data.bearerToken(user))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"eventId\": %d, \"seatIds\": [%s]}".formatted(event.getId(), seatIds))).andReturn();
        int status = result.getResponse().getStatus();
        if (status == 201) {
            return "CREATED";
        }
        try {
            return JsonPath.read(result.getResponse().getContentAsString(), "$.code");
        }
        catch (RuntimeException ex) {
            return "HTTP_" + status;
        }
    }

    private String tryToCancel(User user, Long bookingId) {
        try {
            bookingService.cancel(user.getId(), bookingId);
            return "OK";
        }
        catch (ApiException ex) {
            return ex.getCode();
        }
        catch (RuntimeException ex) {
            return ex.getClass().getSimpleName();
        }
    }

    private List<Object> refundedTransactionIds() {
        return mockingDetails(paymentGateway).getInvocations().stream()
                .filter(invocation -> invocation.getMethod().getName().equals("refund"))
                .map(invocation -> invocation.getArgument(0))
                .toList();
    }

    private List<String> chargedReferences(Event event) {
        return jdbc.queryForList(
                "select payment_reference from bookings where event_id = ? and payment_reference is not null",
                String.class, event.getId());
    }

    private record PausedCharge(CountDownLatch entered, CountDownLatch release) {
    }

    /** Makes the gateway block inside charge() for this booking only, so its payment stays in flight. */
    private PausedCharge pauseChargeOf(String bookingReference) {
        PausedCharge pause = new PausedCharge(new CountDownLatch(1), new CountDownLatch(1));
        doAnswer(invocation -> {
            pause.entered.countDown();
            pause.release.await();
            return invocation.callRealMethod();
        }).when(paymentGateway).charge(eq(bookingReference), any());
        return pause;
    }

    private String tryToCancelEvent(Event event) {
        try {
            adminService.cancelEvent(event.getId());
            return "OK";
        }
        catch (ApiException ex) {
            return ex.getCode();
        }
    }

    private int countBookings(Event event, String status) {
        Integer count = jdbc.queryForObject("select count(*) from bookings where event_id = ? and status = ?",
                Integer.class, event.getId(), status);
        return count == null ? 0 : count;
    }

    private long invocations(String method) {
        return mockingDetails(paymentGateway).getInvocations().stream()
                .filter(invocation -> invocation.getMethod().getName().equals(method))
                .count();
    }

    private String tryToPay(User user, Long bookingId) {
        try {
            bookingService.pay(user.getId(), bookingId);
            return "PAID";
        }
        catch (ApiException ex) {
            return ex.getCode();
        }
    }

    private boolean tryToHold(User user, Event event, List<Long> seatIds) {
        try {
            bookingService.holdSeats(user.getId(), new HoldSeatsRequest(event.getId(), seatIds));
            return true;
        }
        catch (SeatsUnavailableException ex) {
            return false;
        }
    }

    /** Starts all tasks together using a latch, so they really race for the same rows. */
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
                results.add(future.get(30, TimeUnit.SECONDS)); // any unexpected exception fails the test
            }
            return results;
        }
        finally {
            pool.shutdownNow();
        }
    }
}
