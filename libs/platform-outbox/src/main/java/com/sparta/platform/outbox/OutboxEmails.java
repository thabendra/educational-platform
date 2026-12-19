package com.sparta.platform.outbox;

import java.time.Duration;

import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.services.ses.SesClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Sends an email row through SES (PLT-04, §5.6): Account's notice emails that nobody waits for (suspended,
 * reactivated, password changed). The row's destination {@code email:<template>} names the SES template; its
 * payload is {@code {"to": "...", "templateData": {...}}}. The template texts belong to the Account specs.
 *
 * <p>The address is private (NFR-PR-01): it never goes into a reason, a log or last_error. SES's own messages can
 * quote it, so only SES's error code is kept.
 */
class OutboxEmails {

    /** The setting with the sender address (SPARTA_EMAIL_FROM); only services that send emails need it. */
    static final String FROM_SETTING = "sparta.email.from";

    private final SesClient ses;
    private final JsonMapper mapper;
    private final String from;
    private final Duration timeout;

    /**
     * @param from the verified SES sender address, or null when this service has none: its email rows are then
     *             refused with a reason that names the missing setting
     */
    OutboxEmails(SesClient ses, JsonMapper mapper, String from, Duration timeout) {
        this.ses = ses;
        this.mapper = mapper;
        this.from = from == null || from.isBlank() ? null : from;
        this.timeout = timeout;
    }

    /** Sends one email row. Returns null when SES accepted it, otherwise the reason (never the address). */
    String send(OutboxRow row, Destination destination) {
        if (from == null) {
            return "no sender address: set " + FROM_SETTING + " (SPARTA_EMAIL_FROM)";
        }
        JsonNode payload;
        try {
            payload = mapper.readTree(row.payload());
        } catch (RuntimeException e) {
            return "email payload is not JSON";
        }
        JsonNode to = payload.get("to");
        if (to == null || !to.isString() || to.asString().isBlank()) {
            return "email payload has no \"to\" address";
        }
        JsonNode data = payload.get("templateData");
        String templateData = data == null || data.isNull() ? "{}" : mapper.writeValueAsString(data);
        try {
            ses.sendTemplatedEmail(request -> request
                    .source(from)
                    .destination(d -> d.toAddresses(to.asString()))
                    .template(destination.name())
                    .templateData(templateData)
                    .overrideConfiguration(o -> o.apiCallTimeout(timeout)));
            return null;
        } catch (AwsServiceException e) {
            // SES's message may quote the address: keep only its code (e.g. TemplateDoesNotExist, Throttling).
            return "SES " + e.statusCode() + " " + (e.awsErrorDetails() == null ? "error"
                    : e.awsErrorDetails().errorCode());
        } catch (RuntimeException e) {                     // timeout, connection refused: no address in these
            return e.getClass().getSimpleName() + (e.getMessage() == null ? "" : ": " + e.getMessage());
        }
    }
}
