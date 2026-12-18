package com.sparta.platform.outbox;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import com.sparta.platform.json.SpartaJsonConfiguration;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Turns a claimed row into the message the broker gets (PLT-04 §4 message_format, contracts/asyncapi/events.yaml):
 * <ul>
 *   <li>topic: the body is the Envelope {eventId, type, schemaVersion, occurredAt, aggregateId, aggregateVersion,
 *       requestId, payload};</li>
 *   <li>queue: the body is the payload only, as the channel's message defines (processVideo);</li>
 *   <li>both: the attributes type (String), schemaVersion (Number) and eventId (String), and traceparent (String)
 *       when the row has one, so listeners can filter and drop duplicates without reading the body.</li>
 * </ul>
 */
class OutboxMessages {

    /** One message, ready for SNS or SQS. */
    record Message(UUID eventId, String body, String type, int schemaVersion, String traceparent) {

        /** The attributes with their AWS data type: name → {dataType, value}. */
        Map<String, String[]> attributes() {
            Map<String, String[]> attributes = new LinkedHashMap<>();
            attributes.put("type", new String[] {"String", type});
            attributes.put("schemaVersion", new String[] {"Number", Integer.toString(schemaVersion)});
            attributes.put("eventId", new String[] {"String", eventId.toString()});
            if (traceparent != null) {
                attributes.put("traceparent", new String[] {"String", traceparent});
            }
            return attributes;
        }

        /** What counts against the broker's size limit of one batch call: the body and every attribute. */
        int size() {
            int size = body.getBytes(StandardCharsets.UTF_8).length;
            for (var attribute : attributes().entrySet()) {
                size += attribute.getKey().length() + attribute.getValue()[0].length()
                        + attribute.getValue()[1].getBytes(StandardCharsets.UTF_8).length;
            }
            return size;
        }
    }

    private final JsonMapper mapper;

    OutboxMessages(JsonMapper mapper) {
        this.mapper = mapper;
    }

    Message of(OutboxRow row, Destination destination) {
        return of(row, destination, row.traceparent());
    }

    /** @param traceparent the trace the listener continues: the relay's publish span (or none) */
    Message of(OutboxRow row, Destination destination, String traceparent) {
        String body = switch (destination.kind()) {
            case TOPIC -> envelope(row);
            case QUEUE -> row.payload();
            case EMAIL -> throw new IllegalArgumentException("email rows are sent through SES, not SNS or SQS");
        };
        return new Message(row.id(), body, row.type(), row.schemaVersion(), traceparent);
    }

    private String envelope(OutboxRow row) {
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("eventId", row.id().toString());
        envelope.put("type", row.type());
        envelope.put("schemaVersion", row.schemaVersion());
        envelope.put("occurredAt", SpartaJsonConfiguration.UtcMillis.FORMAT.format(row.occurredAt()));
        envelope.put("aggregateId", row.aggregateId().toString());
        envelope.put("aggregateVersion", row.aggregateVersion());
        envelope.put("requestId", row.requestId() == null ? null : row.requestId().toString());
        // The payload as the writer saved it (already JSON), not as a string inside the envelope.
        JsonNode payload = mapper.readTree(row.payload());
        envelope.put("payload", payload);
        return mapper.writeValueAsString(envelope);
    }
}
