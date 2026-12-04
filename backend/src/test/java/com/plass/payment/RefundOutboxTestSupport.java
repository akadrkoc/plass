package com.plass.payment;

import java.math.BigDecimal;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;

import javax.sql.DataSource;

import com.plass.admin.AdminService;
import com.plass.booking.BookingResponse;
import com.plass.booking.BookingService;
import com.plass.booking.HoldSeatsRequest;
import com.plass.event.Event;
import com.plass.support.IntegrationTest;
import com.plass.user.User;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mockingDetails;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/** Shared helpers for the refund outbox tests (real PostgreSQL, spy gateway, MutableClock). */
abstract class RefundOutboxTestSupport extends IntegrationTest {

    @Autowired
    protected BookingService bookingService;

    @Autowired
    protected AdminService adminService;

    @Autowired
    protected RefundRetryJob retryJob;

    @Autowired
    protected JdbcTemplate jdbc;

    @Autowired
    protected DataSource dataSource;

    @Autowired
    protected MockMvc mvc;

    @MockitoSpyBean
    protected SimulatedPaymentGateway gateway;

    /** Freezes time (millisecond precision, so it round-trips through PostgreSQL) for exact schedule checks. */
    protected void freezeClock() {
        clock.set(Instant.now().truncatedTo(ChronoUnit.MILLIS));
    }

    protected BookingResponse hold(User user, Event event, String... labels) {
        return bookingService.holdSeats(user.getId(), new HoldSeatsRequest(event.getId(),
                data.seatIds(event, labels)));
    }

    protected BookingResponse paid(User user, Event event, String... labels) {
        return bookingService.pay(user.getId(), hold(user, event, labels).id());
    }

    protected String transactionOf(BookingResponse booking) {
        return jdbc.queryForObject("select payment_reference from bookings where id = ?", String.class,
                booking.id());
    }

    protected MvcResult cancelRequest(User user, Long bookingId) throws Exception {
        return mvc.perform(post("/api/bookings/{id}/cancel", bookingId)
                .header(HttpHeaders.AUTHORIZATION, data.bearerToken(user))).andReturn();
    }

    /** The one refund_requests row of a charge; fails with a readable message if there is none or several. */
    protected Map<String, Object> row(String transactionId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "select * from refund_requests where transaction_id = ?", transactionId);
        assertThat(rows).as("refund_requests rows for transaction %s", transactionId).hasSize(1);
        return rows.getFirst();
    }

    protected String rowStatus(String transactionId) {
        return (String) row(transactionId).get("status");
    }

    protected int rowCount(String transactionId) {
        Integer count = jdbc.queryForObject("select count(*) from refund_requests where transaction_id = ?",
                Integer.class, transactionId);
        return count == null ? 0 : count;
    }

    protected Instant nextAttemptAt(String transactionId) {
        return jdbc.queryForObject("select next_attempt_at from refund_requests where transaction_id = ?",
                OffsetDateTime.class, transactionId).toInstant();
    }

    /** How many times the gateway was asked to refund this charge (failed calls included). */
    protected long refundCalls(String transactionId) {
        return mockingDetails(gateway).getInvocations().stream()
                .filter(call -> call.getMethod().getName().equals("refund"))
                .filter(call -> transactionId.equals(call.getArgument(0)))
                .count();
    }

    protected void assertRefundedExactlyOnce(String transactionId, BigDecimal amount) {
        assertThat(gateway.refundedAmount(transactionId)).as("money moved back for %s", transactionId)
                .isEqualByComparingTo(amount);
    }

    /** The provider fails the first refund of this charge, then works. */
    protected void failFirstRefundOf(String transactionId) {
        doThrow(new IllegalStateException("provider down")).doCallRealMethod()
                .when(gateway).refund(eq(transactionId), any());
    }

    protected void insertRefundRow(Long bookingId, String transactionId, BigDecimal amount, String source,
            String status, Instant now) {
        OffsetDateTime at = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);
        jdbc.update("""
                insert into refund_requests (booking_id, transaction_id, amount, source, status, attempts,
                                             next_attempt_at, created_at)
                values (?, ?, ?, ?, ?, 0, ?, ?)
                """, bookingId, transactionId, amount, source, status, at, at);
    }

    protected static Duration backoff(int attempt) {
        Duration backoff = Duration.ofMinutes(1L << (attempt - 1));
        return backoff.compareTo(Duration.ofHours(1)) > 0 ? Duration.ofHours(1) : backoff;
    }

    protected static IllegalStateException unchecked(SQLException ex) {
        return new IllegalStateException(ex);
    }
}
