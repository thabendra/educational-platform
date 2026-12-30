package com.sparta.account.bootstrap;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

import lombok.extern.slf4j.Slf4j;
import org.hibernate.exception.ConstraintViolationException;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import com.sparta.account.session.RefreshTokens;
import com.sparta.account.signup.AccountCreator;
import com.sparta.account.signup.CodeEmail;
import com.sparta.account.signup.SignupRules;
import com.sparta.account.user.User;
import com.sparta.account.user.UserRepository;
import com.sparta.account.user.UserStatus;
import com.sparta.account.vendor.AccountVendorProperties;
import com.sparta.account.vendor.VendorInvites;
import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.id.Ids;

/**
 * The Super Admin's bootstrap (ACC-21, §8.15, FR-PF-06): the one Super Admin, INVITED with no password, and a
 * set-password link by email (ACC-15's links; accept sets the password). Run by the bootstrap Job
 * ({@link BootstrapRunner}); safe to run any number of times.
 *
 * <ol>
 *   <li>No Super Admin (but removed ones): one transaction, the user (SUPER_ADMIN, INVITED, the email in lower case)
 *       and a SENT link of account.vendor-invite.ttl-hours; then the email. Two runs at once: the partial unique
 *       index users_one_super_admin_uk (V12) lets one insert win; the other carries on with the winner's row.</li>
 *   <li>ACTIVE or SUSPENDED, or INVITED with a link that still works: nothing changes (bootstrap.skipped).</li>
 *   <li>INVITED without a working link (the first email was lost, or the link expired): with the user's row locked,
 *       every SENT link expires and a new one goes to the stored email (it is changed only in the database).</li>
 *   <li>SES refuses the email: the link expires at once and the result is EMAIL_FAILED, so the Job fails; a later run
 *       sends a new link (step 3).</li>
 * </ol>
 * No outbox event: no service copies the Super Admin. Neither the email, the token nor the link is ever logged.
 */
