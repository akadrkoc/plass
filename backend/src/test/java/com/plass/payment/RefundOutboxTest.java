package com.plass.payment;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import com.plass.booking.BookingResponse;
import com.plass.common.ApiException;
import com.plass.event.Event;
import com.plass.user.User;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;

/**
 * The refund outbox: every refund goes through a refund_requests row that survives a failed provider call
 * and is retried until the provider confirms it, and one charge is never refunded twice.
 */
class RefundOutboxTest extends RefundOutboxTestSupport {

    @Test
    void aRefundThatFailsAfterACancelIsRecordedAndSucceedsOnTheRetry() throws Exception {
        freezeClock();
        User user = data.user();
        BookingResponse booking = paid(user, data.upcomingEvent(), "A1", "A2");
        String tx = transactionOf(booking);
        failFirstRefundOf(tx);

        MvcResult response = cancelRequest(user, booking.id());

        assertThat(response.getResponse().getStatus()).isEqualTo(200);
        Map<String, Object> failed = row(tx);
        assertThat(failed.get("status")).isEqualTo("PENDING");
        assertThat(failed.get("attempts")).isEqualTo(1);
        assertThat((String) failed.get("last_error")).isNotBlank();
        assertThat(failed.get("source")).isEqualTo("USER_CANCEL");
        assertThat(nextAttemptAt(tx)).isEqualTo(clock.instant().plus(Duration.ofMinutes(1)));
        assertThat(gateway.refundedAmount(tx)).isEqualByComparingTo(BigDecimal.ZERO);

        clock.advance(Duration.ofMinutes(2));
        retryJob.retryDueRefunds();

        assertThat(rowStatus(tx)).isEqualTo("DONE");
        assertThat(row(tx).get("completed_at")).isNotNull();
        assertRefundedExactlyOnce(tx, booking.totalAmount());
    }

    @Test
    void whenOneRefundOfAnEventCancelFailsTheOthersAreDoneAndTheRetryFinishesIt() {
        freezeClock();
        Event event = data.upcomingEvent();
        List<BookingResponse> bookings = List.of(
                paid(data.user(), event, "A1"), paid(data.user(), event, "A2"), paid(data.user(), event, "A3"));
        List<String> txs = bookings.stream().map(this::transactionOf).toList();
        failFirstRefundOf(txs.get(1));

        adminService.cancelEvent(event.getId());

        assertThat(jdbc.queryForList("select status from bookings where event_id = ?", String.class, event.getId()))
                .containsOnly("CANCELLED").hasSize(3);
        assertThat(rowStatus(txs.get(0))).isEqualTo("DONE");
        assertThat(rowStatus(txs.get(1))).isEqualTo("PENDING");
        assertThat(rowStatus(txs.get(2))).isEqualTo("DONE");

        clock.advance(Duration.ofMinutes(2));
        retryJob.retryDueRefunds();

        for (int i = 0; i < 3; i++) {
            assertThat(rowStatus(txs.get(i))).isEqualTo("DONE");
            assertRefundedExactlyOnce(txs.get(i), bookings.get(i).totalAmount());
        }
        assertThat(refundCalls(txs.get(0))).isEqualTo(1);
        assertThat(refundCalls(txs.get(2))).isEqualTo(1);
    }

    @Test
    void whenEveryRefundOfAnEventCancelFailsAllStayPendingAndTheRetryRefundsAll() {
        freezeClock();
        Event event = data.upcomingEvent();
        List<BookingResponse> bookings = List.of(
                paid(data.user(), event, "A1"), paid(data.user(), event, "A2"), paid(data.user(), event, "A3"));
        List<String> txs = bookings.stream().map(this::transactionOf).toList();
        txs.forEach(this::failFirstRefundOf);

        adminService.cancelEvent(event.getId());

        assertThat(jdbc.queryForList("select status from bookings where event_id = ?", String.class, event.getId()))
                .containsOnly("CANCELLED").hasSize(3);
        txs.forEach(tx -> assertThat(rowStatus(tx)).isEqualTo("PENDING"));

        clock.advance(Duration.ofMinutes(2));
        retryJob.retryDueRefunds();

        for (int i = 0; i < 3; i++) {
            assertThat(rowStatus(txs.get(i))).isEqualTo("DONE");
            assertRefundedExactlyOnce(txs.get(i), bookings.get(i).totalAmount());
        }
    }

