package com.plass.user;

import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface UserRepository extends JpaRepository<User, Long> {

    /** Exact match: callers pass the normalised (trimmed, lower-cased) email, as registration stores it. */
    Optional<User> findByEmail(String email);

    boolean existsByEmail(String email);

    /**
     * Serialises hold requests of one user. NOWAIT: a second concurrent hold by the same user fails at
     * once (SQLSTATE 55P03 -> 409 TRY_AGAIN) instead of queueing. FOR NO KEY UPDATE does not block
     * foreign-key checks on bookings.
     */
    @Query(value = "select * from users where id = :id for no key update nowait", nativeQuery = true)
    Optional<User> lockForHold(@Param("id") Long id);

    /** Role only, by primary key: used to re-check admins on every /api/admin request. */
    @Query("select u.role from User u where u.id = :id")
    Optional<Role> findRoleById(@Param("id") Long id);
}
