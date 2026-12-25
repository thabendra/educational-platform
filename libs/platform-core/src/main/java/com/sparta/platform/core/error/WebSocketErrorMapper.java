package com.sparta.platform.core.error;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.sparta.platform.core.id.Ids;

/**
 * Turns an error into the WebSocket error frame (CON-03), the {@code error} message of
 * contracts/asyncapi/chat-websocket.yaml: {type: "error", id, ref, payload: {code, message, field, requestId,
 * details}}. ref is the id of the message being answered. Closing the socket (4001, 4008, …) is the chat
 * service's choice, not this frame's.
 */
public final class WebSocketErrorMapper {

    public static final String CHANNEL = "websocket";
    public static final String TYPE = "error";

    private WebSocketErrorMapper() {
    }

    /** The frame answering the message {@code ref} (null when the error answers no message). */
    public static ErrorFrame toFrame(SpartaException e, UUID ref, String requestId) {
        ErrorMetrics.count(e.code(), CHANNEL);
        Map<String, Object> details = e.details().isEmpty() ? null : new LinkedHashMap<>(e.details());
        return new ErrorFrame(TYPE, Ids.newId(), ref, new ErrorFrame.Payload(e.code().name(),
                ErrorMessages.render(e.code(), e.details()), e.field(), requestId, details));
    }

    /** The envelope {type, id, ref?, payload} with an error payload. */
    public record ErrorFrame(
            String type,
            UUID id,
            @JsonInclude(JsonInclude.Include.NON_NULL) UUID ref,
            Payload payload) {

        public record Payload(
                String code,
                String message,
                @JsonInclude(JsonInclude.Include.ALWAYS) String field,
                String requestId,
                @JsonInclude(JsonInclude.Include.NON_NULL) Map<String, Object> details) {
        }
    }
}
