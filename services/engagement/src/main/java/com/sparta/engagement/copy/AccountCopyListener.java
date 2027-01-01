package com.sparta.engagement.copy;

import static com.sparta.engagement.copy.EngagementCopies.ACTIVE;
import static com.sparta.engagement.copy.EngagementCopies.CHANNEL;
import static com.sparta.engagement.copy.EngagementCopies.PROFILE;
import static com.sparta.engagement.copy.EngagementCopies.STATUS;
import static com.sparta.engagement.copy.EngagementCopies.SUSPENDED;
import static com.sparta.engagement.copy.EngagementCopies.USER_COPY;
import static com.sparta.engagement.copy.EngagementCopies.VIDEO_COPY;
import static com.sparta.engagement.copy.EngagementCopies.version;

import java.util.HashMap;
import java.util.Map;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import com.sparta.contracts.events.AccountCreated;
import com.sparta.contracts.events.AccountReactivated;
import com.sparta.contracts.events.AccountRemoved;
import com.sparta.contracts.events.AccountRenamed;
import com.sparta.contracts.events.AccountSuspended;
import com.sparta.contracts.events.Envelope;
import com.sparta.platform.copy.Copies;
import com.sparta.platform.listener.SpartaListener;

/**
 * Keeps user_copy current from Account's events on sparta-engagement--account-events (ENG-01, §8.9, PLT-06), for
 * every role (D201 a):
 * <pre>
 * account.created      profile + status ACTIVE (an invited vendor counts as active here)
 * account.renamed      profile; a vendor's new name also reaches every video_copy row of theirs (Flow 17)
 * account.suspended    status SUSPENDED
 * account.reactivated  status ACTIVE
 * account.removed      status DELETED (the row and names stay)
 * </pre>
 * Each group at Account's version plus 1, WHERE the copy's is older, so a late or repeated event changes nothing. No
 * dedupe: the version check is enough (PLT-05). The base runs each handler in its transaction, the rename's two
 * writes together. account.content_rights_accepted doesn't reach this queue (its filter).
 */
@Component
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
class AccountCopyListener {

    static final String QUEUE = "sparta-engagement--account-events";

    private final Copies copies;

    AccountCopyListener(Copies copies) {
        this.copies = copies;
    }

    @SpartaListener(queue = QUEUE, type = "account.created", dedupe = false)
    void onCreated(Envelope<AccountCreated> envelope) {
        AccountCreated payload = envelope.payload();
        long version = version(envelope.aggregateVersion());
        copies.apply(USER_COPY, PROFILE, payload.userId(), profile(role(payload.role()), payload.username(),
                payload.firstName(), payload.lastName(), payload.vendorName()), version, envelope.occurredAt());
        copies.apply(USER_COPY, STATUS, payload.userId(), Map.of("status", ACTIVE), version, envelope.occurredAt());
    }

    @SpartaListener(queue = QUEUE, type = "account.renamed", dedupe = false)
    void onRenamed(Envelope<AccountRenamed> envelope) {
        AccountRenamed payload = envelope.payload();
        long version = version(envelope.aggregateVersion());
        copies.apply(USER_COPY, PROFILE, payload.userId(), profile(role(payload.role()), payload.username(),
                payload.firstName(), payload.lastName(), payload.vendorName()), version, envelope.occurredAt());
        if (payload.role() == AccountRenamed.Role.VENDOR) {
            copies.applyByColumn(VIDEO_COPY, CHANNEL, "vendor_id", payload.userId(),
                    nullable("channel_name", payload.vendorName()), version, envelope.occurredAt());
        }
    }

    @SpartaListener(queue = QUEUE, type = "account.suspended", dedupe = false)
    void onSuspended(Envelope<AccountSuspended> envelope) {
        copies.apply(USER_COPY, STATUS, envelope.payload().userId(), Map.of("status", SUSPENDED),
                version(envelope.aggregateVersion()), envelope.occurredAt());
    }

    @SpartaListener(queue = QUEUE, type = "account.reactivated", dedupe = false)
    void onReactivated(Envelope<AccountReactivated> envelope) {
        copies.apply(USER_COPY, STATUS, envelope.payload().userId(), Map.of("status", ACTIVE),
                version(envelope.aggregateVersion()), envelope.occurredAt());
    }

    @SpartaListener(queue = QUEUE, type = "account.removed", dedupe = false)
    void onRemoved(Envelope<AccountRemoved> envelope) {
        copies.markDeleted(USER_COPY, STATUS, envelope.payload().userId(), version(envelope.aggregateVersion()),
                envelope.occurredAt());
    }

    /** The profile group, whole: every column, null where the event has none (a vendor has no username). */
    static Map<String, Object> profile(String role, String username, String firstName, String lastName,
            String vendorName) {
        Map<String, Object> values = new HashMap<>();
        values.put("role", role);
        values.put("username", username);
        values.put("first_name", firstName);
        values.put("last_name", lastName);
        values.put("vendor_name", vendorName);
        return values;
    }

    /** The role as the table holds it; null for a role this code doesn't know yet (the check allows NULL). */
    static String role(Enum<?> role) {
        return role == null || "UNKNOWN".equals(role.name()) ? null : role.name();
    }

    static Map<String, Object> nullable(String column, Object value) {
        Map<String, Object> values = new HashMap<>();
        values.put(column, value);
        return values;
    }
}
