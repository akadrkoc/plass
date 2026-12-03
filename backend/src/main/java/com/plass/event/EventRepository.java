package com.plass.event;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import jakarta.persistence.LockModeType;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface EventRepository extends JpaRepository<Event, Long>, JpaSpecificationExecutor<Event> {

    /** Same as the inherited method, but fetches the venue in the same query (no N+1). */
    @Override
    @EntityGraph(attributePaths = "venue")
    Page<Event> findAll(Specification<Event> spec, Pageable pageable);

    @EntityGraph(attributePaths = "venue")
    Optional<Event> findWithVenueById(Long id);

    /**
     * Loads the event with a real {@code FOR UPDATE} (native on purpose: Hibernate would render
     * PESSIMISTIC_WRITE as {@code FOR NO KEY UPDATE}). No venue fetch, so only the events row is locked.
     * Used by event cancel: concurrent cancels and new holds wait here. It also blocks the foreign-key check
     * of booking inserts (defense in depth for any insert path that skips {@link #findByIdForShare}).
     */
    @Query(value = "select * from events where id = :id for update", nativeQuery = true)
    Optional<Event> findByIdForUpdate(@Param("id") Long id);

    /**
     * Loads the event with a shared lock (no venue fetch, so only the events row is locked). Holds use it:
     * they do not block each other but wait for an in-flight cancel. Every code path that inserts bookings
     * must take this lock first.
     */
    @Lock(LockModeType.PESSIMISTIC_READ)
    @Query("select e from Event e where e.id = :id")
    Optional<Event> findByIdForShare(@Param("id") Long id);

    @EntityGraph(attributePaths = "venue")
    Page<Event> findAllBy(Pageable pageable);

    @Query("""
            select distinct v.city from Event e join e.venue v
            where e.status = com.plass.event.EventStatus.PUBLISHED and e.startsAt > :now
            order by v.city
            """)
    List<String> findCitiesWithUpcomingEvents(@Param("now") Instant now);

    long countByStatusAndStartsAtAfter(EventStatus status, Instant instant);
}
