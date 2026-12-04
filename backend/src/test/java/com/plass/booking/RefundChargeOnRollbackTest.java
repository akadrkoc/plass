package com.plass.booking;

import java.math.BigDecimal;
import java.util.Optional;

import com.plass.payment.RefundOutbox;
import com.plass.payment.RefundProcessor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.support.TransactionSynchronization;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** The hook that hands a possibly orphaned charge to the refund outbox (no Docker needed). */
@ExtendWith(MockitoExtension.class)
class RefundChargeOnRollbackTest {

    private static final BigDecimal AMOUNT = new BigDecimal("300.00");
    private static final long BOOKING_ID = 5L;
    private static final long REQUEST_ID = 77L;

    @Mock
    private RefundOutbox outbox;
    @Mock
    private RefundProcessor processor;

    private RefundChargeOnRollback hook() {
        return new RefundChargeOnRollback(outbox, processor, BOOKING_ID, "PLS-1", "SIM-1", AMOUNT);
    }

    @Test
    void recordsAndProcessesTheChargeWhenTheTransactionRolledBack() {
        when(outbox.recordUnconfirmedCharge(BOOKING_ID, "SIM-1", AMOUNT)).thenReturn(Optional.of(REQUEST_ID));

        hook().afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK);

        verify(outbox).recordUnconfirmedCharge(BOOKING_ID, "SIM-1", AMOUNT);
        verify(processor).process(REQUEST_ID);
    }

    @Test
    void recordsAndProcessesTheChargeWhenTheOutcomeIsUnknownAndNeverRefundsDirectly() {
        when(outbox.recordUnconfirmedCharge(BOOKING_ID, "SIM-1", AMOUNT)).thenReturn(Optional.of(REQUEST_ID));

        hook().afterCompletion(TransactionSynchronization.STATUS_UNKNOWN);

        // Only the processor decides (it re-checks the booking under a lock); the hook has no gateway at all.
        verify(outbox).recordUnconfirmedCharge(BOOKING_ID, "SIM-1", AMOUNT);
        verify(processor).process(REQUEST_ID);
    }

    @Test
    void doesNothingWhenTheTransactionCommitted() {
        hook().afterCompletion(TransactionSynchronization.STATUS_COMMITTED);

        verifyNoInteractions(outbox, processor);
    }

    @Test
    void doesNotProcessWhenTheChargeCouldNotBeRecorded() {
        when(outbox.recordUnconfirmedCharge(BOOKING_ID, "SIM-1", AMOUNT)).thenReturn(Optional.empty());

        hook().afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK);

        verifyNoInteractions(processor);
    }

    @Test
    void aFailingProcessorDoesNotPropagate() {
        when(outbox.recordUnconfirmedCharge(BOOKING_ID, "SIM-1", AMOUNT)).thenReturn(Optional.of(REQUEST_ID));
        doThrow(new IllegalStateException("provider down")).when(processor).process(REQUEST_ID);

        assertThatCode(() -> hook().afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK))
                .doesNotThrowAnyException();
    }

    @Test
    void aFailingOutboxDoesNotPropagate() {
        when(outbox.recordUnconfirmedCharge(BOOKING_ID, "SIM-1", AMOUNT))
                .thenThrow(new IllegalStateException("db down"));

        assertThatCode(() -> hook().afterCompletion(TransactionSynchronization.STATUS_UNKNOWN))
                .doesNotThrowAnyException();
        verifyNoInteractions(processor);
    }
}
