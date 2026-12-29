package com.sparta.account.vendor;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import com.google.protobuf.Timestamp;
import com.sparta.account.admin.AccountStatusService;
import com.sparta.account.admin.ActionLog;
import com.sparta.account.admin.ActionLog.Action;
import com.sparta.account.admin.AdminListService;
import com.sparta.account.grpc.Callers.Caller;
import com.sparta.account.jwt.Role;
import com.sparta.account.session.RefreshTokens;
import com.sparta.account.session.SessionService;
import com.sparta.account.signup.AccountCreator;
import com.sparta.account.signup.CodeEmail;
import com.sparta.account.signup.SignupRules;
import com.sparta.account.user.User;
import com.sparta.account.user.UserRepository;
import com.sparta.account.user.UserStatus;
import com.sparta.contracts.account.v1.AccountStatus;
import com.sparta.contracts.account.v1.InviteStatus;
import com.sparta.contracts.account.v1.Vendor;
import com.sparta.contracts.events.AccountCreated;
import com.sparta.contracts.events.AccountRemoved;
import com.sparta.contracts.events.AccountRenamed;
import com.sparta.contracts.events.EventTypes;
import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;
import com.sparta.platform.core.id.Ids;
import com.sparta.platform.outbox.Outbox;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * Create a vendor and (re)send their set-password link (ACC-15, FR-VM-03, FR-VM-10, CR-12), rename them (ACC-16,
 * FR-VM-04, decision D65 a) and remove them (ACC-17, FR-VM-07, CR-10). The caller is the Super Admin (checked by the
 * gRPC method; CreateVendor's idempotency too, decision D58 a).
 *
 * <ol>
 *   <li>Create: the channel name trimmed, 2 to 50 characters, no control characters; the email by FR-SU-03, kept in
 *       lower case. One transaction: the user (VENDOR, INVITED, no password), a SENT link, the action_log row and
 *       account.created. A name taken ignoring capital letters (removed vendors too) is VENDOR_NAME_TAKEN, a taken
 *       email EMAIL_ALREADY_REGISTERED: the unique indexes decide, so two creates at once can't both win.</li>
 *   <li>Resend: only while INVITED (else INVALID_STATE); every SENT link expires, a new one is made and logged.</li>
 *   <li>After the commit the email goes out at once (decision D59 a: SES directly, never through the outbox). If it
 *       fails, the link expires at once and the reply is EMAIL_UNAVAILABLE with details.vendorId: the vendor exists,
 *       and the admin resends (AC-3).</li>
 *   <li>Rename: the create's name rule; a VENDOR not REMOVED (else NOT_FOUND). The same name (only surrounding spaces
 *       ignored: a new case is a rename) → changed false, nothing written (AC-5). Else one transaction: the name,
 *       version + 1, action_log RENAME_VENDOR {oldName, newName} and account.renamed, which every copy of the name
 *       follows within a minute (PLT-06; Video also clears its home feed key). A taken name is VENDOR_NAME_TAKEN.</li>
 *   <li>Remove: the typed name, trimmed, must equal the channel name exactly (capital letters too), else
 *       NAME_CONFIRMATION_MISMATCH. One transaction with the row locked (decision D66 a), so a rename at the same
 *       moment either went first (the typed name is now wrong) or waits and finds REMOVED: the tombstone (REMOVED, no
 *       password; the email and name stay reserved), every SENT link EXPIRED, action_log REMOVE_VENDOR and
 *       account.removed, on which Video, Engagement and Notification delete the vendor's things. Then every session
 *       ends. Already REMOVED → changed false, nothing written. Cannot be undone.</li>
 * </ol>
 * The link is {@code <vendor-invite.link-url>#token=<43 characters>}: only the token's SHA-256 is stored, and neither
 * the token, the link nor the email is ever logged.
 */
@Service
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class VendorService {

    /** account_vendor_invites_total{result=sent|email_failed|accepted|expired}. */
    static final String METRIC = "account.vendor.invites";

    /** A typed name longer than any channel name can't match (decision D67 a): no compare, MISMATCH. */
    static final int TYPED_NAME_MAX = 50;

    private static final Logger log = LoggerFactory.getLogger(VendorService.class);

    private final UserRepository users;
    private final AdminListService lists;
    private final SessionService sessions;
    private final VendorInvites invites;
    private final ActionLog actions;
    private final Outbox outbox;
    private final TransactionTemplate transaction;
    private final RefreshTokens tokens;
    private final CodeEmail email;
    private final MeterRegistry meters;
    private final Clock clock;
    private final int nameMin;
    private final int nameMax;
    private final int ttlHours;
    private final String linkUrl;

    public VendorService(UserRepository users, AdminListService lists, SessionService sessions, VendorInvites invites,
            ActionLog actions, Outbox outbox, TransactionTemplate transaction, RefreshTokens tokens, CodeEmail email,
            AccountVendorProperties settings, MeterRegistry meters, ObjectProvider<Clock> clock) {
        this.users = users;
        this.lists = lists;
        this.sessions = sessions;
        this.invites = invites;
        this.actions = actions;
        this.outbox = outbox;
        this.transaction = transaction;
        this.tokens = tokens;
        this.email = email;
        this.meters = meters;
        this.clock = clock.getIfAvailable(Clock::systemUTC);
        this.nameMin = settings.vendorName().minLength();
        this.nameMax = settings.vendorName().maxLength();
        this.ttlHours = settings.vendorInvite().ttlHours();
        this.linkUrl = settings.vendorInvite().linkUrl();
    }

    /** CreateVendor: the new INVITED vendor with their link SENT. */
    public Vendor create(Caller admin, String vendorNameText, String emailText) {
        String vendorName = channelName(vendorNameText, "vendorName");
        String address = emailText == null ? "" : emailText.strip().toLowerCase(Locale.ROOT);
        if (!SignupRules.validEmail(address)) {
            throw new SpartaException(ErrorCode.FIELD_INVALID, "email");
        }
        UUID id = Ids.newId();
        String token = tokens.newToken();
        UUID inviteId;
        try {
            inviteId = transaction.execute(tx -> {
                User user = users.saveAndFlush(User.vendor(id, vendorName, address));
                UUID invite = invites.add(id, RefreshTokens.hash(token), expiresAt());
                actions.add(admin.userId(), id, Role.VENDOR, Action.CREATE_VENDOR, null);
                outbox.add(EventTypes.ACCOUNT_CREATED, id, user.getVersion(), new AccountCreated(id, null, null, null,
                        vendorName, AccountCreated.Role.VENDOR));
                return invite;
            });
        } catch (DataIntegrityViolationException e) {
            ErrorCode clash = AccountCreator.clash(e).orElseThrow(() -> e);
            throw new SpartaException(clash, clash == ErrorCode.VENDOR_NAME_TAKEN ? "vendorName" : "email");
        }
        log.atInfo().addKeyValue("event", "vendor.created").addKeyValue("actorId", admin.userId())
                .addKeyValue("vendorId", id).log("vendor.created");
        send(id, inviteId, address, vendorName, token);
        return vendor(users.findById(id).orElseThrow());
    }

    /** RenameVendor: the vendor as the Vendors page shows them, with changed (D63 a). */
    public Vendor rename(Caller admin, String accountId, String newNameText) {
        String newName = channelName(newNameText, "newName");
        UUID id = idOf(accountId);
        User user = users.findById(id).filter(u -> u.getRole() == Role.VENDOR && u.getStatus() != UserStatus.REMOVED)
                .orElseThrow(() -> new SpartaException(ErrorCode.NOT_FOUND));
        String oldName = user.getVendorName();
        boolean changed = !newName.equals(oldName);
        if (changed) {
            try {
                transaction.executeWithoutResult(tx -> {
                    long version = users.renameVendor(id, newName)
                            .orElseThrow(() -> new SpartaException(ErrorCode.NOT_FOUND));   // removed meanwhile
                    actions.add(admin.userId(), id, Role.VENDOR, Action.RENAME_VENDOR, null,
                            Map.of("oldName", oldName, "newName", newName));
                    outbox.add(EventTypes.ACCOUNT_RENAMED, id, version, new AccountRenamed(id, null, null, null,
                            newName, AccountRenamed.Role.VENDOR));
                });
            } catch (DataIntegrityViolationException e) {
                if (AccountCreator.clash(e).orElse(null) == ErrorCode.VENDOR_NAME_TAKEN) {
                    throw new SpartaException(ErrorCode.VENDOR_NAME_TAKEN, "newName");
                }
                throw e;
            }
            meters.counter(AccountStatusService.METRIC, "action", "rename").increment();
        }
        log.atInfo().addKeyValue("event", "vendor.renamed").addKeyValue("actorId", admin.userId())
                .addKeyValue("vendorId", id).addKeyValue("changed", changed).log("vendor.renamed");
        return lists.vendor(id).toBuilder().setChanged(changed).build();
    }

    /** RemoveVendor: the vendor as the Vendors page shows them (status REMOVED), with changed (D69). */
    public Vendor remove(Caller admin, String accountId, String typedNameText) {
        UUID id = idOf(accountId);
        String typed = typedNameText == null ? "" : typedNameText.strip();
        boolean changed = Boolean.TRUE.equals(transaction.execute(tx -> {
            User user = users.lockById(id).filter(u -> u.getRole() == Role.VENDOR)
                    .orElseThrow(() -> new SpartaException(ErrorCode.NOT_FOUND));
            if (user.getStatus() == UserStatus.REMOVED) {
                return false;   // a repeat (FR-VM-10)
            }
            if (typed.codePointCount(0, typed.length()) > TYPED_NAME_MAX || !typed.equals(user.getVendorName())) {
                throw new SpartaException(ErrorCode.NAME_CONFIRMATION_MISMATCH, "typedName");
            }
            long version = users.removeVendor(id).orElseThrow(() -> new SpartaException(ErrorCode.NOT_FOUND));
            invites.expireSent(id);
            actions.add(admin.userId(), id, Role.VENDOR, Action.REMOVE_VENDOR, null);
            outbox.add(EventTypes.ACCOUNT_REMOVED, id, version, new AccountRemoved(id, Role.VENDOR.name()));
            return true;
        }));
        if (changed) {
            sessions.endAllOrLog(id);
            meters.counter(AccountStatusService.METRIC, "action", "remove").increment();
        }
        log.atInfo().addKeyValue("event", "vendor.removed").addKeyValue("actorId", admin.userId())
                .addKeyValue("vendorId", id).addKeyValue("changed", changed).log("vendor.removed");
        return lists.vendor(id).toBuilder().setChanged(changed).build();
    }

    private static UUID idOf(String accountId) {
        try {
            return UUID.fromString(accountId);
        } catch (IllegalArgumentException e) {
            throw new SpartaException(ErrorCode.FIELD_INVALID, "accountId");
        }
    }

    /** A channel name as typed: trimmed, 2 to 50 characters (FR-VM-03), no control characters; else FIELD_INVALID. */
    private String channelName(String text, String field) {
        String name = text == null ? "" : text.strip();
        int length = name.codePointCount(0, name.length());
        if (length < nameMin || length > nameMax || name.codePoints().anyMatch(Character::isISOControl)) {
            throw new SpartaException(ErrorCode.FIELD_INVALID, field);
        }
        return name;
    }

    /** ResendVendorInvite: a new link; the old ones stop working (AC-6). */
    public Vendor resend(Caller admin, String vendorId) {
        UUID id;
        try {
            id = UUID.fromString(vendorId);
        } catch (IllegalArgumentException e) {
            throw new SpartaException(ErrorCode.FIELD_INVALID, "id");
        }
        User user = users.findById(id).filter(u -> u.getRole() == Role.VENDOR && u.getStatus() != UserStatus.REMOVED)
                .orElseThrow(() -> new SpartaException(ErrorCode.NOT_FOUND));
        if (user.getStatus() != UserStatus.INVITED) {
            throw new SpartaException(ErrorCode.INVALID_STATE);   // the password is set already
        }
        String token = tokens.newToken();
        UUID inviteId = transaction.execute(tx -> {
            invites.expireSent(id);
            UUID invite = invites.add(id, RefreshTokens.hash(token), expiresAt());
            actions.add(admin.userId(), id, Role.VENDOR, Action.RESEND_INVITE, null);
            return invite;
        });
        log.atInfo().addKeyValue("event", "vendor.invite_resent").addKeyValue("actorId", admin.userId())
                .addKeyValue("vendorId", id).log("vendor.invite_resent");
        send(id, inviteId, user.getEmail(), user.getVendorName(), token);
        return vendor(user);
    }

    private Instant expiresAt() {
        return clock.instant().truncatedTo(ChronoUnit.MILLIS).plus(Duration.ofHours(ttlHours));
    }

    /** The email now; if SES can't take it, the link stops working and the admin is told to resend (AC-3). */
    private void send(UUID vendorId, UUID inviteId, String to, String vendorName, String token) {
        Optional<String> failure = email.sendInvite(to, vendorName, linkUrl + "#token=" + token, ttlHours);
        if (failure.isEmpty()) {
            meters.counter(METRIC, "result", "sent").increment();
            return;
        }
        invites.expire(inviteId);
        meters.counter(METRIC, "result", "email_failed").increment();
        log.atWarn().addKeyValue("event", "vendor.invite_email_failed").addKeyValue("vendorId", vendorId)
                .addKeyValue("reason", failure.get()).log("vendor.invite_email_failed");
        throw new SpartaException(ErrorCode.EMAIL_UNAVAILABLE, null, Map.of("vendorId", vendorId.toString()));
    }

    /** The Vendors page row of a vendor whose link was just sent (CR-25). */
    private static Vendor vendor(User user) {
        Instant created = user.getCreatedAt();
        return Vendor.newBuilder().setId(user.getId().toString()).setVendorName(user.getVendorName())
                .setEmail(user.getEmail()).setStatus(AccountStatus.valueOf(user.getStatus().name()))
                .setCreatedAt(Timestamp.newBuilder().setSeconds(created.getEpochSecond()).setNanos(created.getNano()))
                .setInviteStatus(InviteStatus.SENT).build();
    }
}
