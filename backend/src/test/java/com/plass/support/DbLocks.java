package com.plass.support;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.List;
import java.util.function.BooleanSupplier;

import javax.sql.DataSource;

import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.fail;

/**
 * Lets concurrency tests observe that a transaction is really blocked on a database lock, without
 * sleeping: the check runs on its own connection and polls until a deadline. Waiters are filtered by
 * the SQL they are running, so a test proves <em>which</em> lock is being waited on.
 */
public final class DbLocks {

    /** The cancel's scan of the event's bookings. */
    public static final String BOOKINGS = "%from bookings%";
    /** Anything locking the events row (cancel's FOR UPDATE, a hold's FOR SHARE). */
    public static final String EVENTS = "%from events%";

    private static final String WAITERS = """
            select count(*) from pg_stat_activity
            where datname = current_database() and wait_event_type = 'Lock' and state = 'active'
              and query ilike ?
            """;

    private static final String DIAGNOSTICS = """
            select 'pid=' || pid || ' wait=' || wait_event || ' query=' || query from pg_stat_activity
            where datname = current_database() and wait_event_type = 'Lock' and state = 'active'
            """;

    private DbLocks() {
    }

    /** A row lock held by a raw JDBC connection; closing it rolls back, which releases the lock. */
    public interface HeldLock extends AutoCloseable {
        @Override
        void close();
    }

    /**
     * Takes a row lock (e.g. {@code select 1 from bookings where id = ? for update}) on a raw connection
     * that is not bound to Spring, and keeps it until {@link HeldLock#close()}. Lets a test make any
     * statement of the application wait for a lock, deterministically.
     */
    public static HeldLock holdRowLock(DataSource dataSource, String lockingSql, Object... args)
            throws SQLException {
        Connection connection = dataSource.getConnection();
        try {
            connection.setAutoCommit(false);
            try (PreparedStatement statement = connection.prepareStatement(lockingSql)) {
                for (int i = 0; i < args.length; i++) {
                    statement.setObject(i + 1, args[i]);
                }
                statement.execute();
            }
        }
        catch (SQLException | RuntimeException ex) {
            closeQuietly(connection);
            throw ex;
        }
        return () -> closeQuietly(connection);
    }

    private static void closeQuietly(Connection connection) {
        try {
            connection.rollback();
        }
        catch (SQLException ignored) {
            // the connection is closed next either way
        }
        try {
            connection.close();
        }
        catch (SQLException ignored) {
            // nothing more to do
        }
    }

    public static int lockWaiters(JdbcTemplate jdbc, String queryLike) {
        Integer count = jdbc.queryForObject(WAITERS, Integer.class, queryLike);
        return count == null ? 0 : count;
    }

    /**
     * Waits (max 10 s) until at least {@code expected} sessions running SQL like {@code queryLike} wait for
     * a lock; fails the test, listing all current lock waiters, otherwise.
     */
    public static void awaitLockWaiters(JdbcTemplate jdbc, int expected, String queryLike)
            throws InterruptedException {
        if (!pollUntil(() -> lockWaiters(jdbc, queryLike) >= expected)) {
            fail("Expected at least %d session(s) waiting for a lock on SQL like '%s', but there were %d. "
                    + "Current lock waiters: %s", expected, queryLike, lockWaiters(jdbc, queryLike),
                    currentWaiters(jdbc));
        }
    }

    public static List<String> currentWaiters(JdbcTemplate jdbc) {
        return jdbc.queryForList(DIAGNOSTICS, String.class);
    }

    public static boolean pollUntil(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + 10_000_000_000L;
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return true;
            }
            Thread.sleep(20);
        }
        return condition.getAsBoolean();
    }
}
