package com.plass.booking;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import com.plass.event.Event;
import com.plass.payment.PaymentGateway;
import com.plass.payment.PaymentResult;
import com.plass.support.IntegrationTest;
import com.plass.user.User;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/** Money must only go back to the customer once the cancellation is really saved. */
class BookingRefundTest extends IntegrationTest {

    @Autowired
    private BookingService bookingService;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private JdbcTemplate jdbc;

    @MockitoSpyBean
    private PaymentGateway paymentGateway;

    @Test
    void cancellingPaidTicketsRefundsThem() {
        User user = data.user();
        BookingResponse paid = paidBooking(user, data.upcomingEvent());

        bookingService.cancel(user.getId(), paid.id());

        verify(paymentGateway, times(1)).refund(any(), eq(paid.totalAmount()));
    }

    @Test
    void noRefundWhenTheCancellationIsRolledBack() {
        User user = data.user();
        BookingResponse paid = paidBooking(user, data.upcomingEvent());

        // Something fails after the booking was cancelled but before the transaction commits.
        assertThatThrownBy(() -> new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            bookingService.cancel(user.getId(), paid.id());
            throw new IllegalStateException("simulated failure before commit");
        })).isInstanceOf(IllegalStateException.class);

        verify(paymentGateway, never()).refund(any(), any());
        assertThat(bookingService.findMyBooking(user.getId(), paid.id()).status()).isEqualTo(BookingStatus.CONFIRMED);
        assertThat(jdbc.queryForObject("select count(*) from refund_requests where booking_id = ?", Integer.class,
                paid.id())).isZero();
    }

    /**
     * The charge happens inside pay()'s transaction. If that transaction rolls back afterwards, the booking
     * is PENDING again, so the money taken must go back; otherwise the customer is charged for nothing
     * and pays a second time on retry.
     */
    @Test
    void aChargeIsRefundedWhenPayRollsBackAfterCharging() {
        User user = data.user();
        Event event = data.upcomingEvent();
        BookingResponse held = bookingService.holdSeats(user.getId(),
                new HoldSeatsRequest(event.getId(), data.seatIds(event, "A1", "A2")));
        AtomicReference<String> firstTransactionId = new AtomicReference<>();
        doAnswer(invocation -> {
            PaymentResult result = (PaymentResult) invocation.callRealMethod();
            firstTransactionId.set(result.transactionId());
            // Something fails when the transaction is about to commit: Spring rolls it back.
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void beforeCommit(boolean readOnly) {
                    throw new IllegalStateException("simulated failure at commit");
                }
            });
            return result;
        }).when(paymentGateway).charge(eq(held.reference()), any());

        assertThatThrownBy(() -> bookingService.pay(user.getId(), held.id()))
                .isInstanceOf(IllegalStateException.class);

        assertThat(firstTransactionId.get()).isNotNull();
        verify(paymentGateway, times(1)).refund(eq(firstTransactionId.get()), eq(held.totalAmount()));
        assertOneDonePayNotCommittedRow(firstTransactionId.get());
        assertThat(jdbc.queryForObject("select status from bookings where id = ?", String.class, held.id()))
                .isEqualTo("PENDING");
        assertThat(jdbc.queryForObject("select payment_reference from bookings where id = ?", String.class,
                held.id())).isNull();
        assertThat(jdbc.queryForList("select status from seats where id in (?, ?)", String.class,
                data.seatIds(event, "A1", "A2").toArray())).containsOnly("HELD");

        // The retry works: it charges again, and the refund of the first charge is not the one it keeps.
        doCallRealMethod().when(paymentGateway).charge(eq(held.reference()), any());
        assertThat(bookingService.pay(user.getId(), held.id()).status()).isEqualTo(BookingStatus.CONFIRMED);

        verify(paymentGateway, times(2)).charge(eq(held.reference()), any());
        verify(paymentGateway, times(1)).refund(any(), any());
        String finalReference = jdbc.queryForObject("select payment_reference from bookings where id = ?",
                String.class, held.id());
        assertThat(finalReference).isNotEqualTo(firstTransactionId.get());
    }

    /** Same guarantee when the failure comes from the booking itself (a seat is no longer held). */
    @Test
    void aChargeIsRefundedWhenConfirmingTheBookingFailsAfterCharging() {
        User user = data.user();
        Event event = data.upcomingEvent();
        List<Long> seatIds = data.seatIds(event, "A1", "A2");
        BookingResponse held = bookingService.holdSeats(user.getId(), new HoldSeatsRequest(event.getId(), seatIds));
        AtomicReference<String> transactionId = new AtomicReference<>();
        doAnswer(invocation -> {
            PaymentResult result = (PaymentResult) invocation.callRealMethod();
            transactionId.set(result.transactionId());
            // Autocommit on another connection: the seat is freed behind the payment's back.
            jdbc.update("update seats set status='AVAILABLE' where id=?", seatIds.getFirst());
            return result;
        }).when(paymentGateway).charge(eq(held.reference()), any());

        assertThatThrownBy(() -> bookingService.pay(user.getId(), held.id()))
                .isInstanceOf(IllegalStateException.class);

        verify(paymentGateway, times(1)).charge(eq(held.reference()), any());
        verify(paymentGateway, times(1)).refund(eq(transactionId.get()), eq(held.totalAmount()));
        assertOneDonePayNotCommittedRow(transactionId.get());
        assertThat(jdbc.queryForObject("select status from bookings where id = ?", String.class, held.id()))
                .isEqualTo("PENDING");
    }

    private void assertOneDonePayNotCommittedRow(String transactionId) {
        assertThat(jdbc.queryForList("select source || '/' || status from refund_requests where transaction_id = ?",
                String.class, transactionId)).containsExactly("PAY_NOT_COMMITTED/DONE");
    }

    private BookingResponse paidBooking(User user, Event event) {
        List<Long> seats = data.seatIds(event, "A1", "A2");
        BookingResponse held = bookingService.holdSeats(user.getId(), new HoldSeatsRequest(event.getId(), seats));
        return bookingService.pay(user.getId(), held.id());
    }
}
