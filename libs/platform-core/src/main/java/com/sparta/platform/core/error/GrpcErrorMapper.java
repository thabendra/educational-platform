package com.sparta.platform.core.error;

import java.util.LinkedHashMap;
import java.util.Map;

import com.google.protobuf.Any;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.rpc.ErrorInfo;

import io.grpc.Status;
import io.grpc.StatusException;
import io.grpc.StatusRuntimeException;
import io.grpc.protobuf.StatusProto;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Errors between services over gRPC (PLT-03), in both directions, so a code survives the trip:
 * <ul>
 * <li>{@link #toStatus}: the server side. Status code from the catalogue, plus a google.rpc.Status
 * detail holding ErrorInfo(reason = the code, domain = "sparta", metadata: field, details).</li>
 * <li>{@link #toException}: the client side. Reads ErrorInfo back into the same SpartaException.</li>
 * </ul>
 * ErrorInfo metadata values can only be text, so the details map travels as one JSON text: a number such
 * as retryAfterSec comes back as a number, not as "42".
 */
public final class GrpcErrorMapper {

    public static final String CHANNEL = "grpc";
    public static final String DOMAIN = "sparta";
    static final String FIELD_KEY = "field";
    static final String DETAILS_KEY = "details";

    private static final Logger log = LoggerFactory.getLogger(GrpcErrorMapper.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<LinkedHashMap<String, Object>> MAP = new TypeReference<>() {
    };

    private GrpcErrorMapper() {
    }

    /** The gRPC error to send for {@code e}; the server closes the call with it. Counts sparta_errors_total. */
    public static StatusException toStatus(SpartaException e) {
        ErrorMetrics.count(e.code(), CHANNEL);
        return status(e);
    }

    /**
     * Does once what the first error of a process would do (CON-02): load the catalogue's texts, the JSON mapper of
     * the details and protobuf's Status, ErrorInfo and Any, both ways. Cold, that takes over a second, more than a
     * caller's 1 s deadline: the starter runs this at start, before the service is ready. Counts nothing.
     */
    public static void warmUp() {
        StatusException sent = status(new SpartaException(ErrorCode.INTERNAL_ERROR, "warmUp", Map.of("warmUp", 1)));
        toException(new StatusRuntimeException(sent.getStatus(), sent.getTrailers()));
    }

    private static StatusException status(SpartaException e) {
        ErrorCode code = e.code();
        ErrorInfo.Builder info = ErrorInfo.newBuilder().setReason(code.name()).setDomain(DOMAIN);
        if (e.field() != null) {
            info.putMetadata(FIELD_KEY, e.field());
        }
        if (!e.details().isEmpty()) {
            info.putMetadata(DETAILS_KEY, JSON.writeValueAsString(e.details()));
        }
        // The message is the catalogue text only: nothing from the exception or its cause leaves the service.
        com.google.rpc.Status status = com.google.rpc.Status.newBuilder()
                .setCode(code.grpcCode().value())
                .setMessage(ErrorMessages.render(code, e.details()))
                .addDetails(Any.pack(info.build()))
                .build();
        return StatusProto.toStatusException(status);
    }

    /**
     * The SpartaException for a failed gRPC call, with the original code, field and details. Without
     * SPARTA's ErrorInfo (the other side crashed, timed out or is not a SPARTA service): UNAVAILABLE and
     * DEADLINE_EXCEEDED become SERVICE_UNAVAILABLE, anything else INTERNAL_ERROR.
     */
    public static SpartaException toException(StatusRuntimeException e) {
        ErrorInfo info = errorInfo(e);
        if (info == null) {
            return new SpartaException(fallback(e.getStatus().getCode()), null, null, e);
        }
        ErrorCode code = codeOf(info.getReason());
        if (code == null) {
            // A newer service sent a code this one was built without: keep going, but say so.
            log.atWarn().addKeyValue("event", "error.unknown_code").addKeyValue("errorCode", info.getReason())
                    .log("error.unknown_code");
            return new SpartaException(ErrorCode.INTERNAL_ERROR, null, null, e);
        }
        String field = info.getMetadataOrDefault(FIELD_KEY, null);
        return new SpartaException(code, field, details(info, code), e);
    }

    private static ErrorInfo errorInfo(StatusRuntimeException e) {
        com.google.rpc.Status status = StatusProto.fromThrowable(e);
        if (status == null) {
            return null;
        }
        for (Any detail : status.getDetailsList()) {
            if (detail.is(ErrorInfo.class)) {
                try {
                    ErrorInfo info = detail.unpack(ErrorInfo.class);
                    if (DOMAIN.equals(info.getDomain())) {
                        return info;
                    }
                } catch (InvalidProtocolBufferException ignored) {
                    // A broken detail is treated like a missing one.
                }
            }
        }
        return null;
    }

    private static ErrorCode codeOf(String reason) {
        try {
            return ErrorCode.valueOf(reason);
        } catch (IllegalArgumentException unknown) {
            return null;
        }
    }

    private static Map<String, Object> details(ErrorInfo info, ErrorCode code) {
        if (!info.containsMetadata(DETAILS_KEY)) {
            return null; // most errors have no details
        }
        String json = info.getMetadataOrThrow(DETAILS_KEY);
        try {
            return JSON.readValue(json, MAP);
        } catch (JacksonException broken) {
            log.atWarn().addKeyValue("event", "error.details_unreadable").addKeyValue("errorCode", code.name())
                    .log("error.details_unreadable");
            return null;
        }
    }

    private static ErrorCode fallback(Status.Code code) {
        return switch (code) {
            case UNAVAILABLE, DEADLINE_EXCEEDED -> ErrorCode.SERVICE_UNAVAILABLE;
            default -> ErrorCode.INTERNAL_ERROR;
        };
    }
}