    @Test
    void concurrentCancelsOfOneBookingWriteOneRefundRowAndRefundOnce() throws Exception {
        User user = data.user();
        BookingResponse booking = paid(user, data.upcomingEvent(), "A1", "A2");
        String tx = transactionOf(booking);

        List<String> results = runAtTheSameTime(List.of(
                () -> tryToCancel(user, booking.id()), () -> tryToCancel(user, booking.id()),
                () -> tryToCancel(user, booking.id()), () -> tryToCancel(user, booking.id())));

        assertThat(results).filteredOn("OK"::equals).hasSize(1);
        assertThat(results).filteredOn(result -> !result.equals("OK")).containsOnly("NOT_CANCELLABLE");
        assertThat(rowCount(tx)).isEqualTo(1);
        assertThat(refundCalls(tx)).isEqualTo(1);
        assertRefundedExactlyOnce(tx, booking.totalAmount());
        assertThat(rowStatus(tx)).isEqualTo("DONE");
    }

    @Test
    void aSecondWorkerSkipsARowWhoseRefundIsAlreadyInFlight() throws Exception {
        freezeClock();
        User user = data.user();
        BookingResponse booking = paid(user, data.upcomingEvent(), "A1", "A2");
        String tx = transactionOf(booking);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger pausedCalls = new AtomicInteger();
        doThrow(new IllegalStateException("provider down")).doAnswer(invocation -> {
            entered.countDown();
            if (pausedCalls.getAndIncrement() == 0) {
                release.await(30, TimeUnit.SECONDS);
            }
            return invocation.callRealMethod();
        }).when(gateway).refund(eq(tx), any());
        bookingService.cancel(user.getId(), booking.id());
        assertThat(rowStatus(tx)).isEqualTo("PENDING");
        clock.advance(Duration.ofMinutes(2));
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<Integer> firstWorker = pool.submit(retryJob::retryDueRefunds);
            assertThat(entered.await(10, TimeUnit.SECONDS)).as("worker 1 is inside the refund call").isTrue();

            retryJob.retryDueRefunds(); // worker 2 while worker 1 is mid-refund

            assertThat(refundCalls(tx)).as("failed first call + worker 1 only").isEqualTo(2);
            release.countDown();
            firstWorker.get(10, TimeUnit.SECONDS);
        }
        finally {
            release.countDown();
            pool.shutdownNow();
        }

