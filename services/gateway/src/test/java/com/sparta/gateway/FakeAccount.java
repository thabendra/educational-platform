package com.sparta.gateway;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.any;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.ServerSocket;
import java.util.List;
import java.util.Map;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;

/**
 * Account for the gateway's GW-02 tests: its JWKS, and its own routes answering 200. On a fixed port, so a test can
 * stop it (connections refused: Account is gone) and start it again where the gateway looks for it (D1 a). The
 * services are another stub: they keep answering while Account is down.
 */
final class FakeAccount {

    final int port = freePort();
    private final WireMockServer server = new WireMockServer(wireMockConfig().port(port));

    String url() {
        return "http://localhost:" + port;
    }

    void start() {
        server.start();
        server.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(200).withBody("from account")));
    }

    void stop() {
        server.stop();
    }

    /** Publishes these keys to the gateway's fetches. */
    void publish(RSAKey... keys) {
        server.stubFor(get(JwksKeys.PATH).withHeader("User-Agent", equalTo(JwksKeys.USER_AGENT)).atPriority(1)
                .willReturn(aResponse().withStatus(200).withHeader("Content-Type", "application/jwk-set+json")
                        .withBody(new JWKSet(List.<JWK>of(keys)).toString(true))));
    }

    /** The JWKS fails (Account's own routes still answer). */
    void failKeys() {
        server.stubFor(get(JwksKeys.PATH).withHeader("User-Agent", equalTo(JwksKeys.USER_AGENT)).atPriority(1)
                .willReturn(aResponse().withStatus(503)));
    }

    /** The gateway fetches now and has the keys published here (a fetch it joins may have started before). */
    void loadInto(JwksKeys keys) {
        for (int tries = 0; !Boolean.TRUE.equals(keys.fetch().block()); tries++) {
            if (tries == 2) {
                throw new IllegalStateException("the gateway did not take the published keys");
            }
        }
    }

    int keyFetches() {
        return server.findAll(getRequestedFor(urlEqualTo(JwksKeys.PATH))
                .withHeader("User-Agent", equalTo(JwksKeys.USER_AGENT))).size();
    }

    /** The gateway's targets: Account here, every other service the given stub. */
    static Map<String, String> targets(FakeAccount account, WireMockServer services) {
        return Map.of("account", account.url(), "video", "http://localhost:" + services.port(),
                "graphql", "http://localhost:" + services.port(), "chat", "http://localhost:" + services.port(),
                "notification", "http://localhost:" + services.port());
    }

    private static int freePort() {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
