package com.plass.booking;

import java.util.concurrent.atomic.AtomicReference;

import com.plass.event.Event;
import com.plass.payment.PaymentGateway;
import com.plass.payment.PaymentResult;
import com.plass.support.IntegrationTest;
import com.plass.support.LostCommitAck;
import com.plass.user.User;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mockito;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * When PostgreSQL commits but the connection drops before the client hears about it, Spring reports the
 * transaction as rolled back although the booking is paid. Refunding that charge would give the money back
 * for a CONFIRMED booking, and a later cancel would refund it a second time.
 */
@ExtendWith(OutputCaptureExtension.class)
@Import(LostCommitAck.Config.class)
class PaymentCommitAckLostTest extends IntegrationTest {

    @Autowired
    private BookingService bookingService;

    @Autowired
    private JdbcTemplate jdbc;

    @MockitoSpyBean
    private PaymentGateway paymentGateway;

    @AfterEach
    void disarm() {
        LostCommitAck.disarm();
    }

    @Test
    void aPaymentWhoseCommitWasLostAfterTheDatabaseCommittedIsNotRefundedAndLaterRefundedOnlyOnce(CapturedOutput output) {
        User user = data.user();
        Event event = data.upcomingEvent();
        BookingResponse held = bookingService.holdSeats(user.getId(),
                new HoldSeatsRequest(event.getId(), data.seatIds(event, "A1", "A2")));
        AtomicReference<String> transactionId = new AtomicReference<>();
        doAnswer(invocation -> {
            PaymentResult result = (PaymentResult) invocation.callRealMethod();
            transactionId.set(result.transactionId());
            LostCommitAck.arm(); // the commit that follows reaches the database but its answer is lost
            return result;
        }).when(paymentGateway).charge(eq(held.reference()), any());

        try {
            assertThatThrownBy(() -> bookingService.pay(user.getId(), held.id())).isInstanceOf(RuntimeException.class);
        }
        finally {
            LostCommitAck.disarm();
        }

        assertThat(LostCommitAck.isArmed()).isFalse();
        assertThat(jdbc.queryForObject("select status from bookings where id = ?", String.class, held.id()))
                .isEqualTo("CONFIRMED");
        assertThat(jdbc.queryForObject("select payment_reference from bookings where id = ?", String.class,
                held.id())).isEqualTo(transactionId.get());
        verify(paymentGateway, never()).refund(any(), any());
        // Proves the outbox checked the booking and kept the charge.
        assertThat(output.getAll()).contains("pay() reported failure but booking")
                .contains(held.reference()).contains(transactionId.get());
        // The outbox records that the charge was checked and kept: no refund is owed.
        assertThat(jdbc.queryForList("select status from refund_requests where transaction_id = ?", String.class,
                transactionId.get())).containsExactly("KEPT");

        // The customer cancels later: this is the one and only refund of that charge.
        Mockito.doCallRealMethod().when(paymentGateway).charge(eq(held.reference()), any());
        bookingService.cancel(user.getId(), held.id());

        verify(paymentGateway, times(1)).refund(eq(transactionId.get()), eq(held.totalAmount()));
        verify(paymentGateway, times(1)).refund(any(), any());
        // The cancel reuses that single row for the real refund.
        assertThat(jdbc.queryForList("select source || '/' || status from refund_requests where transaction_id = ?",
                String.class, transactionId.get())).containsExactly("USER_CANCEL/DONE");
        assertThat(jdbc.queryForObject("select status from bookings where id = ?", String.class, held.id()))
                .isEqualTo("CANCELLED");
    }
}
