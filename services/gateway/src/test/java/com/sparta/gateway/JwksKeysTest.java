package com.sparta.gateway;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.ECPublicKey;
import java.security.interfaces.RSAPublicKey;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.nimbusds.jose.Algorithm;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.KeyUse;
import com.nimbusds.jose.jwk.OctetSequenceKey;
import com.nimbusds.jose.jwk.RSAKey;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/** The key cache (GW-02) against a WireMock JWKS, with a clock the test moves. */
@ExtendWith(OutputCaptureExtension.class)
class JwksKeysTest {

    static final WireMockServer ACCOUNT = new WireMockServer(wireMockConfig().dynamicPort());
    static final RSAKey K1 = rsa("01a2b811-0000-7000-8000-000000000001", 2048);
    static final RSAKey K2 = rsa("01a2b811-0000-7000-8000-000000000002", 2048);

    final MovingClock clock = new MovingClock(Instant.parse("2026-12-27T12:00:00Z"));
    SimpleMeterRegistry meters;
    JwksKeys keys;

    @BeforeAll
    static void startAccount() {
        ACCOUNT.start();
    }

    @AfterAll
    static void stopAccount() {
        ACCOUNT.stop();
    }

    @BeforeEach
    void fresh() {
        ACCOUNT.resetAll();
        meters = new SimpleMeterRegistry();
    }

    @AfterEach
    void stop() {
        if (keys != null) {
            keys.stop();
        }
    }

    @Test
    void theKeysAreFetchedAtStart() {
        publish(K1);
        keys = keys(300);

        keys.start();
        await(keys::hasKeys);

        assertThat(find(K1.getKeyID())).hasValueSatisfying(k -> assertThat(k.getModulus()).isEqualTo(K1.getModulus()));
        assertThat(find(K1.getKeyID()).orElseThrow().isPrivate()).isFalse();
        assertThat(meters.get(JwksKeys.KEYS_METRIC).gauge().value()).isEqualTo(1);
        assertThat(meters.get(JwksKeys.REFRESH_METRIC).tag("result", "ok").counter().count()).isEqualTo(1);
        ACCOUNT.verify(1, getRequestedFor(urlEqualTo(JwksKeys.PATH))
                .withHeader("User-Agent", com.github.tomakehurst.wiremock.client.WireMock.equalTo("sparta-gateway-jwks")));
    }

    @Test
    void knownKidsNeverCallAccount() {
        publish(K1);
        keys = loaded(300);

        for (int i = 0; i < 50; i++) {
            assertThat(find(K1.getKeyID())).isPresent();
        }

        ACCOUNT.verify(1, getRequestedFor(urlEqualTo(JwksKeys.PATH)));
    }

    @Test
    void theTimerFetchesAgainAfterTheCachePeriod() {
        publish(K1);
        keys = keys(1);
        keys.start();
        await(keys::hasKeys);

        publish(K1, K2);
        await(() -> ACCOUNT.findAll(getRequestedFor(urlEqualTo(JwksKeys.PATH))).size() >= 2);
        await(() -> keys.find(K2.getKeyID()).block().isPresent());

        assertThat(ACCOUNT.findAll(getRequestedFor(urlEqualTo(JwksKeys.PATH)))).hasSizeGreaterThanOrEqualTo(2);
        assertThat(keys.find(K2.getKeyID()).block()).isPresent();
    }

    @Test
    void anUnknownKidFetchesOnceAndFindsAJustPublishedKey() {   // AC-5
        publish(K1);
        keys = loaded(300);
        publish(K1, K2);

        assertThat(find(K2.getKeyID())).isPresent();

        ACCOUNT.verify(2, getRequestedFor(urlEqualTo(JwksKeys.PATH)));
    }

    @Test
    void unknownKidsFetchAtMostOncePerRefreshInterval() {
        publish(K1);
        keys = loaded(300);

        assertThat(find("forged-1")).isEmpty();
        clock.move(Duration.ofSeconds(29));
        assertThat(find("forged-2")).isEmpty();
        ACCOUNT.verify(2, getRequestedFor(urlEqualTo(JwksKeys.PATH)));   // start, then forged-1 only

        clock.move(Duration.ofSeconds(1));
        assertThat(find("forged-3")).isEmpty();
        ACCOUNT.verify(3, getRequestedFor(urlEqualTo(JwksKeys.PATH)));
    }

    @Test
    void aHundredUnknownKidsAtOnceShareOneFetch() {   // AC-6
        publish(K1);
        keys = loaded(300);
        ACCOUNT.stubFor(get(JwksKeys.PATH).willReturn(jwks(K1).withFixedDelay(300)));   // so they all come during it

        List<Optional<RSAKey>> found = Flux.range(0, 100)
                .flatMap(i -> keys.find("random-" + i), 100)
                .collectList().block(Duration.ofSeconds(10));

        assertThat(found).hasSize(100).allSatisfy(k -> assertThat(k).isEmpty());
        assertThat(ACCOUNT.findAll(getRequestedFor(urlEqualTo(JwksKeys.PATH)))).hasSize(2);   // start + 1
    }

