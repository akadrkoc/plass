package com.plass.booking;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import javax.sql.DataSource;

import com.plass.event.Event;
import com.plass.payment.PaymentGateway;
import com.plass.payment.PaymentResult;
import com.plass.support.DbLocks;
import com.plass.support.IntegrationTest;
import com.plass.user.User;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * A request that cannot get a database lock quickly must give up and answer 409 TRY_AGAIN instead of
 * hanging a server thread (and a pooled connection) for as long as the other transaction runs. The locks
 * are held on raw connections, so the waiting is real PostgreSQL behaviour. This class has its own
 * context with a 300 ms lock timeout; every call that could hang is bounded so a failure is reported
 * instead of freezing the build.
 */
@TestPropertySource(properties = "app.db.lock-timeout=300ms")
class LockTimeoutTest extends IntegrationTest {

    private static final String LOCK_BOOKING = "select 1 from bookings where id = ? for update";

    @Autowired
    private MockMvc mvc;

    @Autowired
    private BookingService bookingService;

    @Autowired
    private BookingExpiryJob expiryJob;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private DataSource dataSource;

    @MockitoSpyBean
    private PaymentGateway paymentGateway;

    private final ExecutorService pool = Executors.newFixedThreadPool(3);

    @AfterEach
    void stopPool() {
        pool.shutdownNow();
    }

    @Test
    void aSecondPaymentForABookingThatIsBeingPaidAnswersTryAgainInsteadOfWaiting() throws Exception {
        Event event = data.upcomingEvent();
        User user = data.user();
        BookingResponse booking = hold(user, event, "A1", "A2");
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(invocation -> {
            entered.countDown();
            release.await();
            return invocation.callRealMethod();
        }).when(paymentGateway).charge(eq(booking.reference()), any());
        try {
            Future<String> firstPay = pool.submit(() -> tryToPay(user, booking.id()));
            assertThat(entered.await(10, TimeUnit.SECONDS)).as("first payment reached the gateway").isTrue();

            MvcResult second = bounded(() -> payRequest(user, booking.id()));

            assertThat(second.getResponse().getStatus()).isEqualTo(409);
            assertThat(second.getResponse().getContentAsString()).contains("\"code\":\"TRY_AGAIN\"");
            verify(paymentGateway, times(1)).charge(eq(booking.reference()), any());

            release.countDown();
            assertThat(firstPay.get(10, TimeUnit.SECONDS)).isEqualTo("PAID");
        }
        finally {
            release.countDown();
        }

        assertThat(status(booking)).isEqualTo("CONFIRMED");
        verify(paymentGateway, never()).refund(any(), any());
    }

    /** The lock timeout can also strike at commit, after the card was charged: the charge is refunded. */
    @Test
    void aPaymentThatCannotCommitBecauseOfALockTimeoutIsRefundedAndAnswersTryAgain() throws Exception {
        Event event = data.upcomingEvent();
        User user = data.user();
        BookingResponse booking = hold(user, event, "A1", "A2");
        List<Long> seatIds = data.seatIds(event, "A1", "A2");
        AtomicReference<String> transactionId = new AtomicReference<>();
        doAnswer(invocation -> {
            PaymentResult result = (PaymentResult) invocation.callRealMethod();
            transactionId.set(result.transactionId());
            return result;
        }).when(paymentGateway).charge(eq(booking.reference()), any());

        MvcResult response;
        try (DbLocks.HeldLock lock = DbLocks.holdRowLock(dataSource,
                "select 1 from seats where id = ? for update", seatIds.getFirst())) {
            response = bounded(() -> payRequest(user, booking.id()));
        }

        assertThat(response.getResponse().getStatus()).isEqualTo(409);
        assertThat(response.getResponse().getContentAsString()).contains("\"code\":\"TRY_AGAIN\"");
        verify(paymentGateway, times(1)).charge(eq(booking.reference()), any());
        assertThat(transactionId.get()).isNotNull();
        verify(paymentGateway, times(1)).refund(eq(transactionId.get()), eq(booking.totalAmount()));
        assertThat(jdbc.queryForList("select source || '/' || status from refund_requests where transaction_id = ?",
                String.class, transactionId.get())).containsExactly("PAY_NOT_COMMITTED/DONE");
        assertThat(status(booking)).isEqualTo("PENDING");
    }

    @Test
    void cancellingAnEventWhileAPaidBookingIsLockedAnswersTryAgainAndRefundsNothing() throws Exception {
        Event event = data.upcomingEvent();
        User user = data.user();
        BookingResponse booking = hold(user, event, "A1");
        bookingService.pay(user.getId(), booking.id());
        String adminToken = data.bearerToken(data.admin());

        MvcResult response;
        try (DbLocks.HeldLock lock = DbLocks.holdRowLock(dataSource, LOCK_BOOKING, booking.id())) {
            response = bounded(() -> mvc.perform(post("/api/admin/events/{id}/cancel", event.getId())
                    .header(HttpHeaders.AUTHORIZATION, adminToken)).andReturn());
        }

        assertThat(response.getResponse().getStatus()).isEqualTo(409);
        assertThat(response.getResponse().getContentAsString()).contains("\"code\":\"TRY_AGAIN\"");
        assertThat(jdbc.queryForObject("select status from events where id = ?", String.class, event.getId()))
                .isEqualTo("PUBLISHED");
        assertThat(status(booking)).isEqualTo("CONFIRMED");
        verify(paymentGateway, never()).refund(any(), any());
    }

