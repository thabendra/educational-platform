package com.sparta.platform.error;

import java.util.List;

/** The catalogue codes the platform itself replies with (PLT-01 user_messages). */
public final class PlatformErrorCodes {

    public static final String INTERNAL_ERROR = "INTERNAL_ERROR";
    public static final String NOT_FOUND = "NOT_FOUND";
    public static final String FIELD_INVALID = "FIELD_INVALID";
    public static final String METHOD_NOT_ALLOWED = "METHOD_NOT_ALLOWED";
    public static final String PAYLOAD_TOO_LARGE = "PAYLOAD_TOO_LARGE";
    public static final String UNSUPPORTED_MEDIA_TYPE = "UNSUPPORTED_MEDIA_TYPE";
    public static final String SERVICE_UNAVAILABLE = "SERVICE_UNAVAILABLE";

    public static final List<String> ALL = List.of(INTERNAL_ERROR, NOT_FOUND, FIELD_INVALID, METHOD_NOT_ALLOWED,
            PAYLOAD_TOO_LARGE, UNSUPPORTED_MEDIA_TYPE, SERVICE_UNAVAILABLE);

    private PlatformErrorCodes() {
    }
}
