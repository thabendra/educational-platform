package com.sparta.account.user;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import jakarta.persistence.LockModeType;

import org.springframework.data.domain.Limit;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Propagation;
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
     * A vendor accepts the content rights (ACC-22, FR-VM-11): rights_accepted_at from the database's clock (decision
     * D109 a) and version + 1, only the first time, in one statement that gives the new version for
     * account.content_rights_accepted. Only an ACTIVE vendor. Two accepts at once: one changes the row, the other
     * finds it set and changes nothing. Runs in the caller's transaction.
     *
     * @return the new version, or empty when it was already accepted, or the account is gone or no longer active
     */
    @Query(value = "UPDATE users SET rights_accepted_at = now(), version = version + 1 WHERE id = :id "
            + "AND role = 'VENDOR' AND status = 'ACTIVE' AND rights_accepted_at IS NULL RETURNING version",
            nativeQuery = true)
    Optional<Long> acceptContentRights(@Param("id") UUID id);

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
     * Suspend (ACC-14, ACC-16, §5.6): ACTIVE or INVITED → SUSPENDED with the reason and suspended_at = now(), the
     * status it came from kept in status_before_suspension, version + 1, only for an account of the expected role
     * (customers are never INVITED). Runs in the caller's transaction.
     *
     * @return the new version, or empty when nothing changed (no such account, another role, or not ACTIVE or INVITED)
     */
    @Query(value = "UPDATE users SET status_before_suspension = status, status = 'SUSPENDED', "
            + "suspension_reason = :reason, suspended_at = now(), version = version + 1 "
            + "WHERE id = :id AND role = :role AND status IN ('ACTIVE', 'INVITED') RETURNING version",
            nativeQuery = true)
    Optional<Long> suspend(@Param("id") UUID id, @Param("role") String role, @Param("reason") String reason);

    /**
     * Reactivate (ACC-14, ACC-16, FR-CM-05, FR-VM-06): the mirror, SUSPENDED → the status before the suspension
     * (ACTIVE, or INVITED for a vendor who had not set a password; ACTIVE when unknown), with the reason, the time and
     * that status cleared, version + 1, only for an account of the expected role. Runs in the caller's transaction.
     *
     * @return the new version, or empty when nothing changed (no such account, another role, or not SUSPENDED)
     */
    @Query(value = "UPDATE users SET status = COALESCE(status_before_suspension, 'ACTIVE'), "
            + "status_before_suspension = NULL, suspension_reason = NULL, suspended_at = NULL, version = version + 1 "
            + "WHERE id = :id AND role = :role AND status = 'SUSPENDED' RETURNING version", nativeQuery = true)
    Optional<Long> reactivate(@Param("id") UUID id, @Param("role") String role);

    /**
     * Rename a vendor (ACC-16, FR-VM-04): the channel name, version + 1, for a VENDOR that is not REMOVED. Runs in the
     * caller's transaction. The unique index users_vendor_name_uk refuses a name taken in any case, removed vendors'
     * names included (CR-12).
     *
     * @return the new version, or empty when there is no such vendor (or it is removed)
     */
    @Query(value = "UPDATE users SET vendor_name = :name, version = version + 1 "
            + "WHERE id = :id AND role = 'VENDOR' AND status <> 'REMOVED' RETURNING version", nativeQuery = true)
    Optional<Long> renameVendor(@Param("id") UUID id, @Param("name") String name);

    /**
     * The vendor's row, locked until the caller's transaction ends (ACC-17, decision D66 a): the removal compares the
     * typed name with the name it then removes, and a rename at the same moment waits (or went first).
     *
     * @return the user (SELECT … FOR UPDATE), or empty when there is no such id; the caller checks the role
     */
    @Transactional(propagation = Propagation.MANDATORY)
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select u from User u where u.id = :id")
    Optional<User> lockById(@Param("id") UUID id);

    /**
     * Remove a vendor (ACC-17, FR-VM-07, CR-10, CR-12): REMOVED, the password hash cleared, version + 1. The row stays
     * as a tombstone: the email and the channel name stay, so the unique indexes keep them reserved.
     *
     * @return the new version, or empty when there is no such vendor or it is already removed
     */
    @Query(value = "UPDATE users SET status = 'REMOVED', password_hash = NULL, version = version + 1 WHERE id = :id "
            + "AND role = 'VENDOR' AND status IN ('ACTIVE', 'SUSPENDED', 'INVITED') RETURNING version",
            nativeQuery = true)
    Optional<Long> removeVendor(@Param("id") UUID id);

    /**
     * One page of the resync (ACC-04, PLT-06): every account after {@code after}, of every role and status (removed
     * ones too), in id order, from the primary key's index. Ids are UUIDv7, so new accounts come after the cursor.
     */
    List<User> findByIdGreaterThanOrderByIdAsc(UUID after, Limit limit);
}
