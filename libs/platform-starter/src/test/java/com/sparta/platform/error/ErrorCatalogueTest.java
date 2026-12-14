package com.sparta.platform.error;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sparta.platform.testing.ErrorSchema;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.json.JsonMapper;

/** Contract: every code the platform uses is in contracts/errors/error-catalogue.yaml with the right status. */
class ErrorCatalogueTest {

    private final ErrorCatalogue catalogue = ErrorCatalogue.load();

    @Test
    void everyPlatformCodeExists() {
        assertThat(PlatformErrorCodes.ALL).allSatisfy(code -> assertThat(catalogue.contains(code)).isTrue());
    }

    @Test
    void statusesMatchTheSpec() {
        assertThat(catalogue.get("INTERNAL_ERROR").http()).isEqualTo(500);
        assertThat(catalogue.get("NOT_FOUND").http()).isEqualTo(404);
        assertThat(catalogue.get("FIELD_INVALID").http()).isEqualTo(400);
        assertThat(catalogue.get("METHOD_NOT_ALLOWED").http()).isEqualTo(405);
        assertThat(catalogue.get("PAYLOAD_TOO_LARGE").http()).isEqualTo(413);
        assertThat(catalogue.get("UNSUPPORTED_MEDIA_TYPE").http()).isEqualTo(415);
        assertThat(catalogue.get("SERVICE_UNAVAILABLE").http()).isEqualTo(503);
    }

    @Test
    void messagesAreTheSpecUserMessages() {
        assertThat(catalogue.get("INTERNAL_ERROR").message())
                .isEqualTo("Something went wrong. Try again; if it keeps happening, quote this code.");
        assertThat(catalogue.get("NOT_FOUND").message()).isEqualTo("This item doesn't exist or is no longer available.");
        assertThat(catalogue.get("FIELD_INVALID").message()).isEqualTo("Check this field.");
        assertThat(catalogue.get("METHOD_NOT_ALLOWED").message()).isEqualTo("This action isn't allowed here.");
        assertThat(catalogue.get("PAYLOAD_TOO_LARGE").message()).isEqualTo("The request is too large.");
        assertThat(catalogue.get("SERVICE_UNAVAILABLE").message())
                .isEqualTo("This part is unavailable right now. Try again in a moment.");
    }

    @Test
    void unknownCodeFailsLoudly() {
        assertThatThrownBy(() -> catalogue.get("NO_SUCH_CODE")).hasMessageContaining("NO_SUCH_CODE");
    }

    @Test
    void everyReplyMatchesTheErrorSchema() {
        JsonMapper mapper = JsonMapper.builder().build();
        for (String code : PlatformErrorCodes.ALL) {
            ErrorSchema.assertValid(mapper.writeValueAsString(
                    ErrorReply.of(catalogue.get(code), "field", "0190f5c2-1d2e-7a3b-8c4d-5e6f7a8b9c0d")));
            ErrorSchema.assertValid(mapper.writeValueAsString(
                    ErrorReply.of(catalogue.get(code), null, "0190f5c2-1d2e-7a3b-8c4d-5e6f7a8b9c0d")));
        }
    }
}