    @Test
    void cancellingAnEventWhoseRowIsLockedByAnotherTransactionAnswersTryAgain() throws Exception {
        Event event = data.upcomingEvent();
        String adminToken = data.bearerToken(data.admin());

        MvcResult response;
        try (DbLocks.HeldLock lock = DbLocks.holdRowLock(dataSource,
                "select 1 from events where id = ? for share", event.getId())) {
            response = bounded(() -> mvc.perform(post("/api/admin/events/{id}/cancel", event.getId())
                    .header(HttpHeaders.AUTHORIZATION, adminToken)).andReturn());
        }

        assertThat(response.getResponse().getStatus()).isEqualTo(409);
        assertThat(response.getResponse().getContentAsString()).contains("\"code\":\"TRY_AGAIN\"");
        assertThat(jdbc.queryForObject("select status from events where id = ?", String.class, event.getId()))
                .isEqualTo("PUBLISHED");
    }

    @Test
    void holdingSeatsWhileTheEventRowIsLockedForCancellationAnswersTryAgain() throws Exception {
        Event event = data.upcomingEvent();
        User user = data.user();
        List<Long> seatIds = data.seatIds(event, "A1");

        MvcResult response;
        try (DbLocks.HeldLock lock = DbLocks.holdRowLock(dataSource,
                "select 1 from events where id = ? for update", event.getId())) {
            response = bounded(() -> mvc.perform(post("/api/bookings")
                    .header(HttpHeaders.AUTHORIZATION, data.bearerToken(user))
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{\"eventId\": %d, \"seatIds\": [%d]}".formatted(event.getId(), seatIds.getFirst())))
                    .andReturn());
        }

        assertThat(response.getResponse().getStatus()).isEqualTo(409);
        assertThat(response.getResponse().getContentAsString()).contains("\"code\":\"TRY_AGAIN\"");
        assertThat(jdbc.queryForObject("select count(*) from seats where event_id = ? and status <> 'AVAILABLE'",
                Integer.class, event.getId())).isZero();
    }

    @Test
    void theExpiryJobSkipsAHoldWhoseRowIsLockedAndExpiresItOnTheNextRun() throws Exception {
        Event event = data.upcomingEvent();
        User user = data.user();
        BookingResponse booking = hold(user, event, "A1");
        clock.set(booking.expiresAt().plus(Duration.ofSeconds(1)));
        // Shared database: other classes may have left overdue holds, and a run handles only 100 of them.
        // Expire those properly (seats released too) so this booking is inside the job's batch.
        for (Long leftover : bookingService.findOverdueHoldIds(10_000)) {
            if (!leftover.equals(booking.id())) {
                bookingService.expireHold(leftover);
            }
        }

        try (DbLocks.HeldLock lock = DbLocks.holdRowLock(dataSource, LOCK_BOOKING, booking.id())) {
            bounded(() -> expiryJob.expireOverdueHolds());
        }

        assertThat(status(booking)).isEqualTo("PENDING");

        bounded(() -> expiryJob.expireOverdueHolds());

        assertThat(status(booking)).isEqualTo("EXPIRED");
        assertThat(jdbc.queryForObject("select count(*) from seats where event_id = ? and status <> 'AVAILABLE'",
                Integer.class, event.getId())).isZero();
    }

    private BookingResponse hold(User user, Event event, String... labels) {
        return bookingService.holdSeats(user.getId(), new HoldSeatsRequest(event.getId(),
                data.seatIds(event, labels)));
    }

    private MvcResult payRequest(User user, Long bookingId) throws Exception {
        return mvc.perform(post("/api/bookings/{id}/pay", bookingId)
                .header(HttpHeaders.AUTHORIZATION, data.bearerToken(user))).andReturn();
    }

    private String tryToPay(User user, Long bookingId) {
        bookingService.pay(user.getId(), bookingId);
        return "PAID";
    }

    private String status(BookingResponse booking) {
        return jdbc.queryForObject("select status from bookings where id = ?", String.class, booking.id());
    }

    /** Runs the call on another thread and fails (instead of hanging) if it takes longer than 10 seconds. */
    private <T> T bounded(Callable<T> call) throws Exception {
        Future<T> future = pool.submit(call);
        try {
            return future.get(10, TimeUnit.SECONDS);
        }
        finally {
            future.cancel(true);
        }
    }
}
