package com.sparta.platform.error;

import java.util.Map;

import com.fasterxml.jackson.annotation.JsonInclude;

/** The Error schema of contracts/openapi/common.yaml: {"error": {code, message, field, requestId, details}}. */
public record ErrorReply(Body error) {

    public record Body(
            String code,
            String message,
            @JsonInclude(JsonInclude.Include.ALWAYS) String field,
            String requestId,
            @JsonInclude(JsonInclude.Include.NON_NULL) Map<String, Object> details) {
    }

    public static ErrorReply of(ErrorCatalogue.Entry entry, String field, String requestId) {
        return new ErrorReply(new Body(entry.code(), entry.message(), field, requestId, null));
    }
}
