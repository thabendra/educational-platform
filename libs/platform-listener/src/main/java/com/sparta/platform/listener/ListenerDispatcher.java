package com.sparta.platform.listener;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.UndeclaredThrowableException;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.sparta.contracts.events.Envelope;

import tools.jackson.databind.JavaType;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Turns one queue message into one handler call (PLT-05 main flow steps 2 to 7):
 * <ol>
 *   <li>the type and eventId come from the message attributes (the same ones the SNS filters and the dedupe use);</li>
 *   <li>the handler is looked up by (queue, type);</li>
 *   <li>the body is read with the lenient mapper: the generated {@code Envelope<payload record>} for event queues,
 *       the message itself for job and result queues (CON-01);</li>
 *   <li>the handler runs through {@link HandlerRunner}: marked first, in one transaction.</li>
 * </ol>
 * A message that can't be read (no type or eventId attribute, not JSON, a missing Envelope field, an Envelope that
 * contradicts its attributes) throws {@link BrokenMessage}: it is never handled, and after its tries it lands in the
 * DLQ for a person to look at.
 */
final class ListenerDispatcher {

    /** What happened to one message. */
    enum Result { OK, DUPLICATE, NO_HANDLER }

    /** A message that can never be handled as it is. */
    static final class BrokenMessage extends RuntimeException {
        BrokenMessage(String message) {
            super(message);
        }

        BrokenMessage(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** The Envelope fields events.yaml requires. */
    private static final List<String> REQUIRED = List.of("eventId", "type", "schemaVersion", "occurredAt",
            "aggregateId", "aggregateVersion", "payload");

    private final ListenerRegistry registry;
    private final HandlerRunner runner;
    private final JsonMapper mapper;
    private final ListenerTracing tracing;

    /** Without spans (log context only): for tests that don't look at traces. */
    ListenerDispatcher(ListenerRegistry registry, HandlerRunner runner, JsonMapper mapper) {
        this(registry, runner, mapper, ListenerTracing.NONE);
    }

    /** @param mapper the lenient mapper: unknown fields are ignored (NFR-CO-08) */
    ListenerDispatcher(ListenerRegistry registry, HandlerRunner runner, JsonMapper mapper, ListenerTracing tracing) {
        this.registry = registry;
        this.runner = runner;
        this.mapper = mapper;
        this.tracing = tracing;
    }

    Result dispatch(String queue, Map<String, String> attributes, String body) {
        String type = attributes.get("type");
        if (type == null || type.isBlank()) {
            throw new BrokenMessage("the message has no type attribute");
        }
        UUID eventId = eventId(attributes.get("eventId"));
        ListenerRegistry.Handler handler = registry.find(queue, type);
        if (handler == null) {
            return Result.NO_HANDLER;
        }

        JavaType payloadType = mapper.getTypeFactory().constructType(handler.payloadType());
        Envelope<?> envelope = null;
        Object argument;
        if (handler.withEnvelope()) {
            envelope = envelope(body, type, eventId, payloadType);
            argument = envelope;
        } else {
            argument = read(() -> mapper.readValue(body, payloadType));
        }
        Object[] arguments = {argument};

        // The request's trace and requestId follow the handler, its after-commit work and its logs (AC-12).
        try (var handling = tracing.open(queue, attributes, envelope, eventId)) {
            try {
                HandlerRunner.Outcome outcome = runner.run(queue, eventId, type, handler.dedupe(),
                        () -> invoke(handler, arguments));
                return outcome == HandlerRunner.Outcome.DUPLICATE ? Result.DUPLICATE : Result.OK;
            } catch (RuntimeException | Error e) {
                handling.failed(e);
                throw e;
            }
        }
    }

    private static UUID eventId(String attribute) {
        if (attribute == null) {
            throw new BrokenMessage("the message has no eventId attribute");
        }
        try {
            return UUID.fromString(attribute);
        } catch (IllegalArgumentException e) {
            throw new BrokenMessage("the eventId attribute is not a UUID: " + attribute);
        }
    }

    /** The body as the generated Envelope with its payload read into the handler's record (CON-01). */
    private Envelope<?> envelope(String body, String type, UUID eventId, JavaType payloadType) {
        JsonNode tree = read(() -> mapper.readTree(body));
        if (tree == null || !tree.isObject()) {
            throw new BrokenMessage("the body is not an Envelope object");
        }
        for (String field : REQUIRED) {
            JsonNode value = tree.get(field);
            if (value == null || value.isNull()) {
                throw new BrokenMessage("the Envelope has no " + field);
            }
        }
        JavaType envelopeType = mapper.getTypeFactory().constructParametricType(Envelope.class, payloadType);
        Envelope<?> envelope = read(() -> mapper.treeToValue(tree, envelopeType));
        if (!eventId.equals(envelope.eventId()) || !type.equals(envelope.type())) {
            throw new BrokenMessage("the Envelope's eventId or type differs from the message attributes");
        }
        return envelope;
    }

    /** Reading errors become BrokenMessage; the text names the problem, never the payload. */
    private static <T> T read(java.util.function.Supplier<T> reading) {
        try {
            return reading.get();
        } catch (BrokenMessage e) {
            throw e;
        } catch (RuntimeException e) {
            throw new BrokenMessage("the body can't be read: " + e.getClass().getSimpleName(), e);
        }
    }

    private static void invoke(ListenerRegistry.Handler handler, Object[] arguments) {
        try {
            handler.method().invoke(handler.bean(), arguments);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw new UndeclaredThrowableException(cause, "handler " + handler.describe() + " failed");
        } catch (IllegalAccessException e) {
            throw new IllegalStateException("handler " + handler.describe() + " can't be called", e);
        }
    }
}
