package com.sparta.account.jwt;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

import java.io.IOException;
import java.net.URI;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.KeyPair;
import java.text.ParseException;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.proc.JWSVerificationKeySelector;
import com.nimbusds.jose.proc.SecurityContext;
import com.nimbusds.jwt.SignedJWT;
import com.nimbusds.jwt.proc.DefaultJWTProcessor;

/**
 * ACC-01 AC-3 and AC-6: a real Account (its key file re-read every second) and a token checker that works like the
 * gateway at its worst (GW-02): it knows only the JWKS it fetched last, fetched again once per cache period and never
 * because of an unknown kid. The waits are the cluster's, scaled down in the same order: Account's refresh 1 s for
 * account.secrets.refresh-sec (300 s), the checker's cache 3 s for gateway.jwks.cache-sec (300 s). On a cluster
 * scripts/ops/rotate-jwt-key.sh waits the same way (step 2 only once Account publishes NEXT, then one cache period).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.flyway.enabled=true",
        "spring.grpc.server.port=0",
        "SPRING_DATASOURCE_PASSWORD=set-by-service-connection",
        "sparta.account.secrets.refresh-sec=1",
})
@Testcontainers
class KeyRotationTest {

    static final Duration CACHE = Duration.ofSeconds(3);
    static final Duration MARGIN = Duration.ofMillis(700);
    static final Path FILE = newFile();

    @Container
    @ServiceConnection
    static PostgreSQLContainer db = new PostgreSQLContainer("postgres:17-alpine");

    @DynamicPropertySource
    static void signingKeys(DynamicPropertyRegistry registry) {
        registry.add("sparta.account.jwt.key-set-file", FILE::toString);
    }

    @LocalServerPort
    int port;

    @Autowired
    KeySetLoader loader;

    @Autowired
    TokenIssuer issuer;

    KeyPair k1;
    Map<String, Object> current;
    ExecutorService background;

    @BeforeEach
    void oneCurrentKey() throws IOException {
        k1 = TestKeys.pair(2048);
        current = TestKeys.entry("CURRENT", k1, true);
        write(current);
        loader.refresh();
        background = Executors.newSingleThreadExecutor();
    }

    @AfterEach
    void stop() {
        background.shutdownNow();
    }

    @Test
    void aRotationWithTheWaitsRefusesNoToken() throws Exception {   // AC-3
        Gateway gateway = new Gateway(jwksUrl(), CACHE, true);
        Checker checker = new Checker(gateway);
        Future<?> running = background.submit(checker);
        await(Duration.ofSeconds(5), () -> checker.checked() > 20);

        Map<String, Object> next = TestKeys.entry("NEXT", TestKeys.pair(2048), true);   // step 1
        write(next, current);
        await(Duration.ofSeconds(10), () -> published().contains(kid(next)));          // Account publishes NEXT...
        Thread.sleep(CACHE.plus(MARGIN).toMillis());                                   // ...and every cache has it

        next.put("state", "CURRENT");                                                  // step 2
        current.put("state", "PREVIOUS");
        write(next, current);
        await(Duration.ofSeconds(10), () -> checker.signedWith(kid(next)));
        Thread.sleep(CACHE.toMillis());                                                // old tokens checked again

        current.remove("privateKeyPem");                                               // step 3
        write(next, current);
        Thread.sleep(Duration.ofSeconds(2).plus(CACHE).toMillis());

        checker.stop();
        running.get();
        assertThat(checker.refusals()).as("tokens the gateway refused during the rotation").isEmpty();
        assertThat(checker.kids()).containsExactlyInAnyOrder(kid(current), kid(next));
        assertThat(checker.checked()).isGreaterThan(100);
    }

    @Test
    void withoutTheWaitTheCheckerCanRefuseTokens() throws Exception {   // the check above can fail
        Gateway gateway = new Gateway(jwksUrl(), Duration.ofSeconds(10), true);
        gateway.fetch();                                                               // cached: k1 only

        Map<String, Object> next = TestKeys.entry("NEXT", TestKeys.pair(2048), true);
        next.put("state", "CURRENT");                                                  // steps 1 and 2 at once
        current.put("state", "PREVIOUS");
        write(next, current);
        await(Duration.ofSeconds(5), () -> kidOf(issuer.issue(UUID.randomUUID(), Role.CUSTOMER).token())
                .equals(kid(next)));

        assertThat(gateway.refusal(issuer.issue(UUID.randomUUID(), Role.CUSTOMER).token()))
                .hasValueSatisfying(reason -> assertThat(reason).contains("no matching key"));
    }

    @Test
    void afterAnEmergencyATokenOfTheRemovedKeyIsRefused() throws Exception {   // AC-6
        Gateway gateway = new Gateway(jwksUrl(), CACHE, false);   // exp not checked: the key alone decides
        gateway.fetch();
        String leaked = issuer.issue(UUID.randomUUID(), Role.CUSTOMER).token();
        assertThat(gateway.refusal(leaked)).isEmpty();

        Map<String, Object> fresh = TestKeys.entry("CURRENT", TestKeys.pair(2048), true);
        write(fresh);                                                                  // rotate-jwt-key.sh --emergency
        await(Duration.ofSeconds(5), () -> !published().contains(kid(current)));
        Thread.sleep(CACHE.plus(MARGIN).toMillis());   // on a cluster: 60 s token + 300 s refresh + 300 s cache

        assertThat(gateway.refusal(leaked)).hasValueSatisfying(reason -> assertThat(reason).contains("no matching key"));
        String renewed = issuer.issue(UUID.randomUUID(), Role.CUSTOMER).token();       // sessions stay: new tokens
        assertThat(kidOf(renewed)).isEqualTo(kid(fresh));
        assertThat(gateway.refusal(renewed)).isEmpty();
    }

    /** The gateway at its worst: the JWKS it fetched last, fetched again only after the cache period. */
    static final class Gateway {

        private final URL jwks;
        private final Duration cache;
        private final DefaultJWTProcessor<SecurityContext> processor = new DefaultJWTProcessor<>();
        private volatile JWKSet keys;
        private volatile long fetchedAt;

        Gateway(URL jwks, Duration cache, boolean checkExpiry) {
            this.jwks = jwks;
            this.cache = cache;
            processor.setJWSKeySelector(new JWSVerificationKeySelector<>(JWSAlgorithm.RS256,
                    (selector, context) -> selector.select(keys())));
            if (!checkExpiry) {
                processor.setJWTClaimsSetVerifier((claims, context) -> { });
            }
        }

        synchronized void fetch() throws IOException, ParseException {
            keys = JWKSet.load(jwks, 2000, 2000, 50_000);
            fetchedAt = System.nanoTime();
        }

        private synchronized JWKSet keys() {
            if (keys == null || System.nanoTime() - fetchedAt >= cache.toNanos()) {
                try {
                    fetch();
                } catch (IOException | ParseException e) {
                    throw new IllegalStateException("can't read the JWKS", e);
                }
            }
            return keys;
        }

        /** Why the token is refused, or empty when it is accepted. */
        Optional<String> refusal(String token) {
            try {
                processor.process(token, null);
                return Optional.empty();
            } catch (Exception e) {
                return Optional.of(String.valueOf(e.getMessage()));
            }
        }
    }

    /** Issues a token every 20 ms and checks it at once and again 2 s later, like a client still holding it. */
    final class Checker implements Runnable {

        private final Gateway gateway;
        private final AtomicBoolean running = new AtomicBoolean(true);
        private final List<String> refusals = new CopyOnWriteArrayList<>();
        private final Set<String> kids = ConcurrentHashMap.newKeySet();
        private volatile int checked;

        Checker(Gateway gateway) {
            this.gateway = gateway;
        }

        private record Held(String token, long issuedAt) { }

        @Override
        public void run() {
            Deque<Held> held = new ArrayDeque<>();
            while (running.get()) {
                String token = issuer.issue(UUID.randomUUID(), Role.CUSTOMER).token();
                kids.add(kidOf(token));
                check(token, "new");
                held.addLast(new Held(token, System.nanoTime()));
                while (!held.isEmpty() && System.nanoTime() - held.peekFirst().issuedAt() >= Duration.ofSeconds(2).toNanos()) {
                    check(held.removeFirst().token(), "2 s old");
                }
                try {
                    Thread.sleep(20);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }

        private void check(String token, String age) {
            gateway.refusal(token).ifPresent(reason -> refusals.add(age + " token of " + kidOf(token) + ": " + reason));
            checked++;
        }

        void stop() {
            running.set(false);
        }

        int checked() {
            return checked;
        }

        boolean signedWith(String kid) {
            return kids.contains(kid);
        }

        Set<String> kids() {
            return kids;
        }

        List<String> refusals() {
            return refusals;
        }
    }

    @SafeVarargs
    @SuppressWarnings("varargs")   // only read, handed on to TestKeys.json
    private static void write(Map<String, Object>... entries) throws IOException {   // a move: never half a file
        Path temporary = Files.createTempFile(FILE.getParent(), "keys", ".json");
        Files.writeString(temporary, TestKeys.json(entries));
        Files.move(temporary, FILE, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }

    private Set<String> published() {
        try {
            return Set.copyOf(JWKSet.load(jwksUrl(), 2000, 2000, 50_000).getKeys().stream().map(JWK::getKeyID).toList());
        } catch (IOException | ParseException e) {
            return Set.of();
        }
    }

    private URL jwksUrl() {
        try {
            return URI.create("http://localhost:" + port + "/.well-known/jwks.json").toURL();
        } catch (java.net.MalformedURLException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String kid(Map<String, Object> entry) {
        return (String) entry.get("kid");
    }

    private static String kidOf(String token) {
        try {
            return SignedJWT.parse(token).getHeader().getKeyID();
        } catch (ParseException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void await(Duration max, BooleanSupplier condition) throws InterruptedException {
        long end = System.nanoTime() + max.toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > end) {
                fail("not within " + max);
            }
            Thread.sleep(50);
        }
    }

    private static Path newFile() {   // its own folder: write() moves a new file over it, like Kubernetes swaps it
        try {
            Path file = Files.createTempDirectory("key-rotation").resolve("keys.json");
            Files.writeString(file, TestKeys.json(TestKeys.entry("CURRENT", TestKeys.pair(2048), true)));
            return file;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
