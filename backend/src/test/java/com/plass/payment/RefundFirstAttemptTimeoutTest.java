package com.plass.payment;

import java.sql.SQLException;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import com.plass.booking.BookingResponse;
import com.plass.support.DbLocks;
import com.plass.user.User;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * The listener's first refund attempt waits for the booking lock, but only for
 * app.refund.first-attempt-lock-timeout. The general lock timeout stays at the 30 s of IntegrationTest,
 * so a cancel that returns within seconds proves the first-attempt bound itself is applied.
 */
@TestPropertySource(properties = "app.refund.first-attempt-lock-timeout=200ms")
class RefundFirstAttemptTimeoutTest extends RefundOutboxTestSupport {

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Test
    void aCommittedCancelReturnsQuicklyWhenTheFirstRefundAttemptCannotGetTheBookingLock() throws Exception {
        User user = data.user();
        BookingResponse booking = paid(user, data.upcomingEvent(), "A1", "A2");
        String tx = transactionOf(booking);
        AtomicReference<DbLocks.HeldLock> lock = new AtomicReference<>();
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<?> cancel = pool.submit(() -> new TransactionTemplate(transactionManager)
                    .executeWithoutResult(status -> {
                        // Registered before cancel(), so it runs before the listener's afterCommit.
                        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                            @Override
                            public void afterCommit() {
                                try {
                                    lock.set(DbLocks.holdRowLock(dataSource,
                                            "select 1 from bookings where id = ? for no key update", booking.id()));
                                }
                                catch (SQLException ex) {
                                    throw unchecked(ex);
                                }
                            }
                        });
                        bookingService.cancel(user.getId(), booking.id());
                    }));

            assertThatCode(() -> cancel.get(10, TimeUnit.SECONDS)).doesNotThrowAnyException();

            assertThat(lock.get()).as("the other session holds the booking").isNotNull();
            assertThat(jdbc.queryForObject("select status from bookings where id = ?", String.class, booking.id()))
                    .isEqualTo("CANCELLED");
            Map<String, Object> pending = row(tx);
            assertThat(pending.get("status")).isEqualTo("PENDING");
            assertThat(pending.get("attempts")).isEqualTo(0);
            assertThat(refundCalls(tx)).isZero();
        }
        finally {
            if (lock.get() != null) {
                lock.get().close();
            }
            pool.shutdownNow();
        }

        retryJob.retryDueRefunds();

        assertThat(rowStatus(tx)).isEqualTo("DONE");
        assertThat(refundCalls(tx)).isEqualTo(1);
        assertRefundedExactlyOnce(tx, booking.totalAmount());
    }
}
