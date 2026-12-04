package com.plass.payment;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
class RefundListenerTest {

    private static final RefundRequested REQUEST = new RefundRequested(42L);

    @Mock
    private RefundProcessor processor;

    @InjectMocks
    private RefundListener listener;

    @Test
    void handsTheRefundRequestToTheProcessorAfterCommit() {
        listener.refund(REQUEST);

        verify(processor).processAfterCommit(42L);
    }

    @Test
    void aFailingFirstAttemptDoesNotFailTheAlreadySavedCancellation() {
        doThrow(new IllegalStateException("provider down")).when(processor).processAfterCommit(42L);

        assertThatCode(() -> listener.refund(REQUEST)).doesNotThrowAnyException();
    }
}
