package com.sparta.platform.conventions;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;

/**
 * The service's {@link CursorCodec}, made only when the service has a cursor key: services without scrolled lists
 * need no setup. The keys are base64 in {@code sparta.cursor.current-key} and {@code sparta.cursor.previous-key};
 * the deploy fills both from Secrets Manager {@code sparta/<service>/cursor-key} (current and previous values),
 * which rotates them every shared.cursor.hmac-key-rotation-days. Never logged.
 */
@AutoConfiguration
@ConditionalOnProperty(name = CursorAutoConfiguration.CURRENT_KEY)
public class CursorAutoConfiguration {

    public static final String CURRENT_KEY = "sparta.cursor.current-key";
    public static final String PREVIOUS_KEY = "sparta.cursor.previous-key";

    @Bean
    CursorCodec spartaCursorCodec(@Value("${" + CURRENT_KEY + "}") String currentKey,
            @Value("${" + PREVIOUS_KEY + ":}") String previousKey) {
        return CursorCodec.fromBase64(currentKey, previousKey);
    }
}
