package com.plass.payment;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import javax.sql.DataSource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Writes refund_requests rows. {@link #request} joins the cancel transaction, so the row commits together
 * with the cancellation and never exists for a cancel that rolled back.
 */
@Component
public class RefundOutbox {

    private static final Logger log = LoggerFactory.getLogger(RefundOutbox.class);

    private static final String INSERT_COLUMNS = "insert into refund_requests (booking_id, transaction_id, "
            + "amount, source, status, attempts, next_attempt_at, created_at) values (?, ?, ?, ";

    private final JdbcTemplate jdbc;
    private final DataSource dataSource;
    private final Clock clock;

    public RefundOutbox(JdbcTemplate jdbc, DataSource dataSource, Clock clock) {
        this.jdbc = jdbc;
        this.dataSource = dataSource;
        this.clock = clock;
    }

    /**
     * Records that this charge must go back. One row per charge: a row that was checked and KEPT (a pay()
     * that looked failed but committed) is reopened for the real cancel; a row that is already PENDING,
     * DONE or FAILED is left alone and its id returned, so a duplicate-key error never surfaces.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public long request(long bookingId, String transactionId, BigDecimal amount, RefundSource source) {
        OffsetDateTime now = OffsetDateTime.ofInstant(Instant.now(clock), ZoneOffset.UTC);
        List<Long> inserted = jdbc.queryForList(INSERT_COLUMNS + "?, 'PENDING', 0, ?, ?) "
                + "on conflict (transaction_id) do update set status = 'PENDING', source = excluded.source, "
                + "attempts = 0, last_error = null, completed_at = null, "
                + "next_attempt_at = excluded.next_attempt_at "
                + "where refund_requests.status = 'KEPT' returning id",
                Long.class, bookingId, transactionId, amount, source.name(), now, now);
        if (!inserted.isEmpty()) {
            return inserted.getFirst();
        }
        Map<String, Object> existing = jdbc.queryForMap(
                "select id, status from refund_requests where transaction_id = ?", transactionId);
        if (!"PENDING".equals(existing.get("status"))) {
            // A DONE or FAILED row for a charge that is being cancelled now should be impossible.
            log.error("Refund request {} for booking {} (transaction {}) is {} but the booking was cancelled "
                    + "now; check it manually", existing.get("id"), bookingId, transactionId,
                    existing.get("status"));
        }
        return ((Number) existing.get("id")).longValue();
    }

    /**
     * Called after pay() rolled back or its outcome is unknown: the charge may or may not be persisted, so a
     * PAY_NOT_COMMITTED row asks for a check. Uses a raw autocommit connection, not JdbcTemplate: the failed
     * transaction's connection is still bound to this thread in afterCompletion. Empty on any error.
     */
    public Optional<Long> recordUnconfirmedCharge(long bookingId, String transactionId, BigDecimal amount) {
        OffsetDateTime now = OffsetDateTime.ofInstant(Instant.now(clock), ZoneOffset.UTC);
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(true);
            try (PreparedStatement insert = connection.prepareStatement(INSERT_COLUMNS
                    + "'PAY_NOT_COMMITTED', 'PENDING', 0, ?, ?) on conflict (transaction_id) do nothing "
                    + "returning id")) {
                insert.setLong(1, bookingId);
                insert.setString(2, transactionId);
                insert.setBigDecimal(3, amount);
                insert.setObject(4, now);
                insert.setObject(5, now);
                try (ResultSet rows = insert.executeQuery()) {
                    if (rows.next()) {
                        return Optional.of(rows.getLong(1));
                    }
                }
            }
            try (PreparedStatement select = connection.prepareStatement(
                    "select id from refund_requests where transaction_id = ?")) {
                select.setString(1, transactionId);
                try (ResultSet rows = select.executeQuery()) {
                    return rows.next() ? Optional.of(rows.getLong(1)) : Optional.empty();
                }
            }
        }
        catch (SQLException | RuntimeException ex) {
            log.error("Could not record the charge, reconcile charge of {} for booking {} (transaction {})",
                    amount, bookingId, transactionId, ex);
            return Optional.empty();
        }
    }
}
