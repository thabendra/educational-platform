package com.sparta.account.user;

import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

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
}