    @Test
    void requestsDuringAFetchWaitForItAndFindTheNewKey() {
        publish(K1);
        keys = loaded(300);
        ACCOUNT.stubFor(get(JwksKeys.PATH).willReturn(jwks(K1, K2).withFixedDelay(300)));

        List<Optional<RSAKey>> found = Flux.range(0, 20)
                .flatMap(i -> keys.find(K2.getKeyID()), 20)
                .collectList().block(Duration.ofSeconds(10));

        assertThat(found).allSatisfy(k -> assertThat(k).isPresent());
        assertThat(ACCOUNT.findAll(getRequestedFor(urlEqualTo(JwksKeys.PATH)))).hasSize(2);
    }

    @Test
    void aFinishedFetchIsNeverJoined() {   // its result out means it's gone: the next caller fetches anew
        publish(K1);
        keys = loaded(300);

        for (int i = 0; i < 200; i++) {
            Mono<Boolean> done = keys.fetch();
            assertThat(done.block()).isTrue();
            assertThat(keys.fetch()).as("try " + i).isNotSameAs(done);
        }
    }

    @Test
    void whenAccountGoesDownTheKeysThereAreStay() {   // AC-7
        publish(K1);
        keys = loaded(300);
        ACCOUNT.stubFor(get(JwksKeys.PATH).willReturn(aResponse().withStatus(503)));

        assertThat(keys.fetch().block()).isFalse();

        assertThat(keys.hasKeys()).isTrue();
        assertThat(find(K1.getKeyID())).isPresent();
        assertThat(meters.get(JwksKeys.REFRESH_METRIC).tag("result", "failed").counter().count()).isEqualTo(1);
    }

    @Test
    void aBadReplyIsAFailedFetch() {
        publish(K1);
        keys = loaded(300);

        for (var reply : List.of(aResponse().withStatus(500), aResponse().withStatus(200).withBody("not json"),
                aResponse().withStatus(200).withBody("{\"keys\":[]}"), aResponse().withStatus(200).withBody("{}"),
                jwks(rsa("small", 1024)))) {
            ACCOUNT.stubFor(get(JwksKeys.PATH).willReturn(reply));
            assertThat(keys.fetch().block()).isFalse();
            assertThat(find(K1.getKeyID())).isPresent();
        }
    }

