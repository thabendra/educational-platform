package com.sparta.account.password;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Optional;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import com.sparta.account.session.SessionService;
import com.sparta.account.session.Tokens;
import com.sparta.account.user.User;
import com.sparta.account.user.UserRepository;
import com.sparta.platform.outbox.Outbox;

/**
 * What every password change does, the reset (ACC-10) and the change from the profile (ACC-12), decision D47 a.
 *
 * <ol>
 *   <li>{@link #save}: one transaction with the new Argon2id hash, password_changed_at and version + 1, and the outbox
 *       row email:password_changed (FR-FP-08, FR-PF-05). password_changed_at is the app's clock in whole
 *       milliseconds, the unit of a session's createdAt, so refresh's backstop (ACC-02) never refuses the session
 *       made right after (decision D44 a).</li>
 *   <li>{@link #newSession}: after commit, every session of the user ends, and one new session is made for this
 *       device.</li>
 * </ol>
 * The callers clean their own Redis keys (the lockout, the reset) in between. Never logged: a password or the email.
 */
@Component
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class PasswordChanger {

    /** The SES template of the email (PLT-04's email:&lt;template&gt; rows); it is made outside this service. */
    public static final String EMAIL = "email:password_changed";
    public static final String EMAIL_TYPE = "account.password_changed";

    /** The email row's payload: {"to": ..., "templateData": {"name": ...}}. The address is private. */
    record PasswordChangedEmail(String to, TemplateData templateData) {

        @Override
        public String toString() {
            return "PasswordChangedEmail[to=<hidden>]";
        }
    }

    /** The name the email greets: a customer's first name, a vendor's channel name, or empty. */
    record TemplateData(String name) {
    }

    private final UserRepository users;
    private final PasswordHasher passwords;
    private final SessionService sessions;
    private final Outbox outbox;
    private final TransactionTemplate transaction;
    private final Clock clock;

    public PasswordChanger(UserRepository users, PasswordHasher passwords, SessionService sessions, Outbox outbox,
            TransactionTemplate transaction, ObjectProvider<Clock> clock) {
        this.users = users;
        this.passwords = passwords;
        this.sessions = sessions;
        this.outbox = outbox;
        this.transaction = transaction;
        this.clock = clock.getIfAvailable(Clock::systemUTC);
    }

    /**
     * The new password and its email, in one transaction. Only an ACTIVE account changes: one suspended or removed
     * since the caller read it gets nothing written, and the caller reads it again for its reply.
     *
     * @return when the password changed, or empty when the account is no longer active
     */
    public Optional<Instant> save(User user, String newPassword) {
        String hash = passwords.hash(newPassword);
        Instant changedAt = clock.instant().truncatedTo(ChronoUnit.MILLIS);
        return Optional.ofNullable(transaction.execute(tx -> users.changePassword(user.getId(), hash, changedAt)
                .map(version -> {
                    outbox.add(EMAIL, EMAIL_TYPE, 1, user.getId(), version,
                            new PasswordChangedEmail(user.getEmail(), new TemplateData(nameOf(user))));
                    return changedAt;
                })
                .orElse(null)));
    }

    /** After commit: every session ends (FR-FP-06, FR-PF-05), then this device's new one. */
    public Tokens newSession(User user, boolean rememberMe) {
        sessions.endAll(user.getId());
        return sessions.create(user.getId(), user.getRole(), rememberMe);
    }

    static String nameOf(User user) {
        if (user.getFirstName() != null) {
            return user.getFirstName();
        }
        return user.getVendorName() == null ? "" : user.getVendorName();
    }
}
