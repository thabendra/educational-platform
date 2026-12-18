package com.sparta.platform.outbox;

import java.time.Instant;
import java.util.UUID;

/**
 * One claimed outbox row, as the relay sends it (PLT-04). {@code payload} is the JSON text the writer saved;
 * it is never logged.
 *
 * @param id               the eventId
 * @param destination      topic:sparta-..., queue:sparta-... or email:<template>
 * @param attempts         failed sends so far (0 for a new row)
 * @param requestId        the request that wrote it, or null
 * @param traceparent      the trace that wrote it, or null
 */
record OutboxRow(
        UUID id,
        String destination,
        String type,
        int schemaVersion,
        UUID aggregateId,
        long aggregateVersion,
        UUID requestId,
        String traceparent,
        String payload,
        Instant occurredAt,
        int attempts) {
}
