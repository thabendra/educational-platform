package com.sparta.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpHeaders;
import org.springframework.web.reactive.socket.CloseStatus;

/** The chat socket proxy's rules (GW-04): which close codes pass as they are, the URL to Chat, the protocols. */
class ChatSocketProxyTest {

    @ParameterizedTest
    @ValueSource(ints = {1000, 1001, 1002, 1003, 1007, 1008, 1009, 1010, 1011, 1012, 1013, 1014, 3000, 4001, 4029, 4999})
    void aCodeThatMayBeSentPassesAsItIs(int code) {
        assertThat(ChatSocketProxy.relayable(new CloseStatus(code, "why")).getCode()).isEqualTo(code);
    }

    @ParameterizedTest
    @CsvSource({"1005, 1000", "1004, 1011", "1006, 1011", "1015, 1011", "1016, 1011", "2999, 1011"})
    void aCodeThatMayNeverBeSentBecomesNormalOrServerError(int code, int sent) {
        assertThat(ChatSocketProxy.relayable(new CloseStatus(code)).getCode()).isEqualTo(sent);
    }

    @Test
    void theTargetIsReachedAsAWebSocketUrl() {
        assertThat(ChatSocketProxy.socketUrl(URI.create("http://chat:8080/v1/chat/ws")))
                .isEqualTo(URI.create("ws://chat:8080/v1/chat/ws"));
        assertThat(ChatSocketProxy.socketUrl(URI.create("https://chat.example/v1/chat/ws")))
                .isEqualTo(URI.create("wss://chat.example/v1/chat/ws"));
    }

    @Test
    void protocolsAreSplitOnCommas() {
        HttpHeaders headers = new HttpHeaders();
        headers.add("Sec-WebSocket-Protocol", "chat.v1, chat.v2");
        headers.add("Sec-WebSocket-Protocol", "chat.v3");

        assertThat(ChatSocketProxy.protocols(headers)).containsExactly("chat.v1", "chat.v2", "chat.v3");
        assertThat(ChatSocketProxy.protocols(new HttpHeaders())).isEmpty();
    }
}
