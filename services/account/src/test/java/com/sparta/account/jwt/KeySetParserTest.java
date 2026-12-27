package com.sparta.account.jwt;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.KeyPair;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

import org.junit.jupiter.api.Test;

import com.nimbusds.jose.jwk.JWK;
import com.sparta.account.jwt.KeySetParser.InvalidKeySetException;
import com.sparta.account.jwt.SigningKey.State;

/** The key set rules (ACC-01 unit test "key set validation", §8.5): each rule with a set that passes and one that fails. */
class KeySetParserTest {

    static final KeyPair K1 = TestKeys.pair(2048);
    static final KeyPair K2 = TestKeys.pair(2048);
    static final KeyPair K3 = TestKeys.pair(2048);

    @Test
    void aFullSetIsRead() {
        Map<String, Object> next = TestKeys.entry("NEXT", K1, true);
        Map<String, Object> current = TestKeys.entry("CURRENT", K2, true);
        Map<String, Object> previous = TestKeys.entry("PREVIOUS", K3, false);

        KeySet set = KeySetParser.parse(TestKeys.json(previous, current, next));

        assertThat(set.current().kid()).hasToString((String) current.get("kid"));
        assertThat(set.current().hasPrivateKey()).isTrue();
        assertThat(set.current().createdAt()).isEqualTo(Instant.parse("2026-12-01T10:00:00Z"));
        assertThat(set.next()).get().extracting(SigningKey::kid).hasToString((String) next.get("kid"));
        assertThat(set.previous()).get().satisfies(key -> assertThat(key.hasPrivateKey()).isFalse());
        assertThat(set.keys()).extracting(SigningKey::state).containsExactly(State.NEXT, State.CURRENT, State.PREVIOUS);
        assertThat(set.publicJwks().getKeys()).extracting(JWK::getKeyID)
                .containsExactly((String) next.get("kid"), (String) current.get("kid"), (String) previous.get("kid"));
        assertThat(set.publicJwks().getKeys()).noneMatch(JWK::isPrivate);
    }

    @Test
    void onlyACurrentKeyIsEnough() {
        KeySet set = KeySetParser.parse(TestKeys.json(TestKeys.entry("CURRENT", K1, true)));

        assertThat(set.next()).isEmpty();
        assertThat(set.previous()).isEmpty();
        assertThat(set.publicJwks().getKeys()).hasSize(1);
    }

    @Test
    void previousMayKeepItsPrivateKeyFromStep2ToStep3() {
        KeySet set = KeySetParser.parse(TestKeys.json(TestKeys.entry("CURRENT", K1, true),
                TestKeys.entry("PREVIOUS", K2, true)));

        assertThat(set.previous()).get().satisfies(key -> assertThat(key.hasPrivateKey()).isTrue());
        assertThat(set.publicJwks().getKeys()).noneMatch(JWK::isPrivate);
    }

    @Test
    void aSetMadeByTheKeyScriptIsAccepted() throws Exception {   // scripts/ops/jwt-keys.py, used by up.sh and rotation
        KeySet set = KeySetParser.parse(keyScript(null, "init"));

        assertThat(set.current().hasPrivateKey()).isTrue();
        assertThat(set.current().kid().version()).isEqualTo(7);
        assertThat(set.keys()).hasSize(1);
    }

    @Test
    void everyRotationStepOfTheKeyScriptGivesASetAccountAccepts() throws Exception {   // rotate-jwt-key.sh's steps
        String one = keyScript(null, "init");
        String two = keyScript(one, "add-next");
        KeySet step1 = KeySetParser.parse(two);
        assertThat(step1.next().orElseThrow().kid()).isNotEqualTo(step1.current().kid());

        String three = keyScript(two, "promote", "--min-next-age-sec", "0");
        KeySet step2 = KeySetParser.parse(three);
        assertThat(step2.current().kid()).isEqualTo(step1.next().orElseThrow().kid());
        assertThat(step2.previous().orElseThrow().kid()).isEqualTo(step1.current().kid());
        assertThat(step2.previous().orElseThrow().hasPrivateKey()).isTrue();

        KeySet step3 = KeySetParser.parse(keyScript(three, "retire", "--promoted-at", Instant.now().toString(),
                "--min-wait-sec", "0"));
        assertThat(step3.previous().orElseThrow().hasPrivateKey()).isFalse();
        assertThat(step3.publicJwks().getKeys()).extracting(JWK::getKeyID)
                .containsExactlyInAnyOrder(step2.current().kid().toString(), step2.previous().orElseThrow().kid().toString());

        KeySet emergency = KeySetParser.parse(keyScript(null, "emergency"));
        assertThat(emergency.keys()).hasSize(1);
    }

