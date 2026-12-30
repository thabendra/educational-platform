package com.sparta.account.user;

import java.time.Instant;
import java.util.UUID;

import com.sparta.account.jwt.Role;
import com.sparta.platform.core.data.BaseEntity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

/**
 * One account of any role: a row of users (ACC-03, §8.6). BaseEntity gives id, created_at, updated_at and version.
 * ACC-03 only reads it (is the email or username taken?); the specs that create and change accounts (ACC-04 on)
 * add what they need here.
 *
 * <p>The email, username and vendor name are kept as they were typed; uniqueness ignores capital letters (the
 * unique indexes are on lower(...)). The password hash is an Argon2id string, never the password.
 */
@Entity
@Table(name = "users")
@Getter                                             // read-only: no setters (PLT-03)
@NoArgsConstructor(access = AccessLevel.PROTECTED)   // for Hibernate
public class User extends BaseEntity {

    @Enumerated(EnumType.STRING)
    @Column(name = "role", nullable = false, length = 16)
    private Role role;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 16)
    private UserStatus status;

    @Column(name = "email", nullable = false, length = 254)
    private String email;

    @Column(name = "username", length = 30)
    private String username;

    @Column(name = "first_name", length = 50)
    private String firstName;

    @Column(name = "last_name", length = 50)
    private String lastName;

    @Column(name = "vendor_name", length = 50)
    private String vendorName;

    @Column(name = "password_hash", length = 255)
    private String passwordHash;

    @Column(name = "rights_accepted_at")
    private Instant rightsAcceptedAt;

    @Column(name = "last_login_at")
    private Instant lastLoginAt;

    @Column(name = "suspension_reason", length = 500)
    private String suspensionReason;

    @Column(name = "suspended_at")
    private Instant suspendedAt;

    private User(UUID id, Role role, UserStatus status) {
        super(id);
        this.role = role;
        this.status = status;
    }

    /**
     * A new customer from a verified sign-up (ACC-04): always CUSTOMER and ACTIVE (FR-SU-11), the fields as typed.
     *
     * @param id a new {@link com.sparta.platform.core.id.Ids#newId()}, also the account.created aggregateId
     */
    public static User customer(UUID id, String firstName, String lastName, String username, String email,
            String passwordHash) {
        User user = new User(id, Role.CUSTOMER, UserStatus.ACTIVE);
        user.firstName = firstName;
        user.lastName = lastName;
        user.username = username;
        user.email = email;
        user.passwordHash = passwordHash;
        return user;
    }

    /**
     * A new vendor created by the Super Admin (ACC-15, FR-VM-03): always VENDOR and INVITED, no password until the
     * invite link is accepted.
     *
     * @param id a new {@link com.sparta.platform.core.id.Ids#newId()}, also the account.created aggregateId
     */
    public static User vendor(UUID id, String vendorName, String email) {
        User user = new User(id, Role.VENDOR, UserStatus.INVITED);
        user.vendorName = vendorName;
        user.email = email;
        return user;
    }

    /**
     * The one Super Admin, made by the bootstrap Job (ACC-21, §8.15, FR-PF-06): SUPER_ADMIN and INVITED, no name and no
     * password until the emailed link is accepted.
     */
    public static User superAdmin(UUID id, String email) {
        User user = new User(id, Role.SUPER_ADMIN, UserStatus.INVITED);
        user.email = email;
        return user;
    }

    @Override
    public String toString() {   // never the email or the password hash (NFR-PR-01)
        return "User[id=" + getId() + ", role=" + role + ", status=" + status + "]";
    }
}