    @Test
    void aReplyPastTwoSecondsIsAFailedFetch() {
        publish(K1);
        keys = loaded(300);
        ACCOUNT.stubFor(get(JwksKeys.PATH).willReturn(jwks(K1, K2).withFixedDelay(3000)));

        long started = System.nanoTime();
        assertThat(keys.fetch().block()).isFalse();

        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofMillis(2900));
        assertThat(find(K2.getKeyID())).isEmpty();
    }

    @Test
    void aColdStartWithAccountDownHasNoKeysThenRetriesUntilItWorks() {   // AC-8 (the 503 is the filter's, step 3)
        ACCOUNT.stubFor(get(JwksKeys.PATH).willReturn(aResponse().withStatus(503)));
        keys = keys(300);
        keys.start();
        await(() -> ACCOUNT.findAll(getRequestedFor(urlEqualTo(JwksKeys.PATH))).size() >= 2);   // retried

        assertThat(keys.hasKeys()).isFalse();
        assertThat(meters.get(JwksKeys.KEYS_METRIC).gauge().value()).isZero();

        publish(K1);
        await(keys::hasKeys);
    }

    @Test
    void aFailureWarnsAtMostOnceAMinuteAndNeverShowsAKey(CapturedOutput output) {
        publish(K1);
        keys = loaded(300);
        ACCOUNT.stubFor(get(JwksKeys.PATH).willReturn(aResponse().withStatus(503)));

        keys.fetch().block();
        keys.fetch().block();
        clock.move(Duration.ofSeconds(59));
        keys.fetch().block();
        assertThat(warnings(output)).isEqualTo(1);

        clock.move(Duration.ofSeconds(1));
        keys.fetch().block();
        assertThat(warnings(output)).isEqualTo(2);
        assertThat(output.getAll()).doesNotContain(K1.getModulus().toString());
    }

    @Test
    void onlyRs256SigningKeysOfEnoughBitsAreKept() throws Exception {
        KeyPairGenerator ec = KeyPairGenerator.getInstance("EC");
        ec.initialize(256);
        KeyPair pair = ec.generateKeyPair();
        JWK ecKey = new ECKey.Builder(Curve.P_256, (ECPublicKey) pair.getPublic()).keyID("ec").build();
        JWK secret = new OctetSequenceKey.Builder(new byte[32]).keyID("oct").build();
        JWK encryption = new RSAKey.Builder(K2).keyID("enc").keyUse(KeyUse.ENCRYPTION).build();
        JWK rs512 = new RSAKey.Builder(K2).keyID("rs512").algorithm(JWSAlgorithm.RS512).build();
        JWK noKid = new RSAKey.Builder(K2).keyID(null).build();
        JWK noUseNoAlg = new RSAKey.Builder((RSAPublicKey) K2.toPublicKey()).keyID("plain").build();
        JWK small = rsa("small", 1024);
        String body = new JWKSet(List.of(K1, ecKey, secret, encryption, rs512, noKid, noUseNoAlg, small)).toString(false);

        Map<String, RSAKey> found = JwksKeys.usable(body);

        assertThat(found).containsOnlyKeys(K1.getKeyID(), "plain");
        assertThat(found.values()).allSatisfy(k -> assertThat(k.isPrivate()).isFalse());
    }

    @Test
    void aPrivateKeyInTheReplyIsKeptOnlyAsItsPublicHalf() throws Exception {
        KeyPairGenerator rsa = KeyPairGenerator.getInstance("RSA");
        rsa.initialize(2048);
        KeyPair pair = rsa.generateKeyPair();
        RSAKey withPrivate = new RSAKey.Builder((RSAPublicKey) pair.getPublic()).privateKey(pair.getPrivate())
                .keyID("p").build();

        RSAKey kept = JwksKeys.usable(new JWKSet(withPrivate).toString(false)).get("p");

        assertThat(kept.isPrivate()).isFalse();
    }

    @Test
    void theJwksAddressIsAccountsTarget() {
        GatewayProperties gateway = new GatewayProperties(Map.of("account", URI.create("http://localhost:"
                + ACCOUNT.port() + "/")), 1048576, 1, null, null);
        publish(K1);
        keys = new JwksKeys(gateway, new JwtProperties(new JwtProperties.Jwt(5, 900), new JwtProperties.Jwks(300, 30)),
                meters);

        assertThat(keys.fetch().block()).isTrue();
        ACCOUNT.verify(1, getRequestedFor(urlEqualTo("/.well-known/jwks.json")));

        GatewayProperties none = new GatewayProperties(Map.of(), 1048576, 1, null, null);
        assertThatThrownBy(() -> new JwksKeys(none, new JwtProperties(new JwtProperties.Jwt(5, 900),
                new JwtProperties.Jwks(300, 30)), meters)).hasMessageContaining("targets.account");
    }

    // ── helpers ───────────────────────────────────────────────────────────────

    private JwksKeys keys(long cacheSec) {
        return new JwksKeys(URI.create("http://localhost:" + ACCOUNT.port() + JwksKeys.PATH),
                new JwtProperties.Jwks(cacheSec, 30), Duration.ofMillis(200), clock, meters);
    }

    private JwksKeys loaded(long cacheSec) {
        JwksKeys loaded = keys(cacheSec);
        assertThat(loaded.fetch().block()).isTrue();
        return loaded;
    }

    private Optional<RSAKey> find(String kid) {
        return keys.find(kid).block(Duration.ofSeconds(5));
    }

    private static void publish(RSAKey... keys) {
        ACCOUNT.stubFor(get(JwksKeys.PATH).willReturn(jwks(keys)));
    }

    private static com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder jwks(RSAKey... keys) {
        List<JWK> list = new ArrayList<>(List.of(keys));
        return aResponse().withStatus(200).withHeader("Content-Type", "application/jwk-set+json")
                .withBody(new JWKSet(list).toString(true));
    }

    private static long warnings(CapturedOutput output) {
        return output.getAll().lines().filter(l -> l.contains("gateway.jwks_refresh_failed")).count();
    }

    static RSAKey rsa(String kid, int bits) {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(bits);
            KeyPair pair = generator.generateKeyPair();
            return new RSAKey.Builder((RSAPublicKey) pair.getPublic()).keyID(kid).keyUse(KeyUse.SIGNATURE)
                    .algorithm(new Algorithm("RS256")).build();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void await(BooleanSupplier condition) {
        long end = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > end) {
                throw new AssertionError("not within 10 s");
            }
            Mono.delay(Duration.ofMillis(50)).block();
        }
    }

    /** A clock the test moves. */
    static final class MovingClock extends Clock {

        private volatile Instant now;

        MovingClock(Instant now) {
            this.now = now;
        }

        void move(Duration by) {
            now = now.plus(by);
        }

        @Override
        public Instant instant() {
            return now;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }
    }
}
