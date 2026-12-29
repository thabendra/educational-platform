package com.sparta.account.user;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.domain.Limit;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

/**
 * The users table. The lookups compare lower(...) on both sides, the expression the unique indexes are on, so
 * PostgreSQL answers them from users_email_uk and users_username_uk. (Spring Data's ...IgnoreCase uses upper(),
 * which no index covers.)
 */
public interface UserRepository extends JpaRepository<User, UUID> {

    /** Whether any account, of any role and status (removed ones too, CR-10), has this email. */
    @Query("select count(u) > 0 from User u where lower(u.email) = lower(:email)")
    boolean emailTaken(@Param("email") String email);

    /** Whether any account has this username, ignoring capital letters (FR-SU-02). */
    @Query("select count(u) > 0 from User u where lower(u.username) = lower(:username)")
    boolean usernameTaken(@Param("username") String username);

    /** The account with this email, ignoring capital letters (login, ACC-06): any role and status. */
    @Query("select u from User u where lower(u.email) = lower(:email)")
    Optional<User> findByEmail(@Param("email") String email);

    /**
     * A successful login (ACC-06): last_login_at = now and version + 1, with no version check (the last save wins for
     * this column, PLT-03); a non-null {@code newHash} replaces the password hash (a changed Argon2 cost).
     *
     * @return 1, or 0 when the account is gone meanwhile
     */
    @Transactional
    @Modifying
    @Query("update User u set u.lastLoginAt = current_timestamp, u.version = u.version + 1, "
            + "u.passwordHash = coalesce(:newHash, u.passwordHash) where u.id = :id")
    int recordLogin(@Param("id") UUID id, @Param("newHash") String newHash);

    /**
     * A customer's profile save (ACC-11, decision D26 a): names and username, version + 1, with no version check (the
     * last save wins, FR-PF-09), in one statement that gives the new version for account.renamed. Only an ACTIVE row.
     * Runs in the caller's transaction.
     *
     * @return the new version, or empty when the account is gone or no longer active
     * @throws org.springframework.dao.DataIntegrityViolationException users_username_uk: the username is taken
     */
    @Query(value = "UPDATE users SET first_name = :firstName, last_name = :lastName, username = :username, "
            + "version = version + 1 WHERE id = :id AND status = 'ACTIVE' RETURNING version", nativeQuery = true)
    Optional<Long> updateProfile(@Param("id") UUID id, @Param("firstName") String firstName,
            @Param("lastName") String lastName, @Param("username") String username);

    /**
     * A new password (ACC-10 reset, ACC-12 change): the hash, password_changed_at and version + 1, in one statement
     * that gives the new version for the outbox row. Only an ACTIVE row: one suspended or removed meanwhile is left
     * as it is. Runs in the caller's transaction.
     *
     * @param changedAt the app's clock in whole milliseconds, the unit of a session's createdAt (decision D44 a)
     * @return the new version, or empty when the account is gone or no longer active
     */
    @Query(value = "UPDATE users SET password_hash = :hash, password_changed_at = :changedAt, version = version + 1 "
            + "WHERE id = :id AND status = 'ACTIVE' RETURNING version", nativeQuery = true)
    Optional<Long> changePassword(@Param("id") UUID id, @Param("hash") String hash,
            @Param("changedAt") Instant changedAt);

    /**
     * Accept an invite (ACC-15): the first password, INVITED → ACTIVE, version + 1. Runs in the caller's transaction,
     * with the link locked.
     *
     * @return the new version, or empty when the account is no longer INVITED (suspended or removed before it accepted)
     */
    @Query(value = "UPDATE users SET password_hash = :hash, status = 'ACTIVE', version = version + 1 "
            + "WHERE id = :id AND status = 'INVITED' RETURNING version", nativeQuery = true)
    Optional<Long> acceptInvite(@Param("id") UUID id, @Param("hash") String hash);

    /**
     * Suspend (ACC-14, §5.6): ACTIVE → SUSPENDED with the reason and suspended_at = now(), version + 1, only for an
     * account of the expected role. Runs in the caller's transaction.
     *
     * @return the new version, or empty when nothing changed (no such account, another role, or not ACTIVE)
     */
    @Query(value = "UPDATE users SET status = 'SUSPENDED', suspension_reason = :reason, suspended_at = now(), "
            + "version = version + 1 WHERE id = :id AND role = :role AND status = 'ACTIVE' RETURNING version",
            nativeQuery = true)
    Optional<Long> suspend(@Param("id") UUID id, @Param("role") String role, @Param("reason") String reason);

    /**
     * Reactivate (ACC-14, FR-CM-05): the mirror, SUSPENDED → ACTIVE with the reason and suspended_at cleared,
     * version + 1, only for an account of the expected role. Runs in the caller's transaction.
     *
     * @return the new version, or empty when nothing changed (no such account, another role, or not SUSPENDED)
     */
    @Query(value = "UPDATE users SET status = 'ACTIVE', suspension_reason = NULL, suspended_at = NULL, "
            + "version = version + 1 WHERE id = :id AND role = :role AND status = 'SUSPENDED' RETURNING version",
            nativeQuery = true)
    Optional<Long> reactivate(@Param("id") UUID id, @Param("role") String role);

    /**
     * One page of the resync (ACC-04, PLT-06): every account after {@code after}, of every role and status (removed
     * ones too), in id order, from the primary key's index. Ids are UUIDv7, so new accounts come after the cursor.
     */
    List<User> findByIdGreaterThanOrderByIdAsc(UUID after, Limit limit);
}
