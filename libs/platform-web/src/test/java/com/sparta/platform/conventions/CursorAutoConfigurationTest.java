package com.sparta.platform.conventions;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Base64;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/** The service gets a CursorCodec only when it has a cursor key, and the keys come from the settings. */
class CursorAutoConfigurationTest {

    static final String K1 = Base64.getEncoder().encodeToString(CursorCodecTest.K1);
    static final String K2 = Base64.getEncoder().encodeToString(CursorCodecTest.K2);

    final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(CursorAutoConfiguration.class));

    @Test
    void noKeyMeansNoCodec() {
        runner.run(context -> assertThat(context).hasNotFailed().doesNotHaveBean(CursorCodec.class));
    }

    @Test
    void theCurrentAndThePreviousKeyAreUsed() {
        String oldCursor = new CursorCodec(CursorCodecTest.K1, null).encode(List.of("1"), "id-1", "f");

        runner.withPropertyValues(CursorAutoConfiguration.CURRENT_KEY + "=" + K2,
                        CursorAutoConfiguration.PREVIOUS_KEY + "=" + K1)
                .run(context -> {
                    CursorCodec codec = context.getBean(CursorCodec.class);
                    assertThat(codec.decode(oldCursor, "f").lastId()).isEqualTo("id-1");
                    String cursor = codec.encode(List.of("1"), "id-2", "f");
                    assertThat(new CursorCodec(CursorCodecTest.K2, null).decode(cursor, "f").lastId())
                            .isEqualTo("id-2");
                });
    }

    @Test
    void thePreviousKeyIsOptional() {
        runner.withPropertyValues(CursorAutoConfiguration.CURRENT_KEY + "=" + K1)
                .run(context -> assertThat(context).hasNotFailed().hasSingleBean(CursorCodec.class));
    }

    @Test
    void aBadKeyStopsStartUpWithoutShowingIt() {
        runner.withPropertyValues(CursorAutoConfiguration.CURRENT_KEY + "=c2hvcnQ=")   // "short"
                .run(context -> assertThat(context).hasFailed()
                        .getFailure().rootCause().hasMessageContaining("at least 32 bytes")
                        .hasMessageNotContaining("c2hvcnQ="));
    }
}
