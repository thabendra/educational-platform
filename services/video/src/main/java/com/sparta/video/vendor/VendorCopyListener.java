package com.sparta.video.vendor;

import static com.sparta.video.vendor.VendorCopy.NAME;
import static com.sparta.video.vendor.VendorCopy.RIGHTS;
import static com.sparta.video.vendor.VendorCopy.STATUS;
import static com.sparta.video.vendor.VendorCopy.VENDOR_COPY;
import static com.sparta.video.vendor.VendorCopy.version;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;

import com.sparta.contracts.events.AccountContentRightsAccepted;
import com.sparta.contracts.events.AccountCreated;
import com.sparta.contracts.events.AccountReactivated;
import com.sparta.contracts.events.AccountRemoved;
import com.sparta.contracts.events.AccountRenamed;
import com.sparta.contracts.events.AccountSuspended;
import com.sparta.contracts.events.Envelope;
import com.sparta.platform.copy.Copies;
import com.sparta.platform.listener.SpartaListener;

/**
 * Keeps {@link VendorCopy} current from Account's events on sparta-video--account-events (VID-01, §8.8, PLT-06).
 *
 * <p>Each event writes only the groups it carries, with its aggregateVersion (plus 1, {@link VendorCopy#version}), so a late or repeated one changes nothing
 * (decision D119 a):
 * <pre>
 * account.created                 name (vendorName) + status INVITED (Account creates every vendor INVITED, ACC-15)
 * account.renamed                 name                              → {@link VendorSignals.Renamed}
 * account.suspended               status SUSPENDED                  → {@link VendorSignals.Suspended}
 * account.reactivated             status ACTIVE (also the vendor's first accept, INVITED → ACTIVE)
 * account.removed                 status DELETED (the row and name stay) → {@link VendorSignals.Removed}
 * account.content_rights_accepted rights true (vendors only send it)
 * </pre>
 * A customer's or the Super Admin's event is handled by doing nothing: Video copies vendors only. No dedupe: the
 * version check is enough (PLT-05). The base runs each handler in its transaction; a signal listener that throws
 * before the commit rolls the copy back too, and the event comes again.
 */
@Component
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
class VendorCopyListener {

    static final String QUEUE = "sparta-video--account-events";
    static final String INVITED = "INVITED";

    private final Copies copies;
    private final ApplicationEventPublisher signals;

    VendorCopyListener(Copies copies, ApplicationEventPublisher signals) {
        this.copies = copies;
        this.signals = signals;
    }

    @SpartaListener(queue = QUEUE, type = "account.created", dedupe = false)
    void onCreated(Envelope<AccountCreated> envelope) {
        AccountCreated payload = envelope.payload();
        if (payload.role() != AccountCreated.Role.VENDOR) {
            return;
        }
        UUID vendor = payload.userId();
        copies.apply(VENDOR_COPY, NAME, vendor, nullable("channel_name", payload.vendorName()),
                version(envelope.aggregateVersion()), envelope.occurredAt());
        copies.apply(VENDOR_COPY, STATUS, vendor, Map.of("status", INVITED), version(envelope.aggregateVersion()),
                envelope.occurredAt());
    }

    @SpartaListener(queue = QUEUE, type = "account.renamed", dedupe = false)
    void onRenamed(Envelope<AccountRenamed> envelope) {
        AccountRenamed payload = envelope.payload();
        if (payload.role() == AccountRenamed.Role.VENDOR
                && copies.apply(VENDOR_COPY, NAME, payload.userId(), nullable("channel_name", payload.vendorName()),
                        version(envelope.aggregateVersion()), envelope.occurredAt())) {
            signals.publishEvent(new VendorSignals.Renamed(payload.userId()));
        }
    }

    @SpartaListener(queue = QUEUE, type = "account.suspended", dedupe = false)
    void onSuspended(Envelope<AccountSuspended> envelope) {
        AccountSuspended payload = envelope.payload();
        if (payload.role() == AccountSuspended.Role.VENDOR
                && copies.apply(VENDOR_COPY, STATUS, payload.userId(), Map.of("status", "SUSPENDED"),
                        version(envelope.aggregateVersion()), envelope.occurredAt())) {
            signals.publishEvent(new VendorSignals.Suspended(payload.userId()));
        }
    }

    @SpartaListener(queue = QUEUE, type = "account.reactivated", dedupe = false)
    void onReactivated(Envelope<AccountReactivated> envelope) {
        AccountReactivated payload = envelope.payload();
        if (payload.role() == AccountReactivated.Role.VENDOR) {
            copies.apply(VENDOR_COPY, STATUS, payload.userId(), Map.of("status", "ACTIVE"),
                    version(envelope.aggregateVersion()), envelope.occurredAt());
        }
    }

    @SpartaListener(queue = QUEUE, type = "account.removed", dedupe = false)
    void onRemoved(Envelope<AccountRemoved> envelope) {
        AccountRemoved payload = envelope.payload();
        if ("VENDOR".equals(payload.role())
                && copies.markDeleted(VENDOR_COPY, STATUS, payload.userId(), version(envelope.aggregateVersion()),
                        envelope.occurredAt())) {
            signals.publishEvent(new VendorSignals.Removed(payload.userId()));
        }
    }

    @SpartaListener(queue = QUEUE, type = "account.content_rights_accepted", dedupe = false)
    void onContentRightsAccepted(Envelope<AccountContentRightsAccepted> envelope) {
        AccountContentRightsAccepted payload = envelope.payload();
        copies.apply(VENDOR_COPY, RIGHTS, payload.userId(), Map.of("rights_accepted", true),
                version(envelope.aggregateVersion()), envelope.occurredAt());
    }

    /** Map.of refuses null; a vendor's name is always set, but the copy takes the event as it is. */
    private static Map<String, Object> nullable(String column, Object value) {
        Map<String, Object> values = new HashMap<>();
        values.put(column, value);
        return values;
    }
}
