package com.sparta.gateway;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.any;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.KeyPair;
import java.security.interfaces.RSAPublicKey;
import java.time.Instant;
import java.util.Map;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.jwk.KeyUse;
import com.nimbusds.jose.jwk.RSAKey;

/**
 * GW-02 AC-5 and AC-7 on a gateway of their own, in this order: a key Account publishes after the gateway started
 * is fetched on its first token (the gateway's unknown-kid fetch is then used up for 30 s), then Account goes away
 * and the keys the gateway holds keep working.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class GatewayKeyRotationTest {

    static final FakeAccount ACCOUNT = new FakeAccount();
    static final WireMockServer SERVICES = new WireMockServer(wireMockConfig().dynamicPort());
    static final KeyPair NEW_PAIR = TokenCheckerTest.pair();
    static final String NEW_KID = "01a2b811-0000-7000-8000-0000000000bb";
    static final RSAKey NEW_KEY = new RSAKey.Builder((RSAPublicKey) NEW_PAIR.getPublic()).keyID(NEW_KID)
            .keyUse(KeyUse.SIGNATURE).algorithm(JWSAlgorithm.RS256).build();

    @DynamicPropertySource
    static void targets(DynamicPropertyRegistry registry) {
        ACCOUNT.start();
        ACCOUNT.publish(TestTokens.PUBLIC);
        SERVICES.start();
        SERVICES.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(200).withBody("from the service")));
        FakeAccount.targets(ACCOUNT, SERVICES).forEach((name, url) -> registry.add("sparta.gateway.targets." + name, () -> url));
    }

    @AfterAll
    static void stopStubs() {
        SERVICES.stop();
        ACCOUNT.stop();
    }

    @LocalServerPort
    int port;

    final HttpClient http = HttpClient.newHttpClient();

    @Test
    @Order(1)
    void aTokenOfAJustPublishedKeyWorksAfterOneFetch() throws Exception {   // AC-5
        await(() -> graphql(TestTokens.bearer()) == 200);   // the start fetch is done: the gateway holds the old key
        int before = ACCOUNT.keyFetches();
        ACCOUNT.publish(TestTokens.PUBLIC, NEW_KEY);   // ACC-01 step 1: Account publishes NEXT

        int status = graphql("Bearer " + newKeyToken());

        assertThat(status).isEqualTo(200);
        assertThat(ACCOUNT.keyFetches() - before).isEqualTo(1);
        assertThat(graphql("Bearer " + newKeyToken())).isEqualTo(200);
        assertThat(ACCOUNT.keyFetches() - before).as("the key is held now").isEqualTo(1);
    }

    @Test
    @Order(2)
    void withAccountGoneTheKeysTheGatewayHoldsKeepWorking() throws Exception {   // AC-7
        ACCOUNT.stop();

        assertThat(graphql(TestTokens.bearer())).isEqualTo(200);
        assertThat(graphql("Bearer " + newKeyToken())).isEqualTo(200);
        assertThat(graphql("Bearer " + TestTokens.token(TestTokens.USER, "CUSTOMER",
                Instant.now().getEpochSecond() - 10))).as("and still refuses bad ones").isEqualTo(401);
    }

    private static String newKeyToken() {
        Map<String, Object> header = TokenCheckerTest.header();
        header.put("kid", NEW_KID);
        Map<String, Object> claims = TokenCheckerTest.claims(Instant.now().getEpochSecond() + 60);
        return TokenCheckerTest.sign(NEW_PAIR, header, claims);
    }

    private int graphql(String authorization) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/v1/graphql"))
                .POST(HttpRequest.BodyPublishers.ofString("{}")).header("Content-Type", "application/json")
                .header("Authorization", authorization).build(), HttpResponse.BodyHandlers.ofString()).statusCode();
    }

    interface Check {
        boolean ok() throws Exception;
    }

    static void await(Check check) throws Exception {
        long end = System.nanoTime() + 10_000_000_000L;
        while (!check.ok()) {
            if (System.nanoTime() > end) {
                throw new AssertionError("not within 10 s");
            }
            Thread.sleep(100);
        }
    }
}
