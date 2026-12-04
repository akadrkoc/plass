package com.plass.payment;

import java.math.BigDecimal;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class SimulatedPaymentGatewayTest {

    @Test
    void refundingTheSameChargeTwiceMovesTheMoneyOnlyOnce() {
        SimulatedPaymentGateway gateway = new SimulatedPaymentGateway();
        BigDecimal amount = new BigDecimal("600.00");

        gateway.refund("SIM-123", amount);
        gateway.refund("SIM-123", amount);

        assertThat(gateway.refundedAmount("SIM-123")).isEqualByComparingTo(amount);
    }

    @Test
    void differentChargesAreRefundedIndependently() {
        SimulatedPaymentGateway gateway = new SimulatedPaymentGateway();

        gateway.refund("SIM-1", new BigDecimal("100.00"));
        gateway.refund("SIM-2", new BigDecimal("250.00"));

        assertThat(gateway.refundedAmount("SIM-1")).isEqualByComparingTo("100.00");
        assertThat(gateway.refundedAmount("SIM-2")).isEqualByComparingTo("250.00");
    }
}
