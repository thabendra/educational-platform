package com.sparta.account.vendor;

import java.time.Clock;
import java.util.Optional;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import com.sparta.account.jwt.Role;
import com.sparta.account.password.PasswordHasher;
import com.sparta.account.session.AuthTokens;
import com.sparta.account.session.RefreshTokens;
import com.sparta.account.session.SessionService;
import com.sparta.account.session.Tokens;
import com.sparta.account.signup.EmailMask;
import com.sparta.account.signup.SignupRules;
import com.sparta.account.user.User;
import com.sparta.account.user.UserRepository;
import com.sparta.account.user.UserStatus;
import com.sparta.account.vendor.VendorInvites.Invite;
import com.sparta.account.vendor.VendorInvites.Status;
import com.sparta.contracts.events.AccountReactivated;
import com.sparta.contracts.events.EventTypes;
import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;
import com.sparta.platform.outbox.Outbox;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * Inspect and accept an invite link (ACC-15, FR-VM-03; also the Super Admin's first set-up, ACC-21). Public: the
 * token is the only proof, so the gateway limits both to 10 a minute per IP (GW-03).
 *
 * <ul>
 *   <li>The token: outside the contract's 20 to 200 characters → FIELD_INVALID token; any other text that is not 43
 *       base64url characters can never match a link → INVITE_NOT_FOUND, without a lookup.</li>
 *   <li>A link: unknown → INVITE_NOT_FOUND; USED → INVITE_USED; EXPIRED, past its time (CR-25), or its account no
 *       longer INVITED (suspended or removed first) → INVITE_EXPIRED: nothing more about the account is shown.</li>
 *   <li>Accept: the password by FR-SU-04 (FIELD_INVALID password, PASSWORD_MISMATCH passwordConfirm; the link stays
 *       usable). One transaction with the link locked (FOR UPDATE, so of two accepts at once the second sees USED):
 *       link USED, the password, INVITED → ACTIVE, account.reactivated (the copies leave INVITED; not for the Super
 *       Admin, whom no service copies: ACC-21, decision D105 a). Then a session without Remember me and 200
 *       AuthTokens, the Super Admin's only one (FR-LI-07); a vendor's home is CONTENT_RIGHTS until ACC-22.</li>
 * </ul>
 * Neither the token, its hash, the password nor the email is ever logged.
 */
@Service
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class InviteService {

    static final int TOKEN_MIN = 20;
    static final int TOKEN_MAX = 200;

    private static final Logger log = LoggerFactory.getLogger(InviteService.class);

    /**
     * InviteInfo of account-api.yaml: what the set-password page shows. The email is masked.
     *
     * @param vendorName the channel name; null for the Super Admin's own link
     * @param expiresAt  until when the link works, ISO-8601
     */
    public record InviteInfo(Role role, String vendorName, String emailMasked, String expiresAt) {
    }

    private final VendorInvites invites;
    private final UserRepository users;
    private final SignupRules rules;
    private final PasswordHasher hasher;
    private final SessionService sessions;
    private final Outbox outbox;
    private final TransactionTemplate transaction;
    private final MeterRegistry meters;
    private final Clock clock;

    public InviteService(VendorInvites invites, UserRepository users, SignupRules rules, PasswordHasher hasher,
            SessionService sessions, Outbox outbox, TransactionTemplate transaction, MeterRegistry meters,
            ObjectProvider<Clock> clock) {
        this.invites = invites;
        this.users = users;
        this.rules = rules;
        this.hasher = hasher;
        this.sessions = sessions;
        this.outbox = outbox;
        this.transaction = transaction;
        this.meters = meters;
        this.clock = clock.getIfAvailable(Clock::systemUTC);
    }

    /** Before the form is shown: who the link is for, and until when. */
    public InviteInfo inspect(String token) {
        String hash = hashOf(token);
        Invite invite = invites.find(hash).orElseThrow(() -> new SpartaException(ErrorCode.INVITE_NOT_FOUND));
        User user = usable(invite, users.findById(invite.userId()));
        return new InviteInfo(user.getRole(), user.getVendorName(), EmailMask.mask(user.getEmail()),
                invite.expiresAt().toString());
    }

    /** The first password, and logged in. */
    public AuthTokens accept(String token, String password, String passwordConfirm) {
        String hash = hashOf(token);   // the token first: a wrong link is told before the password rules
        rules.checkPassword(password, passwordConfirm);
        String passwordHash = hasher.hash(password);   // slow on purpose (Argon2id): before the row lock is taken
        UUID userId = transaction.execute(tx -> {
            Invite invite = invites.lock(hash).orElseThrow(() -> new SpartaException(ErrorCode.INVITE_NOT_FOUND));
            User user = usable(invite, users.findById(invite.userId()));
            invites.markUsed(invite.id());
            long version = users.acceptInvite(user.getId(), passwordHash)
                    .orElseThrow(() -> expired());   // changed since the read: the link is undone with it
            if (user.getRole() != Role.SUPER_ADMIN) {   // no copy of the Super Admin anywhere (ACC-21)
                outbox.add(EventTypes.ACCOUNT_REACTIVATED, user.getId(), version,
                        new AccountReactivated(user.getId(), AccountReactivated.Role.valueOf(user.getRole().name())));
            }
            return user.getId();
        });
        User user = users.findById(userId).orElseThrow();
        meters.counter(VendorService.METRIC, "result", "accepted").increment();
        log.atInfo().addKeyValue("event", "invite.accepted").addKeyValue("userId", userId)
                .addKeyValue("role", user.getRole()).log("invite.accepted");
        Tokens tokens = sessions.create(userId, user.getRole(), false);
        return AuthTokens.of(tokens, user);
    }

    /** The token's stored form, or why there is none. */
    private static String hashOf(String token) {
        if (token == null || token.length() < TOKEN_MIN || token.length() > TOKEN_MAX) {
            throw new SpartaException(ErrorCode.FIELD_INVALID, "token");
        }
        if (!RefreshTokens.isWellFormed(token)) {
            throw new SpartaException(ErrorCode.INVITE_NOT_FOUND);
        }
        return RefreshTokens.hash(token);
    }

    /** The link's account, when the link still works for it. */
    private User usable(Invite invite, Optional<User> account) {
        if (invite.status() == Status.USED) {
            throw new SpartaException(ErrorCode.INVITE_USED);
        }
        if (!invite.usableAt(clock.instant()) || account.isEmpty()
                || account.get().getStatus() != UserStatus.INVITED) {
            throw expired();
        }
        return account.get();
    }

    private SpartaException expired() {
        meters.counter(VendorService.METRIC, "result", "expired").increment();
        return new SpartaException(ErrorCode.INVITE_EXPIRED);
    }
}
