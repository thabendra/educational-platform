package com.sparta.video.upload;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.sparta.video.vendor.VendorSignals;

import io.restassured.response.Response;

/**
 * A vendor suspended or removed during an upload (VID-06, AC-4, D143 a): VID-01's signals, published in the account
 * event's transaction as its listener does, mark the upload and stop its credential at once.
 */
class UploadVendorSignalsTest extends UploadApiSupport {

    @Autowired
    ApplicationEventPublisher events;

    @Autowired
    PlatformTransactionManager transactions;

    record Started(UUID vendorId, UUID uploadId, String credential) {
    }

    Started started() {
        UUID vendor = vendor("ACTIVE", true);
        Response reply = start(vendor, form("Signal " + UUID.randomUUID(), "signal " + UUID.randomUUID()));
        reply.then().statusCode(201);
        return new Started(vendor, UUID.fromString(reply.path("uploadId")), reply.path("uploadCredential"));
    }

    String endReason(Started upload) {
        return sql.queryForObject("SELECT end_reason FROM uploads WHERE id = ?", String.class, upload.uploadId());
    }

    Response partUrls(Started upload) {
        return given().port(port).contentType("application/json").header("X-Upload-Token", upload.credential())
                .body(Map.of("parts", List.of(Map.of("partNumber", 1, "sizeBytes", 5 * 1024 * 1024))))
                .post("/v1/uploads/" + upload.uploadId() + "/part-urls");
    }

    @Test
    void ac4_aSuspendedVendorsUploadIsMarked_andItsCredentialStopsNow() {
        Started upload = started();
        new TransactionTemplate(transactions).executeWithoutResult(
                status -> events.publishEvent(new VendorSignals.Suspended(upload.vendorId())));

        assertThat(endReason(upload)).isEqualTo("VENDOR_SUSPENDED");
        assertThat(redis.hasKey(UploadCredentials.key(UploadCredentials.hash(upload.credential())))).isFalse();
        refused(partUrls(upload), 401, "UPLOAD_CREDENTIAL_INVALID");
        assertThat(output.getAll()).contains("upload.end_marked").doesNotContain(upload.credential());
    }

    @Test
    void aRemovedVendor_andARolledBackEvent() {
        Started removed = started();
        new TransactionTemplate(transactions).executeWithoutResult(
                status -> events.publishEvent(new VendorSignals.Removed(removed.vendorId())));
        assertThat(endReason(removed)).isEqualTo("VENDOR_REMOVED");

        Started other = started();
        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            events.publishEvent(new VendorSignals.Suspended(other.vendorId()));
            status.setRollbackOnly();   // the copy's change failed: the event comes again later
        });
        assertThat(endReason(other)).as("nothing saved without the copy").isNull();
        partUrls(other).then().statusCode(200);   // BEFORE_COMMIT listeners don't run on a rollback
    }
}
