package com.sparta.platform.core.error;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

class SpartaExceptionTest {

    @Test
    void carriesCodeFieldAndDetails() {
        var e = new SpartaException(ErrorCode.USERNAME_TAKEN, "username", Map.of("suggestion", "anna2"));
        assertThat(e.code()).isEqualTo(ErrorCode.USERNAME_TAKEN);
        assertThat(e.field()).isEqualTo("username");
        assertThat(e.details()).containsExactly(Map.entry("suggestion", "anna2"));
    }

    @Test
    void fieldAndDetailsMayBeNull() {
        var e = new SpartaException(ErrorCode.NOT_FOUND, null, null);
        assertThat(e.field()).isNull();
        assertThat(e.details()).isEmpty();
    }

    @Test
    void messageNamesCodeAndFieldButNeverDetailValues() {
        var e = new SpartaException(ErrorCode.CODE_INVALID, "code", Map.of("triesLeft", 4, "email", "anna@example.com"));
        assertThat(e.getMessage()).isEqualTo("CODE_INVALID (field code)").doesNotContain("anna@example.com");
        assertThat(new SpartaException(ErrorCode.NOT_FOUND).getMessage()).isEqualTo("NOT_FOUND");
    }

    @Test
    void detailsAreACopyAndReadOnly() {
        Map<String, Object> details = new HashMap<>(Map.of("triesLeft", 4));
        var e = new SpartaException(ErrorCode.CODE_INVALID, null, details);
        details.put("triesLeft", 3);

        assertThat(e.details()).containsEntry("triesLeft", 4);
        assertThatThrownBy(() -> e.details().put("x", 1)).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void codeIsRequired() {
        assertThatThrownBy(() -> new SpartaException(null)).isInstanceOf(NullPointerException.class);
    }
}
