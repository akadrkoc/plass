package com.plass.booking;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface BookingRepository extends JpaRepository<Booking, Long> {

    @EntityGraph(attributePaths = {"event", "event.venue"})
    List<Booking> findByUserIdOrderByCreatedAtDesc(Long userId);

    @EntityGraph(attributePaths = {"event", "event.venue"})
    Optional<Booking> findWithEventById(Long id);

    /**
     * Loads a booking with a row lock ({@code SELECT ... FOR UPDATE}). A second transaction asking for
     * the same booking waits until the first one commits and then sees its result. Only the booking
     * row is locked (no fetch joins), so payments for other bookings of the same event never wait.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select b from Booking b where b.id = :id")
    Optional<Booking> findByIdForUpdate(@Param("id") Long id);

    /** The user's own PENDING holds on one event, locked in id order (replaced by a new hold). */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
            select b from Booking b
            where b.user.id = :userId and b.event.id = :eventId
              and b.status = com.plass.booking.BookingStatus.PENDING
            order by b.id
            """)
    List<Booking> findPendingByUserAndEventForUpdate(@Param("userId") Long userId, @Param("eventId") Long eventId);

    /** Unexpired PENDING holds on events other than eventId that have not started (those cannot be paid). */
    @Query("""
            select count(b) from Booking b
            where b.user.id = :userId and b.event.id <> :eventId
              and b.status = com.plass.booking.BookingStatus.PENDING and b.expiresAt > :now
              and b.event.startsAt > :now
            """)
    long countActiveHoldsOnOtherEvents(@Param("userId") Long userId, @Param("eventId") Long eventId,
            @Param("now") Instant now);

    /** Seats (booking items) the user already owns in CONFIRMED bookings of this event. */
    @Query("""
            select count(i) from BookingItem i
            where i.booking.user.id = :userId and i.booking.event.id = :eventId
              and i.booking.status = com.plass.booking.BookingStatus.CONFIRMED
            """)
    long countConfirmedSeats(@Param("userId") Long userId, @Param("eventId") Long eventId);

    /**
     * Pending and paid bookings of an event, locked like {@link #findByIdForUpdate}. Used when an event
     * is cancelled, so it waits for payments in progress instead of failing on a version conflict.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
            select b from Booking b
            where b.event.id = :eventId
              and b.status in (com.plass.booking.BookingStatus.PENDING, com.plass.booking.BookingStatus.CONFIRMED)
            order by b.id
            """)
    List<Booking> findActiveByEventIdForUpdate(@Param("eventId") Long eventId);

    /** Ids of the oldest overdue holds first; the expiry job then handles each one on its own. */
    @Query("""
            select b.id from Booking b
            where b.status = com.plass.booking.BookingStatus.PENDING and b.expiresAt <= :now
            order by b.expiresAt
            """)
    List<Long> findOverdueHoldIds(@Param("now") Instant now, Pageable page);

    boolean existsByReference(String reference);

    // ---- reporting queries for the admin dashboard ----

    long countByStatus(BookingStatus status);

    @Query("select coalesce(sum(b.totalAmount), 0) from Booking b "
            + "where b.status = com.plass.booking.BookingStatus.CONFIRMED")
    BigDecimal totalConfirmedRevenue();

    @Query("select count(i) from BookingItem i "
            + "where i.booking.status = com.plass.booking.BookingStatus.CONFIRMED")
    long countSoldTickets();

    @Query("""
            select new com.plass.booking.EventRevenue(b.event.id, sum(b.totalAmount))
            from Booking b
            where b.status = com.plass.booking.BookingStatus.CONFIRMED and b.event.id in :eventIds
            group by b.event.id
            """)
    List<EventRevenue> revenueByEventIds(@Param("eventIds") Collection<Long> eventIds);

    @Query("""
            select new com.plass.booking.SaleLine(b.confirmedAt, i.price)
            from BookingItem i join i.booking b
            where b.status = com.plass.booking.BookingStatus.CONFIRMED and b.confirmedAt >= :from
            """)
    List<SaleLine> findSaleLinesSince(@Param("from") Instant from);

    @EntityGraph(attributePaths = {"user", "event"})
    List<Booking> findTop8ByStatusOrderByConfirmedAtDesc(BookingStatus status);
}