    /** Runs scripts/ops/jwt-keys.py with the set on stdin (or none) and returns the set it prints. */
    private static String keyScript(String input, String... args) throws Exception {
        String python = System.getProperty("os.name").toLowerCase().startsWith("windows") ? "python" : "python3";
        Path script = Path.of(System.getProperty("sparta.repo.dir"), "scripts", "ops", "jwt-keys.py");
        java.util.List<String> command = new java.util.ArrayList<>(java.util.List.of(python, script.toString()));
        command.addAll(java.util.List.of(args));
        Process process = new ProcessBuilder(command).start();
        try (var stdin = process.getOutputStream()) {
            if (input != null) {
                stdin.write(input.getBytes(StandardCharsets.UTF_8));
            }
        }
        String json = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        String errors = new String(process.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(process.waitFor()).as(errors).isZero();
        return json;
    }

    @Test
    void notAJsonArrayOfKeysIsRefused() {
        refused("not json {", "the key set is not JSON");
        refused(null, "not a non-empty JSON array");
        refused("{}", "not a non-empty JSON array");
        refused("[]", "not a non-empty JSON array");
        refused("[1]", "entry 0 is not an object");
    }

    @Test
    void exactlyOneCurrentAndAtMostOneKeyPerState() {   // AC-4's rule: two CURRENT keys are refused
        refused(TestKeys.json(TestKeys.entry("NEXT", K1, true)), "no CURRENT key");
        refused(TestKeys.json(TestKeys.entry("CURRENT", K1, true), TestKeys.entry("CURRENT", K2, true)),
                "two CURRENT keys");
        refused(TestKeys.json(TestKeys.entry("CURRENT", K1, true), TestKeys.entry("NEXT", K2, true),
                TestKeys.entry("NEXT", K3, true)), "two NEXT keys");
        refused(TestKeys.json(TestKeys.entry("CURRENT", K1, true), TestKeys.entry("ACTIVE", K2, true)),
                "state is not NEXT, CURRENT or PREVIOUS");
    }

    @Test
    void theKidIsAUuidV7UsedOnce() {
        refusedWith(entry -> entry.put("kid", "k1"), "kid is not a UUID");
        refusedWith(entry -> entry.put("kid", UUID.randomUUID().toString()), "kid is not a UUIDv7");   // v4
        refusedWith(entry -> entry.put("kid", ((String) entry.get("kid")).toUpperCase()), "kid is not a UUIDv7");
        refusedWith(entry -> entry.remove("kid"), "kid is missing");

        Map<String, Object> current = TestKeys.entry("CURRENT", K1, true);
        Map<String, Object> next = TestKeys.entry("NEXT", K2, true);
        next.put("kid", current.get("kid"));
        publicJwk(next).put("kid", current.get("kid"));
        refused(TestKeys.json(current, next), "is used twice");
    }

    @Test
    void createdAtIsAnInstant() {
        refusedWith(entry -> entry.put("createdAt", "yesterday"), "createdAt is not an ISO-8601 instant");
        refusedWith(entry -> entry.remove("createdAt"), "createdAt is missing");
    }

    @Test
    void currentAndNextNeedTheirPrivateKey() {
        refused(TestKeys.json(TestKeys.entry("CURRENT", K1, false)), "a CURRENT key needs its privateKeyPem");
        refused(TestKeys.json(TestKeys.entry("CURRENT", K1, true), TestKeys.entry("NEXT", K2, false)),
                "a NEXT key needs its privateKeyPem");
    }

    @Test
    void thePrivateKeyIsPkcs8OfTheSamePair() {
        refusedWith(entry -> entry.put("privateKeyPem", TestKeys.pem(K2)), "is not the private key of publicJwk");
        refusedWith(entry -> entry.put("privateKeyPem", ((String) entry.get("privateKeyPem"))
                .replace("PRIVATE KEY", "RSA PRIVATE KEY")), "is not PKCS#8");
        refusedWith(entry -> entry.put("privateKeyPem", "-----BEGIN PRIVATE KEY-----\nbm90IGEga2V5\n"
                + "-----END PRIVATE KEY-----"), "is not an RSA private key");
        refusedWith(entry -> entry.put("privateKeyPem", 42), "privateKeyPem is not a string");
    }

    @Test
    void thePublicJwkHasOnlyThePublicPartsOfAnRs256SigningKeyOf2048Bits() {
        refusedWith(entry -> publicJwk(entry).put("d", "AQAB"), "must have exactly kty, n, e, kid, alg and use");
        refusedWith(entry -> publicJwk(entry).put("x5c", "x"), "must have exactly");
        refusedWith(entry -> publicJwk(entry).remove("alg"), "must have exactly");
        refusedWith(entry -> publicJwk(entry).put("kid", TestKeys.entry("CURRENT", K1, true).get("kid")),
                "publicJwk has another kid");
        refusedWith(entry -> publicJwk(entry).put("use", "enc"), "must be use sig, alg RS256");
        refusedWith(entry -> publicJwk(entry).put("alg", "RS512"), "must be use sig, alg RS256");
        refusedWith(entry -> publicJwk(entry).put("kty", "EC"), "is not an RSA JWK");
        refusedWith(entry -> entry.remove("publicJwk"), "publicJwk is missing");

        KeyPair small = TestKeys.pair(1024);
        refused(TestKeys.json(TestKeys.entry("CURRENT", small, true)), "the key has 1024 bits, not 2048");
    }

    @Test
    void aReasonNeverHoldsKeyMaterial() {   // never_log: private keys
        Map<String, Object> entry = TestKeys.entry("CURRENT", K1, true);
        entry.put("privateKeyPem", TestKeys.pem(K2));
        String otherKey = Base64.getEncoder().encodeToString(K2.getPrivate().getEncoded()).substring(0, 40);

        assertThatThrownBy(() -> KeySetParser.parse(TestKeys.json(entry)))
                .isInstanceOf(InvalidKeySetException.class).hasNoCause()
                .message().doesNotContain(otherKey).doesNotContain("MII").doesNotContain((String) publicJwk(entry).get("n"));
        assertThatThrownBy(() -> KeySetParser.parse("[{\"kid\": \"" + TestKeys.pem(K1) + "\"}"))
                .hasNoCause().message().isEqualTo("the key set is not JSON");
    }

    @Test
    void toStringNamesTheKeysOnly() {
        KeySet set = KeySetParser.parse(TestKeys.json(TestKeys.entry("CURRENT", K1, true),
                TestKeys.entry("PREVIOUS", K2, true)));
        String modulus = set.current().publicJwk().getModulus().toString();

        assertThat(set.toString()).startsWith("KeySet[CURRENT=").doesNotContain(modulus).doesNotContain("MII");
        assertThat(set.current().toString()).contains(set.current().kid().toString(), "with its private key")
                .doesNotContain(modulus).doesNotContain("MII");
    }

    // ---------- helpers ----------

    @SuppressWarnings("unchecked")
    private static Map<String, Object> publicJwk(Map<String, Object> entry) {
        return (Map<String, Object>) entry.get("publicJwk");
    }

    /** A CURRENT entry changed by {@code change} is refused with a reason containing {@code reason}. */
    private static void refusedWith(Consumer<Map<String, Object>> change, String reason) {
        Map<String, Object> entry = TestKeys.entry("CURRENT", K1, true);
        change.accept(entry);
        refused(TestKeys.json(entry), reason);
    }

    private static void refused(String json, String reason) {
        assertThatThrownBy(() -> KeySetParser.parse(json)).isInstanceOf(InvalidKeySetException.class)
                .hasNoCause().hasMessageContaining(reason);
    }
}
