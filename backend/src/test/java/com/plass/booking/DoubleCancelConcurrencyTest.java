package com.plass.booking;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import javax.sql.DataSource;

import com.plass.common.ApiException;
import com.plass.event.Event;
import com.plass.payment.PaymentGateway;
import com.plass.support.DbLocks;
import com.plass.support.IntegrationTest;
import com.plass.user.User;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * Several user cancels of the same ticket queued on its row lock and released together: exactly one wins,
 * the charge is refunded once and the seats are released. (User cancel versus event cancel is covered in
 * BookingConcurrencyTest.)
 */
class DoubleCancelConcurrencyTest extends IntegrationTest {

    private static final int PARALLEL_USER_CANCELS = 6;

    @Autowired
    private BookingService bookingService;

    @Autowired
    private DataSource dataSource;

    @Autowired
    private JdbcTemplate jdbc;

    @MockitoSpyBean
    private PaymentGateway paymentGateway;

    @Test
    void ofSeveralParallelUserCancelsOfOneTicketExactlyOneWinsAndTheChargeIsRefundedOnce() throws Exception {
        Event event = data.upcomingEvent();
        User user = data.user();
        BookingResponse paid = bookingService.pay(user.getId(), bookingService.holdSeats(user.getId(),
                new HoldSeatsRequest(event.getId(), data.seatIds(event, "A1", "A2"))).id());
        String transactionId = paymentReferenceOf(paid.id());
        ExecutorService pool = Executors.newFixedThreadPool(PARALLEL_USER_CANCELS);
        List<String> results = new ArrayList<>();
        try (DbLocks.HeldLock lock = DbLocks.holdRowLock(dataSource,
                "select 1 from bookings where id = ? for update", paid.id())) {
            List<Future<String>> futures = new ArrayList<>();
            for (int i = 0; i < PARALLEL_USER_CANCELS; i++) {
                futures.add(pool.submit(() -> tryToCancel(user, paid.id())));
            }
            // Every cancel is now queued on the booking row; release them all at once.
            DbLocks.awaitLockWaiters(jdbc, PARALLEL_USER_CANCELS, "%bookings%");
            lock.close();
            for (Future<String> future : futures) {
                results.add(future.get(30, TimeUnit.SECONDS));
            }
        }
        finally {
            pool.shutdownNow();
        }

        assertThat(results).filteredOn("OK"::equals).hasSize(1);
        assertThat(results).filteredOn(result -> !"OK".equals(result))
                .hasSize(PARALLEL_USER_CANCELS - 1).containsOnly("NOT_CANCELLABLE");
        assertThat(statusOf(paid.id())).isEqualTo("CANCELLED");
        assertThat(jdbc.queryForList("select status || ':' || source from refund_requests where transaction_id = ?",
                String.class, transactionId)).containsExactly("DONE:USER_CANCEL");
        verify(paymentGateway, times(1)).refund(eq(transactionId), any());
        assertNoSeatTaken(event);
    }

    private void assertNoSeatTaken(Event event) {
        assertThat(jdbc.queryForList("select status from seats where event_id = ? and status <> 'AVAILABLE'",
                String.class, event.getId())).isEmpty();
    }

    private String statusOf(Long bookingId) {
        return jdbc.queryForObject("select status from bookings where id = ?", String.class, bookingId);
    }

    private String paymentReferenceOf(Long bookingId) {
        return jdbc.queryForObject("select payment_reference from bookings where id = ?", String.class, bookingId);
    }

    private String tryToCancel(User user, Long bookingId) {
        try {
            bookingService.cancel(user.getId(), bookingId);
            return "OK";
        }
        catch (ApiException ex) {
            return ex.getCode();
        }
    }
}
