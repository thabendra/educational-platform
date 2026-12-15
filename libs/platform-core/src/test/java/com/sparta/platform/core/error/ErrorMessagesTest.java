package com.sparta.platform.core.error;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

/** Message placeholders (PLT-03 edge case: a missing value). */
@ExtendWith(OutputCaptureExtension.class)
class ErrorMessagesTest {

    @Test
    void placeholderIsFilledFromDetails() {
        assertThat(ErrorMessages.render(ErrorCode.RESEND_TOO_SOON, Map.of("retryAfterSec", 42)))
                .isEqualTo("You can request a new code in 42 seconds.");
    }

    @Test
    void missingValueBecomesEmptyAndIsLogged(CapturedOutput output) {
        assertThat(ErrorMessages.render(ErrorCode.RESEND_TOO_SOON, Map.of()))
                .isEqualTo("You can request a new code in  seconds.");
        assertThat(ErrorMessages.render(ErrorCode.RESEND_TOO_SOON, null))
                .isEqualTo("You can request a new code in  seconds.");
        assertThat(output.getOut()).contains("WARN").contains("error.placeholder_missing");
    }

    @Test
    void messageWithoutPlaceholdersIsUnchangedAndIgnoresExtraDetails() {
        assertThat(ErrorMessages.render(ErrorCode.EDIT_CONFLICT, Map.of("retryAfterSec", 1)))
                .isEqualTo("Someone else changed this just now. Reload and try again.");
    }

    @Test
    void valuesAreInsertedAsTextNotAsPatterns() {
        assertThat(ErrorMessages.render(ErrorCode.RESEND_TOO_SOON, Map.of("retryAfterSec", "$1 \\ {x}")))
                .isEqualTo("You can request a new code in $1 \\ {x} seconds.");
    }
}
