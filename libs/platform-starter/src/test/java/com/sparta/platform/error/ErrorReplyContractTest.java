package com.sparta.platform.error;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;

import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.RestErrorMapper;
import com.sparta.platform.core.error.SpartaException;
import com.sparta.platform.testing.ErrorSchema;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import tools.jackson.databind.json.JsonMapper;

/**
 * Contract (PLT-03): the reply for every catalogue code validates against components.schemas.Error of
 * contracts/openapi/common.yaml, with and without a field and details. One case per code.
 */
class ErrorReplyContractTest {

    private static final String REQUEST_ID = "0190f5c2-1d2e-7a3b-8c4d-5e6f7a8b9c0d";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @ParameterizedTest
    @EnumSource(ErrorCode.class)
    void everyCodeGivesAValidErrorBody(ErrorCode code) {
        String bare = JSON.writeValueAsString(RestErrorMapper.toReply(new SpartaException(code), REQUEST_ID));
        String full = JSON.writeValueAsString(RestErrorMapper.toReply(
                new SpartaException(code, "username", Map.of("retryAfterSec", 42, "triesLeft", 2)), REQUEST_ID));

        ErrorSchema.assertValid(bare);
        ErrorSchema.assertValid(full);
        assertThat(bare).contains("\"field\":null").doesNotContain("\"details\":");
        assertThat(full).contains("\"retryAfterSec\":42");
    }
}