@Slf4j
@Service
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class SuperAdminBootstrap {

    /** What a run did. */
    public enum Outcome {
        CREATED, SKIPPED, RESENT, EMAIL_FAILED
    }

    /** The bootstrap can't be done as set up: its message says what to change, without the email. */
    public static final class Refused extends RuntimeException {

        Refused(String message) {
            super(message);
        }
    }

    static final String ONE_SUPER_ADMIN_INDEX = "users_one_super_admin_uk";

    /** The Super Admin's row, if there is one (not REMOVED). */
    private record Existing(UUID id, UserStatus status, String email) {
    }

    /** A link written, not yet emailed. */
    private record NewLink(UUID inviteId, String token) {
    }

    private final UserRepository users;
    private final JdbcTemplate sql;
    private final VendorInvites invites;
    private final TransactionTemplate transaction;
    private final RefreshTokens tokens;
    private final CodeEmail email;
    private final Clock clock;
    private final int ttlHours;
    private final String linkUrl;

    public SuperAdminBootstrap(UserRepository users, JdbcTemplate sql, VendorInvites invites,
            TransactionTemplate transaction, RefreshTokens tokens, CodeEmail email, AccountVendorProperties settings,
            ObjectProvider<Clock> clock) {
        this.users = users;
        this.sql = sql;
        this.invites = invites;
        this.transaction = transaction;
        this.tokens = tokens;
        this.email = email;
        this.clock = clock.getIfAvailable(Clock::systemUTC);
        this.ttlHours = settings.vendorInvite().ttlHours();
        this.linkUrl = settings.vendorInvite().linkUrl();
    }

    /**
     * One run of the bootstrap.
     *
     * @param adminEmail account.bootstrap.admin-email (SPARTA_BOOTSTRAP_ADMIN_EMAIL); used only when there is no Super
     *                   Admin yet
     * @throws Refused when the email is no valid email, or is already another account's
     */
    public Outcome run(String adminEmail) {
        String address = adminEmail == null ? "" : adminEmail.strip().toLowerCase(Locale.ROOT);
        if (!SignupRules.validEmail(address)) {
            throw new Refused("setting sparta.account.bootstrap.admin-email (SPARTA_BOOTSTRAP_ADMIN_EMAIL) must be "
                    + "a valid email");
        }
        Optional<Existing> existing = existing();
        if (existing.isEmpty()) {
            Optional<Outcome> created = create(address);
            if (created.isPresent()) {
                return created.get();
            }
            existing = existing();   // another run inserted it at the same moment
        }
        return again(existing.orElseThrow(() -> new IllegalStateException("the Super Admin is gone again")));
    }

    private Optional<Outcome> create(String address) {
        UUID id = Ids.newId();
        String token = tokens.newToken();
        UUID inviteId;
        try {
            inviteId = transaction.execute(_ -> {
                users.saveAndFlush(User.superAdmin(id, address));
                return invites.add(id, RefreshTokens.hash(token), expiresAt());
            });
        } catch (DataIntegrityViolationException e) {
            // Two runs at once with the same email may be refused by either index: a Super Admin there now is the
            // other run's, whichever index said so.
            if (violates(e) || existing().isPresent()) {
                return Optional.empty();
            }
            if (AccountCreator.clash(e).orElse(null) == ErrorCode.EMAIL_ALREADY_REGISTERED) {
                throw new Refused("the bootstrap email is already another account's: set another "
                        + "SPARTA_BOOTSTRAP_ADMIN_EMAIL");
            }
            throw e;
        }
        log.atInfo().addKeyValue("event", "bootstrap.created").addKeyValue("userId", id).log("bootstrap.created");
        return Optional.of(send(id, new NewLink(inviteId, token), address) ? Outcome.CREATED : Outcome.EMAIL_FAILED);
    }

    /** A Super Admin exists: a new link only while INVITED without one that works. */
    private Outcome again(Existing admin) {
        if (admin.status() != UserStatus.INVITED) {
            return skipped(admin);
        }
        NewLink link = transaction.execute(_ -> {
            sql.queryForObject("SELECT id FROM users WHERE id = ? FOR UPDATE", UUID.class, admin.id());
            if (invites.hasUsable(admin.id())) {
                return null;   // a link that works: nothing to send (also after a run at the same moment)
            }
            invites.expireSent(admin.id());
            String token = tokens.newToken();
            return new NewLink(invites.add(admin.id(), RefreshTokens.hash(token), expiresAt()), token);
        });
        if (link == null) {
            return skipped(admin);
        }
        log.atInfo().addKeyValue("event", "bootstrap.resent").addKeyValue("userId", admin.id()).log("bootstrap.resent");
        return send(admin.id(), link, admin.email()) ? Outcome.RESENT : Outcome.EMAIL_FAILED;
    }

    private static Outcome skipped(Existing admin) {
        log.atInfo().addKeyValue("event", "bootstrap.skipped").addKeyValue("status", admin.status())
                .log("bootstrap.skipped");
        return Outcome.SKIPPED;
    }

    /** The email now; if SES can't take it, the link stops working at once. */
    private boolean send(UUID userId, NewLink link, String to) {
        Optional<String> failure = email.sendInvite(to, null, linkUrl + "#token=" + link.token(), ttlHours);
        if (failure.isEmpty()) {
            return true;
        }
        invites.expire(link.inviteId());
        log.atWarn().addKeyValue("event", "bootstrap.email_failed").addKeyValue("userId", userId)
                .addKeyValue("reason", failure.get()).log("bootstrap.email_failed");
        return false;
    }

    private Optional<Existing> existing() {
        return sql.query("SELECT id, status, email FROM users WHERE role = 'SUPER_ADMIN' AND status <> 'REMOVED'",
                SuperAdminBootstrap::row).stream().findFirst();   // at most one: users_one_super_admin_uk
    }

    private static Existing row(ResultSet row, int n) throws SQLException {
        return new Existing(row.getObject("id", UUID.class), UserStatus.valueOf(row.getString("status")),
                row.getString("email"));
    }

    private Instant expiresAt() {
        return clock.instant().truncatedTo(ChronoUnit.MILLIS).plus(Duration.ofHours(ttlHours));
    }

    private static boolean violates(DataIntegrityViolationException e) {
        for (Throwable cause = e; cause != null; cause = cause.getCause()) {
            if (cause instanceof ConstraintViolationException violation) {
                return SuperAdminBootstrap.ONE_SUPER_ADMIN_INDEX.equals(violation.getConstraintName());
            }
        }
        return false;
    }
}
