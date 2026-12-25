package com.sparta.platform.core.error;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * Turns an error into one entry of a GraphQL reply's errors[] (CON-03): {message, path, extensions: {code, field,
 * details, requestId}}, components.schemas.GraphQLError of contracts/openapi/bff-api.yaml. The reply stays HTTP 200
 * and data keeps the parts that worked (A-10). No GraphQL library here: the BFF hands these values to its own.
 */
public final class GraphqlErrorMapper {

    public static final String CHANNEL = "graphql";

    private GraphqlErrorMapper() {
    }

    /** One errors[] entry. {@code path} is the failed field's path (["signUp"], ["rooms", 2, "name"]); may be empty. */
    public static GraphqlError toError(SpartaException e, List<?> path, String requestId) {
        ErrorMetrics.count(e.code(), CHANNEL);
        Map<String, Object> extensions = new LinkedHashMap<>();
        extensions.put("code", e.code().name());
        extensions.put("field", e.field());
        if (!e.details().isEmpty()) {
            extensions.put("details", new LinkedHashMap<>(e.details()));
        }
        extensions.put("requestId", requestId);
        return new GraphqlError(ErrorMessages.render(e.code(), e.details()), path == null ? List.of() : List.copyOf(path),
                extensions);
    }

    /** An errors[] entry; extensions always has code, field (null when none) and requestId, details when given. */
    public record GraphqlError(
            String message,
            @JsonInclude(JsonInclude.Include.NON_EMPTY) List<Object> path,
            @JsonInclude(JsonInclude.Include.ALWAYS) Map<String, Object> extensions) {
    }
}
