package com.sparta.platform.core.error;

import java.util.Map;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * The only error body shape, components.schemas.Error of contracts/openapi/common.yaml:
 * {"error": {code, message, field, requestId, details}}. field is always written (null when none);
 * details only when the feature gave some.
 */
public record ErrorReply(Body error) {

    public record Body(
            String code,
            String message,
            @JsonInclude(JsonInclude.Include.ALWAYS) String field,
            String requestId,
            @JsonInclude(JsonInclude.Include.NON_NULL) Map<String, Object> details) {
    }
}
