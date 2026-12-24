package com.sparta.platform.outbox;

import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.regex.Pattern;

import org.slf4j.MDC;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.sparta.contracts.events.EventType;
import com.sparta.contracts.events.EventTypes;
import com.sparta.platform.core.id.Ids;
import com.sparta.platform.core.sql.SqlFiles;
import com.sparta.platform.web.RequestIds;

import tools.jackson.databind.json.JsonMapper;

/**
 * Writes an event into the service's own outbox table, in the caller's transaction (PLT-04, A-15, §8.3).
 * The change and its event are saved together or not at all; the relay sends the row later.
 *
 * <pre>{@code
 * @Transactional
 * void publish(Video video) {
 *     videos.save(video);
 *     outbox.add(EventTypes.VIDEO_PUBLISHED, video.getId(), video.getVersion(), new VideoPublished(...));
 * }
 * }</pre>
 *
 * <p>Events and work-queue messages use the typed {@link #add(EventType, UUID, long, Object)} (CON-01): the
 * destination and schemaVersion come from contracts/asyncapi/events.yaml, and only that type's payload record
 * compiles. Outside a transaction it throws and writes nothing, so an event is never saved without its change.
 * The SQL is in {@code sql/outbox/insert.sql}.
 */
public class Outbox {

    /** The same rule as the table's outbox_destination_ck, checked first for a clear message. */
    static final Pattern DESTINATION = Pattern.compile("^(topic|queue):sparta-[a-z-]+$|^email:[a-z_]+$");
    static final int MAX_DESTINATION = 80;
    static final int MAX_TYPE = 64;

    private final NamedParameterJdbcTemplate jdbc;
    private final JsonMapper mapper;
    private final SqlFiles sql;
    private final int maxPayloadBytes;

    public Outbox(NamedParameterJdbcTemplate jdbc, JsonMapper mapper, int maxPayloadBytes) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.maxPayloadBytes = maxPayloadBytes;
        this.sql = SqlFiles.load(Outbox.class, "sql/outbox", "insert");
    }

    /**
     * Adds one event or work-queue message of events.yaml; nothing is sent yet (CON-01). Its topic or queue and its
     * schemaVersion come from {@code type}, so it can only go where the contract sends it, and {@code payload} must be
     * the type's generated record:
     * {@code outbox.add(EventTypes.VIDEO_PUBLISHED, videoId, version, new VideoPublished(...))}.
     *
     * @param type             a constant of {@link EventTypes}
     * @param aggregateId      the id of the changed row
     * @param aggregateVersion its version after the change (listeners apply only newer ones)
     * @param payload          the type's payload record
     * @return the eventId (also the row's id)
     * @throws IllegalTransactionStateException outside a transaction
     * @throws IllegalArgumentException         for a missing type, id or payload
     * @throws IllegalStateException            when the payload is larger than sparta.outbox.max-payload-bytes
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public <P> UUID add(EventType<P> type, UUID aggregateId, long aggregateVersion, P payload) {
        if (type == null) {
            throw new IllegalArgumentException("event type is required (a constant of EventTypes)");
        }
        return add(type.destination(), type.type(), type.schemaVersion(), aggregateId, aggregateVersion, payload);
    }

    /**
     * Adds one row by its parts; nothing is sent yet. For email rows ({@code email:<template>}, which are not in
     * events.yaml) and this library's own tests. Events and work-queue messages use the typed
     * {@link #add(EventType, UUID, long, Object)} instead, so their destination and version can't be mistyped.
     *
     * @param destination      {@code topic:sparta-<service>-events}, {@code queue:sparta-jobs} or {@code email:<template>}
     * @param type             the event type, e.g. {@code video.published}
     * @param schemaVersion    1 or more
     * @param aggregateId      the id of the changed row
     * @param aggregateVersion its version after the change (listeners apply only newer ones)
     * @param payload          public data and ids only; written with the lenient JSON mapper
     * @return the eventId (also the row's id)
     * @throws IllegalTransactionStateException outside a transaction
     * @throws IllegalArgumentException         for a wrong destination, type, version or id
     * @throws IllegalStateException            when the payload is larger than sparta.outbox.max-payload-bytes
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public UUID add(String destination, String type, int schemaVersion, UUID aggregateId, long aggregateVersion,
            Object payload) {
        // The annotation refuses through Spring's proxy; this also refuses a call that bypasses the proxy.
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalTransactionStateException(
                    "outbox.add needs the caller's transaction: an event is never saved without its change");
        }
        check(destination, type, schemaVersion, aggregateId, payload);
        byte[] json = mapper.writeValueAsBytes(payload);
        if (json.length > maxPayloadBytes) {
            // A programming error (CON-01's contract tests find it); the payload itself is never logged.
            throw new IllegalStateException("payload of event " + type + " is " + json.length
                    + " bytes; the limit is " + maxPayloadBytes + " (sparta.outbox.max-payload-bytes)");
        }
        UUID eventId = Ids.newId();
        jdbc.update(sql.get("insert"), new MapSqlParameterSource()
                .addValue("id", eventId)
                .addValue("destination", destination)
                .addValue("type", type)
                .addValue("schemaVersion", schemaVersion)
                .addValue("aggregateId", aggregateId)
                .addValue("aggregateVersion", aggregateVersion)
                .addValue("requestId", requestId())
                .addValue("traceparent", OutboxTracing.currentTraceparent())     // the request's trace (AC-10)
                .addValue("payload", new String(json, StandardCharsets.UTF_8)));
        return eventId;
    }

    private static void check(String destination, String type, int schemaVersion, UUID aggregateId,
            Object payload) {
        if (destination == null || destination.length() > MAX_DESTINATION
                || !DESTINATION.matcher(destination).matches()) {
            throw new IllegalArgumentException("outbox destination must be topic:sparta-<name>, queue:sparta-<name> "
                    + "or email:<template>, at most " + MAX_DESTINATION + " characters: " + destination);
        }
        if (type == null || type.isBlank() || type.length() > MAX_TYPE) {
            throw new IllegalArgumentException("event type must be 1 to " + MAX_TYPE + " characters: " + type);
        }
        if (schemaVersion < 1) {
            throw new IllegalArgumentException("schemaVersion must be 1 or more: " + schemaVersion);
        }
        if (aggregateId == null) {
            throw new IllegalArgumentException("aggregateId is required");
        }
        if (payload == null) {
            throw new IllegalArgumentException("payload is required");
        }
    }

    /** The request that wrote the event (the log context's requestId), or null outside a request. */
    private static UUID requestId() {
        String id = MDC.get(RequestIds.MDC_KEY);
        return RequestIds.isValid(id) ? UUID.fromString(id) : null;
    }
}