        assertThat(rowStatus(tx)).isEqualTo("DONE");
        assertThat(refundCalls(tx)).isEqualTo(2);
        assertRefundedExactlyOnce(tx, booking.totalAmount());
    }

    @Test
    void aRolledBackPayLeavesOnePaidNotCommittedRowThatIsDone() {
        User user = data.user();
        BookingResponse held = hold(user, data.upcomingEvent(), "A1", "A2");
        AtomicReference<String> tx = new AtomicReference<>();
        doAnswer(invocation -> {
            PaymentResult result = (PaymentResult) invocation.callRealMethod();
            tx.set(result.transactionId());
            failAtCommit();
            return result;
        }).when(gateway).charge(eq(held.reference()), any());

        assertThatThrownBy(() -> bookingService.pay(user.getId(), held.id()))
                .isInstanceOf(IllegalStateException.class);

        assertThat(row(tx.get()).get("source")).isEqualTo("PAY_NOT_COMMITTED");
        assertThat(rowStatus(tx.get())).isEqualTo("DONE");
        assertRefundedExactlyOnce(tx.get(), held.totalAmount());
    }

    @Test
    void aRolledBackPayAndALaterPaymentOfTheSameBookingAreEachRefundedOnceAfterACancel() {
        User user = data.user();
        BookingResponse held = hold(user, data.upcomingEvent(), "A1", "A2");
        AtomicReference<String> firstTx = new AtomicReference<>();
        doAnswer(invocation -> {
            PaymentResult result = (PaymentResult) invocation.callRealMethod();
            firstTx.set(result.transactionId());
            failAtCommit();
            return result;
        }).doCallRealMethod().when(gateway).charge(eq(held.reference()), any());
        assertThatThrownBy(() -> bookingService.pay(user.getId(), held.id()))
                .isInstanceOf(IllegalStateException.class);
        bookingService.pay(user.getId(), held.id());
        String secondTx = transactionOf(held);
        assertThat(secondTx).isNotEqualTo(firstTx.get());

        bookingService.cancel(user.getId(), held.id());

        List<Map<String, Object>> rows = jdbc.queryForList(
                "select transaction_id, status, source from refund_requests where booking_id = ? order by id",
                held.id());
        assertThat(rows).hasSize(2);
        assertThat(rows).extracting(row -> row.get("transaction_id")).containsExactly(firstTx.get(), secondTx);
        assertThat(rows).extracting(row -> row.get("status")).containsOnly("DONE");
        assertThat(rows).extracting(row -> row.get("source")).containsExactly("PAY_NOT_COMMITTED", "USER_CANCEL");
        assertRefundedExactlyOnce(firstTx.get(), held.totalAmount());
        assertRefundedExactlyOnce(secondTx, held.totalAmount());
    }

    @Test
    void aRefundThatKeepsFailingGivesUpAfterTenAttemptsAndCanBeReopened() {
        freezeClock();
        User user = data.user();
        BookingResponse booking = paid(user, data.upcomingEvent(), "A1", "A2");
        String tx = transactionOf(booking);
        doThrow(new IllegalStateException("provider down")).when(gateway).refund(eq(tx), any());

        bookingService.cancel(user.getId(), booking.id()); // attempt 1, right after the commit

        for (int attempt = 1; attempt < 10; attempt++) {
            Map<String, Object> state = row(tx);
            assertThat(state.get("status")).isEqualTo("PENDING");
            assertThat(state.get("attempts")).isEqualTo(attempt);
            assertThat((String) state.get("last_error")).isNotBlank();
            assertThat(nextAttemptAt(tx)).as("backoff after attempt %d", attempt)
                    .isEqualTo(clock.instant().plus(backoff(attempt)));
            assertThat(refundCalls(tx)).isEqualTo(attempt);

            clock.advance(backoff(attempt).minusSeconds(1));
            retryJob.retryDueRefunds();
            assertThat(refundCalls(tx)).as("not due yet").isEqualTo(attempt);

            clock.advance(Duration.ofSeconds(2));
            retryJob.retryDueRefunds();
        }

        Map<String, Object> failed = row(tx);
        assertThat(failed.get("status")).isEqualTo("FAILED");
        assertThat(failed.get("attempts")).isEqualTo(10);
        assertThat((String) failed.get("last_error")).isNotBlank();
        assertThat(refundCalls(tx)).isEqualTo(10);

        clock.advance(Duration.ofHours(3));
        retryJob.retryDueRefunds();
        assertThat(refundCalls(tx)).as("no calls after FAILED").isEqualTo(10);
        assertThat(rowStatus(tx)).isEqualTo("FAILED");

        // An operator reopens it and the provider is back.
        jdbc.update("update refund_requests set status = 'PENDING', attempts = 0, next_attempt_at = ? "
                + "where transaction_id = ?", OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC), tx);
        doCallRealMethod().when(gateway).refund(eq(tx), any());
        retryJob.retryDueRefunds();

        assertThat(rowStatus(tx)).isEqualTo("DONE");
        assertThat(refundCalls(tx)).isEqualTo(11);
        assertRefundedExactlyOnce(tx, booking.totalAmount());
    }

    @Test
    void aCancelThatRacesAnUnverifiedPayRowStillRefundsOnceWithOneRow() {
        freezeClock();
        User user = data.user();
        BookingResponse booking = paid(user, data.upcomingEvent(), "A1", "A2");
        String tx = transactionOf(booking);
        insertRefundRow(booking.id(), tx, booking.totalAmount(), "PAY_NOT_COMMITTED", "PENDING", clock.instant());

        bookingService.cancel(user.getId(), booking.id());
        retryJob.retryDueRefunds(); // in case the listener left it to the job

        assertThat(rowCount(tx)).isEqualTo(1);
        assertThat(rowStatus(tx)).isEqualTo("DONE");
        assertRefundedExactlyOnce(tx, booking.totalAmount());
    }

    @Test
    void aPayNotCommittedRowForAnotherChargeIsRefundedWhileTheBookingsKeptChargeIsNot() {
        User user = data.user();
        BookingResponse booking = paid(user, data.upcomingEvent(), "A1", "A2");
        String keptTx = transactionOf(booking);
        String otherTx = "SIM-OTHER-" + UUID.randomUUID().toString().substring(0, 8);
        insertRefundRow(booking.id(), otherTx, booking.totalAmount(), "PAY_NOT_COMMITTED", "PENDING",
                clock.instant());

        retryJob.retryDueRefunds();

        assertThat(rowStatus(otherTx)).isEqualTo("DONE");
        assertThat(refundCalls(otherTx)).isEqualTo(1);
        assertRefundedExactlyOnce(otherTx, booking.totalAmount());
        assertThat(refundCalls(keptTx)).isZero();
        assertThat(gateway.refundedAmount(keptTx)).isEqualByComparingTo(BigDecimal.ZERO);
        assertThat(jdbc.queryForObject("select status from bookings where id = ?", String.class, booking.id()))
                .isEqualTo("CONFIRMED");
    }

    private void failAtCommit() {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void beforeCommit(boolean readOnly) {
                throw new IllegalStateException("simulated failure at commit");
            }
        });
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

    private static <T> List<T> runAtTheSameTime(List<Callable<T>> tasks) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(tasks.size());
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<T>> futures = new ArrayList<>();
            for (Callable<T> task : tasks) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return task.call();
                }));
            }
            start.countDown();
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
