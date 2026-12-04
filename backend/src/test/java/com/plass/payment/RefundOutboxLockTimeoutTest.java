package com.plass.payment;

import java.sql.SQLException;
import java.time.Duration;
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
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.beans.factory.annotation.Autowired;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;

/** Refund outbox behaviour when a database lock is held by someone else (300 ms lock timeout, as LockTimeoutTest). */
@TestPropertySource(properties = "app.db.lock-timeout=300ms")
class RefundOutboxLockTimeoutTest extends RefundOutboxTestSupport {

    /**
     * The refund really went out, but marking the row DONE cannot get its lock: the row stays PENDING with
     * a lease. After the lease the job asks again; the gateway is idempotent, so the money moves once.
     */
    @Test
    void aRefundWhoseDoneMarkWasLostIsRepeatedAfterTheLeaseWithoutMovingMoneyTwice() throws Exception {
        freezeClock();
        User user = data.user();
        BookingResponse booking = paid(user, data.upcomingEvent(), "A1", "A2");
        String tx = transactionOf(booking);
        AtomicReference<DbLocks.HeldLock> lock = new AtomicReference<>();
        doThrow(new IllegalStateException("provider down")).doAnswer(invocation -> {
            Object result = invocation.callRealMethod();
            // Another session now holds the row, so the DONE update that follows times out.
            lock.set(DbLocks.holdRowLock(dataSource,
                    "select 1 from refund_requests where transaction_id = ? for update", tx));
            return result;
        }).doCallRealMethod().when(gateway).refund(eq(tx), any());
        bookingService.cancel(user.getId(), booking.id());
        clock.advance(Duration.ofMinutes(2));

        try {
            assertThatCode(() -> retryJob.retryDueRefunds()).doesNotThrowAnyException();
        }
        finally {
            if (lock.get() != null) {
                lock.get().close();
            }
        }

        assertThat(refundCalls(tx)).isEqualTo(2);
        assertThat(rowStatus(tx)).isEqualTo("PENDING");
        assertRefundedExactlyOnce(tx, booking.totalAmount());

        clock.advance(Duration.ofMinutes(5).plusSeconds(1)); // past the claim lease
        retryJob.retryDueRefunds();

        assertThat(refundCalls(tx)).isEqualTo(3);
        assertRefundedExactlyOnce(tx, booking.totalAmount());
        assertThat(rowStatus(tx)).isEqualTo("DONE");
    }

    /**
     * Known limit of the old rollback hook: another session holds the booking lock when pay() rolls back.
     * The outbox row is written anyway and the refund is made by the job once the lock is gone.
     */
    @Test
    void aPayRolledBackWhileAnotherSessionLocksTheBookingIsRefundedByTheJobLater() throws Exception {
        User user = data.user();
        BookingResponse held = hold(user, data.upcomingEvent(), "A1", "A2");
        AtomicReference<String> tx = new AtomicReference<>();
        AtomicReference<DbLocks.HeldLock> lock = new AtomicReference<>();
        doAnswer(invocation -> {
            PaymentResult result = (PaymentResult) invocation.callRealMethod();
            tx.set(result.transactionId());
            // Registered before pay() registers its rollback hook, so it completes first: right after the
            // rollback released the booking, someone else takes it, before the hook can process the refund.
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void beforeCommit(boolean readOnly) {
                    throw new IllegalStateException("simulated failure at commit");
                }

                @Override
                public void afterCompletion(int status) {
                    try {
                        lock.set(DbLocks.holdRowLock(dataSource,
                                "select 1 from bookings where id = ? for no key update", held.id()));
                    }
                    catch (SQLException ex) {
                        throw unchecked(ex);
                    }
                }
            });
            return result;
        }).when(gateway).charge(eq(held.reference()), any());

        try {
            assertThatThrownBy(() -> bookingService.pay(user.getId(), held.id()))
                    .isInstanceOf(IllegalStateException.class);

            assertThat(lock.get()).as("the other session holds the booking").isNotNull();
            assertThat(row(tx.get()).get("source")).isEqualTo("PAY_NOT_COMMITTED");
            assertThat(rowStatus(tx.get())).isEqualTo("PENDING");
            assertThat(refundCalls(tx.get())).isZero();
        }
        finally {
            if (lock.get() != null) {
                lock.get().close();
            }
        }

        retryJob.retryDueRefunds();

        assertThat(rowStatus(tx.get())).isEqualTo("DONE");
        assertRefundedExactlyOnce(tx.get(), held.totalAmount());
        assertThat(refundCalls(tx.get())).isEqualTo(1);
    }

    /**
     * The booking is locked by someone else right after the cancel commits, so the listener's first attempt
     * cannot claim the row. A committed cancel must still return normally; the job refunds later.
     */
    @Test
    void aCommittedCancelStaysSuccessfulWhenTheFirstRefundAttemptCannotGetTheBookingLock() throws Exception {
        User user = data.user();
        BookingResponse booking = paid(user, data.upcomingEvent(), "A1", "A2");
        String tx = transactionOf(booking);
        AtomicReference<DbLocks.HeldLock> lock = new AtomicReference<>();
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<?> cancel = pool.submit(() -> new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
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

            assertThatCode(() -> cancel.get(30, TimeUnit.SECONDS)).doesNotThrowAnyException();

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

    @Autowired
    private PlatformTransactionManager transactionManager;
}
