package com.sparta.platform.listener;

import java.time.Instant;
import java.util.UUID;

import tools.jackson.databind.JsonNode;

/**
 * The Envelope of every event (contracts/asyncapi/events.yaml components.schemas.Envelope), as a handler receives it.
 * The payload is also given to the handler as its own class; here it stays JSON.
 *
 * @param eventId          UUIDv7, the de-duplication key
 * @param aggregateVersion the sender row's version: apply only newer ones (§7.1)
 * @param requestId        the request that caused the event, or null
 */
public record Envelope(
        UUID eventId,
        String type,
        int schemaVersion,
        Instant occurredAt,
        UUID aggregateId,
        long aggregateVersion,
        UUID requestId,
        JsonNode payload) {
}
