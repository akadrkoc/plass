package com.plass.payment;

import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Retries refunds from the outbox until the provider confirms them.
 * <p>
 * Safe to run on several instances or overlapping with the first attempt made after a cancel: the due ids
 * are read without locks, and {@link RefundClaims#claim} then skips a booking that is locked, locks the row
 * and re-checks that it is still PENDING and due, and pushes next_attempt_at forward by the claim lease so
 * nobody else takes it while the provider call runs. A crash mid-call is retried after the lease, and the
 * gateway refund is idempotent per transaction id.
 * <p>
 * A row that reached FAILED (max attempts) is never picked up again. After the cause is fixed, an operator
 * reopens it: {@code update refund_requests set status='PENDING', attempts=0, next_attempt_at=now()
 * where id=?}.
 */
@Component
public class RefundRetryJob {

    private static final Logger log = LoggerFactory.getLogger(RefundRetryJob.class);

    private final RefundProcessor processor;
    private final RefundProperties properties;
    private final JdbcTemplate jdbc;
    private final Clock clock;

    public RefundRetryJob(RefundProcessor processor, RefundProperties properties, JdbcTemplate jdbc, Clock clock) {
        this.processor = processor;
        this.properties = properties;
        this.jdbc = jdbc;
        this.clock = clock;
    }

    @Scheduled(fixedDelayString = "${app.refund.retry-interval-ms}",
            initialDelayString = "${app.refund.retry-interval-ms}")
    public void runScheduled() {
        int processed = retryDueRefunds();
        if (processed > 0) {
            log.info("Checked {} due refund request(s)", processed);
        }
    }

    /** Returns how many due refund requests were checked without an unexpected error (skipped ones included). */
    public int retryDueRefunds() {
        List<Long> due = jdbc.queryForList("""
                select id from refund_requests
                where status = 'PENDING' and next_attempt_at <= ?
                order by next_attempt_at limit ?
                """, Long.class, OffsetDateTime.ofInstant(Instant.now(clock), ZoneOffset.UTC),
                properties.batchSize());
        int processed = 0;
        for (Long id : due) {
            try {
                processor.process(id);
                processed++;
            }
            catch (RuntimeException ex) {
                log.warn("Could not process refund request {}, will retry later", id, ex);
            }
        }
        return processed;
    }
}
