package com.sparta.video.upload;

import java.util.List;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import com.sparta.video.vendor.VendorSignals;

/**
 * A vendor suspended or removed during an upload (VID-06, FR-VM-08, E-5): VID-01's signals, inside the account
 * event's transaction (BEFORE_COMMIT), so the mark is saved with the copy or not at all and the event comes again.
 *
 * <ul>
 *   <li>The vendor's uploads row gets end_reason VENDOR_SUSPENDED or VENDOR_REMOVED; the next sweeper run (60 s at
 *       most) ends it, with no auto-deleted notice (the vendor can't log in anyway). A video already PREPARING has no
 *       uploads row, so it is not touched here.</li>
 *   <li>Its credential is deleted at once, so it stops working now (decision D143 a); a failure is only logged: the
 *       access check already refuses a marked row, and the sweeper deletes the credential again.</li>
 * </ul>
 */
@Component
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
class UploadVendorSignals {

    static final String SUSPENDED = "VENDOR_SUSPENDED";
    static final String REMOVED = "VENDOR_REMOVED";

    private static final Logger log = LoggerFactory.getLogger(UploadVendorSignals.class);

    private final UploadStore store;
    private final UploadCredentials credentials;

    UploadVendorSignals(UploadStore store, UploadCredentials credentials) {
        this.store = store;
        this.credentials = credentials;
    }

    @TransactionalEventListener(phase = TransactionPhase.BEFORE_COMMIT)
    void onSuspended(VendorSignals.Suspended signal) {
        end(signal.vendorId(), SUSPENDED);
    }

    @TransactionalEventListener(phase = TransactionPhase.BEFORE_COMMIT)
    void onRemoved(VendorSignals.Removed signal) {
        end(signal.vendorId(), REMOVED);
    }

    private void end(UUID vendorId, String reason) {
        List<String> hashes = store.markEndReason(vendorId, reason);
        for (String hash : hashes) {
            try {
                credentials.delete(hash);
            } catch (RuntimeException e) {
                log.atWarn().addKeyValue("event", "upload.credential_not_deleted").addKeyValue("vendorId", vendorId)
                        .log("upload.credential_not_deleted: the sweeper deletes it");
            }
        }
        if (!hashes.isEmpty()) {
            log.atInfo().addKeyValue("event", "upload.end_marked").addKeyValue("vendorId", vendorId)
                    .addKeyValue("reason", reason).log("upload.end_marked: the sweeper ends it");
        }
    }
}
