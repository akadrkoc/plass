package com.plass.booking;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

import javax.sql.DataSource;

import com.plass.payment.PaymentGateway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.support.TransactionSynchronization;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** The hook that returns money charged by a payment whose transaction did not commit (no Docker needed). */
@ExtendWith(MockitoExtension.class)
class RefundChargeOnRollbackTest {

    private static final BigDecimal AMOUNT = new BigDecimal("300.00");
    private static final long BOOKING_ID = 5L;

    @Mock
    private PaymentGateway gateway;
    @Mock
    private DataSource dataSource;
    @Mock
    private Connection connection;
    @Mock
    private PreparedStatement statement;
    @Mock
    private ResultSet resultSet;

    @BeforeEach
    void wireDatabase() throws SQLException {
        lenient().when(dataSource.getConnection()).thenReturn(connection);
        lenient().when(connection.prepareStatement(anyString())).thenReturn(statement);
        lenient().when(statement.executeQuery()).thenReturn(resultSet);
    }

    private RefundChargeOnRollback hook() {
        return new RefundChargeOnRollback(gateway, dataSource, BOOKING_ID, "PLS-1", "SIM-1", AMOUNT);
    }

    private void databaseHasPaymentReference(String reference) throws SQLException {
        when(resultSet.next()).thenReturn(true);
        when(resultSet.getString(1)).thenReturn(reference);
    }

    @Test
    void refundsTheChargeOnceWhenRolledBackAndTheBookingHasNoPaymentReference() throws SQLException {
        databaseHasPaymentReference(null);

        hook().afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK);

        verify(gateway).refund("SIM-1", AMOUNT);
        verify(statement).setLong(1, BOOKING_ID);
        verify(connection).close();
    }

    @Test
    void doesNotRefundWhenRolledBackButTheDatabaseKeptThisCharge() throws SQLException {
        databaseHasPaymentReference("SIM-1");

        hook().afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK);

        verify(gateway, never()).refund(any(), any());
        verify(statement).setLong(1, BOOKING_ID);
        verify(connection).close();
    }

    @Test
    void refundsWhenRolledBackAndTheBookingKeptADifferentPaymentReference() throws SQLException {
        databaseHasPaymentReference("SIM-OTHER");

        hook().afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK);

        verify(gateway).refund("SIM-1", AMOUNT);
        verify(connection).close();
    }

    @Test
    void refundsWhenRolledBackAndTheBookingRowDoesNotExist() throws SQLException {
        when(resultSet.next()).thenReturn(false);

        hook().afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK);

        verify(gateway).refund("SIM-1", AMOUNT);
        verify(connection).close();
    }

    @Test
    void doesNotRefundWhenNoConnectionCanBeOpenedToVerify() throws SQLException {
        when(dataSource.getConnection()).thenThrow(new SQLException("pool exhausted"));

        assertThatCode(() -> hook().afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK))
                .doesNotThrowAnyException();

        verify(gateway, never()).refund(any(), any());
    }

    @Test
    void doesNotRefundWhenTheVerificationQueryFails() throws SQLException {
        when(statement.executeQuery()).thenThrow(new SQLException("lock timeout"));

        assertThatCode(() -> hook().afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK))
                .doesNotThrowAnyException();

        verify(gateway, never()).refund(any(), any());
        verify(connection).close();
    }

    @Test
    void doesNotRefundWhenTheTransactionCommittedAndReadsNothing() {
        hook().afterCompletion(TransactionSynchronization.STATUS_COMMITTED);

        verifyNoInteractions(gateway, dataSource);
    }

    @Test
    void doesNotRefundWhenTheOutcomeIsUnknownAndReadsNothing() {
        hook().afterCompletion(TransactionSynchronization.STATUS_UNKNOWN);

        verifyNoInteractions(gateway, dataSource);
    }

    @Test
    void aFailingRefundDoesNotPropagate() throws SQLException {
        databaseHasPaymentReference(null);
        doThrow(new IllegalStateException("provider down")).when(gateway).refund("SIM-1", AMOUNT);

        assertThatCode(() -> hook().afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK))
                .doesNotThrowAnyException();

        verify(gateway).refund("SIM-1", AMOUNT);
    }
}
