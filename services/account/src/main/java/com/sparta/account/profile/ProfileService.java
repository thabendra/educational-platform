package com.sparta.account.profile;

import java.util.Locale;
import java.util.Objects;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import com.sparta.account.grpc.Callers.Caller;
import com.sparta.account.signup.AccountCreator;
import com.sparta.account.signup.SignupRules;
import com.sparta.account.signup.SignupStore;
import com.sparta.account.user.User;
import com.sparta.account.user.UserRepository;
import com.sparta.account.user.UserStatus;
import com.sparta.contracts.events.AccountContentRightsAccepted;
import com.sparta.contracts.events.AccountRenamed;
import com.sparta.contracts.events.EventTypes;
import com.sparta.platform.conventions.TextNormalizer;
import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;
import com.sparta.platform.outbox.Outbox;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * The logged-in user's own profile (ACC-11, FR-PF-01 to FR-PF-09): read by any role, edited by customers; a vendor's
 * content-rights acceptance (ACC-22, decision D108 a).
 *
 * <p>Only the caller's own row, by the id their token carried. A token outlives its account by up to 60 s (removed,
 * suspended, or a row that is gone): that is UNAUTHENTICATED, as if the session had ended (decision D27 a).
 *
 * <p>A save (Flow 17):
 * <ol>
 *   <li>CON-04's text rules (gRPC strings come untrimmed, "" when unset, decision D25 a), then FR-PF-02's.</li>
 *   <li>Nothing changed: the profile as it is, no write, no event.</li>
 *   <li>A new username (not only other capital letters) held by a pending sign-up is USERNAME_TAKEN (FR-SU-15).</li>
 *   <li>One transaction: the row (version + 1, no version check: the last save wins, FR-PF-09) and account.renamed
 *       with that version. users_username_uk refusing it is USERNAME_TAKEN; the old username is free at once.</li>
 * </ol>
 * Never logged: names and email.
 */
@Service
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class ProfileService {

    static final String METRIC = "profile.updated";

    private static final Logger log = LoggerFactory.getLogger(ProfileService.class);

    private final UserRepository users;
    private final SignupRules rules;
    private final SignupStore signups;
    private final Outbox outbox;
    private final TransactionTemplate transaction;
    private final MeterRegistry meters;

    public ProfileService(UserRepository users, SignupRules rules, SignupStore signups, Outbox outbox,
            TransactionTemplate transaction, MeterRegistry meters) {
        this.users = users;
        this.rules = rules;
        this.signups = signups;
        this.outbox = outbox;
        this.transaction = transaction;
        this.meters = meters;
    }

    /** The caller's account, when it is ACTIVE. */
    public User me(Caller caller) {
        return users.findById(caller.userId()).filter(user -> user.getStatus() == UserStatus.ACTIVE)
                .orElseThrow(() -> new SpartaException(ErrorCode.UNAUTHENTICATED));
    }

    /** A customer's save of names and username (the role was checked by the caller); returns the saved account. */
    public User update(Caller caller, String firstNameText, String lastNameText, String usernameText) {
        String firstName = clean(firstNameText, "firstName");
        String lastName = clean(lastNameText, "lastName");
        String username = clean(usernameText, "username");
        rules.checkProfile(firstName, lastName, username);

        User user = me(caller);
        boolean renamed = !Objects.equals(username, user.getUsername());
        if (!renamed && firstName.equals(user.getFirstName()) && lastName.equals(user.getLastName())) {
            return user;
        }
        if (renamed && !lower(username).equals(lower(user.getUsername())) && signups.usernameHeld(username)) {
            throw new SpartaException(ErrorCode.USERNAME_TAKEN, "username");
        }
        try {
            transaction.executeWithoutResult(status -> {
                long version = users.updateProfile(user.getId(), firstName, lastName, username)
                        .orElseThrow(() -> new SpartaException(ErrorCode.UNAUTHENTICATED));
                outbox.add(EventTypes.ACCOUNT_RENAMED, user.getId(), version, new AccountRenamed(user.getId(),
                        username, firstName, lastName, null, AccountRenamed.Role.CUSTOMER));
            });
        } catch (DataIntegrityViolationException e) {
            if (AccountCreator.clash(e).orElse(null) == ErrorCode.USERNAME_TAKEN) {
                throw new SpartaException(ErrorCode.USERNAME_TAKEN, "username");
            }
            throw e;
        }
        meters.counter(METRIC, "renamed", String.valueOf(renamed)).increment();
        log.atInfo().addKeyValue("event", "profile.updated").addKeyValue("userId", user.getId())
                .addKeyValue("usernameChanged", renamed).log("profile.updated");
        return me(caller);
    }

    /**
     * A vendor accepts "I own or have the rights to the videos I upload" (ACC-22, FR-VM-11; the role was checked by
     * the caller). The first time, one transaction: rights_accepted_at, version + 1 and account.content_rights_accepted
     * with that version, which Video's copy follows to allow uploads. Safe to repeat: already accepted is the account
     * as it is, no write, no event (decision D110 a). A vendor suspended or removed meanwhile is UNAUTHENTICATED, as
     * for {@link #me} (decision D111 a).
     *
     * @return the account, as it is now
     */
    public User acceptContentRights(Caller caller) {
        User user = me(caller);
        if (user.getRightsAcceptedAt() != null) {
            return user;
        }
        boolean accepted = Boolean.TRUE.equals(transaction.execute(status -> users.acceptContentRights(user.getId())
                .map(version -> {
                    outbox.add(EventTypes.ACCOUNT_CONTENT_RIGHTS_ACCEPTED, user.getId(), version,
                            new AccountContentRightsAccepted(user.getId()));
                    return true;
                }).orElse(false)));
        if (accepted) {
            log.atInfo().addKeyValue("event", "vendor.rights_accepted").addKeyValue("vendorId", user.getId())
                    .log("vendor.rights_accepted");
        }
        return me(caller);
    }

    /** CON-04's rules for one gRPC text field: trimmed, NFC, no control character; empty is null. */
    private static String clean(String text, String field) {
        try {
            return text == null ? null : TextNormalizer.normalize(text, false);
        } catch (IllegalArgumentException e) {
            throw new SpartaException(ErrorCode.FIELD_INVALID, field);
        }
    }

    private static String lower(String text) {
        return text == null ? "" : text.toLowerCase(Locale.ROOT);
    }
}
