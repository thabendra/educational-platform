package com.sparta.account.signup;

import java.util.Optional;

import org.hibernate.exception.ConstraintViolationException;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import com.sparta.account.user.User;
import com.sparta.account.user.UserRepository;
import com.sparta.contracts.events.AccountCreated;
import com.sparta.contracts.events.EventTypes;
import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.id.Ids;
import com.sparta.platform.outbox.Outbox;

/**
 * The customer account of a verified sign-up (ACC-04, FR-SU-13): the users row and its account.created event in one
 * transaction, so there is never an account without its event, or an event without its account (A-15).
 *
 * <p>The database is the final guard: two sign-ups of one email or username may both have passed the earlier checks,
 * and the unique index refuses the second. {@link #clash} tells which index it was.
 */
@Component
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class AccountCreator {

    static final String EMAIL_INDEX = "users_email_uk";
    static final String USERNAME_INDEX = "users_username_uk";
    static final String VENDOR_NAME_INDEX = "users_vendor_name_uk";

    private final UserRepository users;
    private final Outbox outbox;

    public AccountCreator(UserRepository users, Outbox outbox) {
        this.users = users;
        this.outbox = outbox;
    }

    /**
     * Inserts the customer and adds account.created (never the email, NFR-PR-01; CON-01's payload).
     *
     * @throws DataIntegrityViolationException when the email or username is taken: nothing is saved
     */
    @Transactional
    public User create(PendingSignup signup) {
        User user = users.saveAndFlush(User.customer(Ids.newId(), signup.firstName(), signup.lastName(),
                signup.username(), signup.email(), signup.passwordHash()));
        outbox.add(EventTypes.ACCOUNT_CREATED, user.getId(), user.getVersion(), new AccountCreated(user.getId(),
                user.getUsername(), user.getFirstName(), user.getLastName(), null, AccountCreated.Role.CUSTOMER));
        return user;
    }

    /**
     * Which unique index refused the insert: 409 EMAIL_ALREADY_REGISTERED, USERNAME_TAKEN or VENDOR_NAME_TAKEN (a
     * vendor's channel name, ignoring capital letters, removed vendors included: CR-12, ACC-15). Empty for any other
     * violation, a programming error the caller passes on.
     */
    public static Optional<ErrorCode> clash(DataIntegrityViolationException e) {
        for (Throwable cause = e; cause != null; cause = cause.getCause()) {
            if (cause instanceof ConstraintViolationException violation && violation.getConstraintName() != null) {
                return switch (violation.getConstraintName()) {
                    case EMAIL_INDEX -> Optional.of(ErrorCode.EMAIL_ALREADY_REGISTERED);
                    case USERNAME_INDEX -> Optional.of(ErrorCode.USERNAME_TAKEN);
                    case VENDOR_NAME_INDEX -> Optional.of(ErrorCode.VENDOR_NAME_TAKEN);
                    default -> Optional.empty();
                };
            }
        }
        return Optional.empty();
    }
}
