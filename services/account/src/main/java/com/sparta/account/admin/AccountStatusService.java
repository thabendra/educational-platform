package com.sparta.account.admin;

import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import com.sparta.account.admin.ActionLog.Action;
import com.sparta.account.grpc.Callers.Caller;
import com.sparta.account.jwt.Role;
import com.sparta.account.session.SessionService;
import com.sparta.account.user.NoticeEmail;
import com.sparta.account.user.User;
import com.sparta.account.user.UserRepository;
import com.sparta.account.user.UserStatus;
import com.sparta.contracts.account.v1.Customer;
import com.sparta.contracts.account.v1.Vendor;
import com.sparta.contracts.events.AccountReactivated;
import com.sparta.contracts.events.AccountSuspended;
import com.sparta.contracts.events.EventTypes;
import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;
import com.sparta.platform.outbox.Outbox;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * Suspend and reactivate a customer (ACC-14, §5.6 flow 6, FR-CM-04 to FR-CM-09, FR-LI-11, NFR-SE-20) or a vendor
 * (ACC-16, FR-VM-05, FR-VM-06, FR-VM-10). The caller is the Super Admin (checked by the gRPC method).
 *
 * <ol>
 *   <li>expected_role: CUSTOMER or VENDOR; any other → NOT_FOUND, so the Super Admin never suspends themself. The
 *       reason is trimmed and 1 to reason-max-length characters.</li>
 *   <li>One transaction: the conditional update (suspend from ACTIVE, or INVITED for a vendor who hasn't set a
 *       password, keeping that status; reactivate from SUSPENDED back to it; only for the expected role); when it
 *       changed the row, the action_log row, the email row and the event with that role.</li>
 *   <li>Nothing changed: no account, another role or REMOVED → NOT_FOUND; already in that state (SUSPENDED, or ACTIVE
 *       or INVITED for reactivate) → changed false, and nothing is written (FR-CM-09, FR-VM-10: a double click gives
 *       one log row, one email, one event).</li>
 *   <li>After a real suspension: every session ends, tried 3 times (decision D54 a). If Redis still fails, an ERROR
 *       log, and the reply stays the success: refresh refuses a SUSPENDED user anyway, so access ends within 60 s.</li>
 * </ol>
 * The reason is private (the Super Admin's only): stored, never logged, never in the email.
 */
@Service
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class AccountStatusService {

    /** account_admin_actions_total{action=suspend|reactivate|rename}: real changes only (rename: ACC-16). */
    public static final String METRIC = "account.admin.actions";

    static final String SUSPENDED_EMAIL = "email:account_suspended";
    static final String REACTIVATED_EMAIL = "email:account_reactivated";

    /** The waits before the second and third try of ending the sessions. */
    static final long[] END_SESSIONS_BACKOFF_MS = {100, 200};

    private static final Logger log = LoggerFactory.getLogger(AccountStatusService.class);

    /**
     * The account after the call, and whether this call changed it.
     *
     * @param customer the customer, or null for a vendor
     * @param vendor   the vendor with the CR-25 fields (the reason and the time while SUSPENDED), or null for a customer
     */
    public record StatusChange(Customer customer, Vendor vendor, boolean changed) {
    }

    private final UserRepository users;
    private final ActionLog actions;
    private final Outbox outbox;
    private final TransactionTemplate transaction;
    private final SessionService sessions;
    private final AdminListService lists;
    private final MeterRegistry meters;
    private final int reasonMax;

    public AccountStatusService(UserRepository users, ActionLog actions, Outbox outbox, TransactionTemplate transaction,
            SessionService sessions, AdminListService lists, AccountAdminProperties settings, MeterRegistry meters) {
        this.users = users;
        this.actions = actions;
        this.outbox = outbox;
        this.transaction = transaction;
        this.sessions = sessions;
        this.lists = lists;
        this.meters = meters;
        this.reasonMax = settings.suspension().reasonMaxLength();
    }

    public StatusChange suspend(Caller admin, String accountId, String reasonText, Role expectedRole) {
        customerOrVendor(expectedRole);
        String reason = reasonText == null ? "" : reasonText.strip();
        if (reason.isEmpty() || reason.codePointCount(0, reason.length()) > reasonMax) {
            throw new SpartaException(ErrorCode.FIELD_INVALID, "reason");
        }
        UUID id = idOf(accountId);
        User user = users.findById(id).orElseThrow(() -> new SpartaException(ErrorCode.NOT_FOUND));
        boolean changed = Boolean.TRUE.equals(transaction.execute(tx -> users.suspend(id, expectedRole.name(), reason)
                .map(version -> {
                    actions.add(admin.userId(), id, expectedRole, Action.SUSPEND, reason);
                    outbox.add(SUSPENDED_EMAIL, "account.suspended_email", 1, id, version, NoticeEmail.to(user));
                    outbox.add(EventTypes.ACCOUNT_SUSPENDED, id, version,
                            new AccountSuspended(id, AccountSuspended.Role.valueOf(expectedRole.name())));
                    return true;
                })
                .orElse(false)));
        if (changed) {
            endSessions(id);
        } else {
            alreadyOrNotFound(id, expectedRole, Set.of(UserStatus.SUSPENDED));
        }
        return done(admin, id, expectedRole, "suspend", "account.suspended", changed);
    }

    /**
     * The mirror of suspend, from SUSPENDED back to ACTIVE (or INVITED: the vendor's invite link works again); no
     * session work: the user logs in again (FR-CM-05).
     */
    public StatusChange reactivate(Caller admin, String accountId, Role expectedRole) {
        customerOrVendor(expectedRole);
        UUID id = idOf(accountId);
        User user = users.findById(id).orElseThrow(() -> new SpartaException(ErrorCode.NOT_FOUND));
        boolean changed = Boolean.TRUE.equals(transaction.execute(tx -> users.reactivate(id, expectedRole.name())
                .map(version -> {
                    actions.add(admin.userId(), id, expectedRole, Action.REACTIVATE, null);
                    outbox.add(REACTIVATED_EMAIL, "account.reactivated_email", 1, id, version, NoticeEmail.to(user));
                    outbox.add(EventTypes.ACCOUNT_REACTIVATED, id, version,
                            new AccountReactivated(id, AccountReactivated.Role.valueOf(expectedRole.name())));
                    return true;
                })
                .orElse(false)));
        if (!changed) {
            alreadyOrNotFound(id, expectedRole, Set.of(UserStatus.ACTIVE, UserStatus.INVITED));
        }
        return done(admin, id, expectedRole, "reactivate", "account.reactivated", changed);
    }

    private static void customerOrVendor(Role expectedRole) {
        if (expectedRole != Role.CUSTOMER && expectedRole != Role.VENDOR) {
            throw new SpartaException(ErrorCode.NOT_FOUND);
        }
    }

    private static UUID idOf(String accountId) {
        try {
            return UUID.fromString(accountId);
        } catch (IllegalArgumentException e) {
            throw new SpartaException(ErrorCode.FIELD_INVALID, "accountId");
        }
    }

    /** Nothing changed: the account already in the wanted state is a quiet repeat; anything else is NOT_FOUND. */
    private void alreadyOrNotFound(UUID id, Role expectedRole, Set<UserStatus> wanted) {
        Optional<User> now = users.findById(id);
        if (now.isEmpty() || now.get().getRole() != expectedRole || !wanted.contains(now.get().getStatus())) {
            throw new SpartaException(ErrorCode.NOT_FOUND);
        }
    }

    /** Every session ends now: the last access token dies within 60 s (FR-LI-11), whatever happens to the events. */
    private void endSessions(UUID id) {
        for (int attempt = 0; ; attempt++) {
            try {
                sessions.endAll(id);
                return;
            } catch (RuntimeException e) {
                if (attempt == END_SESSIONS_BACKOFF_MS.length) {
                    log.atError().addKeyValue("event", "account.sessions_not_ended").addKeyValue("userId", id)
                            .addKeyValue("error", e.getClass().getSimpleName()).log("account.sessions_not_ended");
                    return;   // refresh refuses a SUSPENDED user (ACC-02): the 1-minute rule still holds
                }
                pause(END_SESSIONS_BACKOFF_MS[attempt]);
            }
        }
    }

    private static void pause(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private StatusChange done(Caller admin, UUID id, Role role, String action, String event, boolean changed) {
        if (changed) {
            meters.counter(METRIC, "action", action).increment();
        }
        log.atInfo().addKeyValue("event", event).addKeyValue("actorId", admin.userId()).addKeyValue("targetId", id)
                .addKeyValue("role", role).addKeyValue("changed", changed).log(event);
        return role == Role.VENDOR ? new StatusChange(null, lists.vendor(id), changed)
                : new StatusChange(lists.customer(id.toString()), null, changed);
    }
}
