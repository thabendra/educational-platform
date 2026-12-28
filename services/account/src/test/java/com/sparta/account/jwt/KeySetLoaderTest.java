package com.sparta.account.jwt;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

import com.sparta.account.jwt.AccountJwtProperties.Jwt;
import com.sparta.account.jwt.AccountJwtProperties.Jwks;
import com.sparta.account.jwt.AccountJwtProperties.Secrets;
import com.sparta.account.jwt.AccountJwtProperties.Token;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

/** Loading the key set at start and on every refresh (ACC-01 AC-4, AC-5; main flow 1 and 4). */
class KeySetLoaderTest {

    static final KeyPair K1 = TestKeys.pair(2048);
    static final KeyPair K2 = TestKeys.pair(2048);
    static final Instant CREATED = Instant.parse("2026-12-01T10:00:00Z");   // TestKeys.entry's createdAt

    @TempDir
    Path dir;
    Path file;
    SimpleMeterRegistry meters = new SimpleMeterRegistry();
    ListAppender<ILoggingEvent> logs = new ListAppender<>();
    Logger logger = (Logger) LoggerFactory.getLogger(KeySetLoader.class);

    Map<String, Object> current = TestKeys.entry("CURRENT", K1, true);
    Map<String, Object> next = TestKeys.entry("NEXT", K2, true);

    @BeforeEach
    void setUp() {
        file = dir.resolve("keys.json");
        logs.start();
        logger.addAppender(logs);
    }

    @AfterEach
    void tearDown() {
        logger.detachAppender(logs);
    }

    @Test
    void startsWithTheKeysOfTheFile() throws Exception {
        write(TestKeys.json(current, next));

        KeySetLoader loader = loader(1);

        assertThat(loader.current().current().kid()).hasToString((String) current.get("kid"));
        assertThat(loader.current().next()).isPresent();
        assertThat(kv(only("keys.loaded"))).containsEntry("currentKid", (String) current.get("kid"))
                .containsEntry("nextKid", (String) next.get("kid")).containsEntry("previousKid", "null");
    }

    @Test
    void noReadableSecretStopsTheStart() {   // AC-5
        assertThatThrownBy(() -> loader(1)).isInstanceOf(IllegalStateException.class)
                .hasMessage("Account can't start: the signing key set " + file + " can't be read (NoSuchFileException)");
    }

    @Test
    void anInvalidSecretStopsTheStart() throws Exception {
        write(TestKeys.json(TestKeys.entry("NEXT", K1, true)));

        assertThatThrownBy(() -> loader(1)).isInstanceOf(IllegalStateException.class)
                .hasMessage("Account can't start: the signing key set is invalid: no CURRENT key");
    }

    @Test
    void aChangedSetReplacesTheOldOneAtOnce() throws Exception {   // rotation step 2
        write(TestKeys.json(current, next));
        KeySetLoader loader = loader(1);
        KeySet before = loader.current();

        Map<String, Object> promoted = new HashMap<>(next);
        promoted.put("state", "CURRENT");
        Map<String, Object> retired = new HashMap<>(current);
        retired.put("state", "PREVIOUS");
        write(TestKeys.json(promoted, retired));
        loader.refresh();

        KeySet after = loader.current();
        assertThat(after).isNotSameAs(before);
        assertThat(after.current().kid()).hasToString((String) next.get("kid"));
        assertThat(after.previous()).get().extracting(SigningKey::kid).hasToString((String) current.get("kid"));
        assertThat(after.publicJwks().getKeys()).hasSize(2);
        assertThat(events("keys.loaded")).hasSize(2);
    }

    @Test
    void anUnchangedFileChangesNothing() throws Exception {
        write(TestKeys.json(current));
        KeySetLoader loader = loader(1);
        KeySet before = loader.current();

        loader.refresh();

        assertThat(loader.current()).isSameAs(before);
        assertThat(events("keys.loaded")).hasSize(1);
        assertThat(events("keys.invalid")).isEmpty();
    }

    @Test
    void twoCurrentKeysOnARefreshKeepTheOldSet() throws Exception {   // AC-4
        write(TestKeys.json(current));
        KeySetLoader loader = loader(1);
        KeySet before = loader.current();

        Map<String, Object> second = TestKeys.entry("CURRENT", K2, true);
        write(TestKeys.json(current, second));
        loader.refresh();

        assertThat(loader.current()).isSameAs(before);
        ILoggingEvent warn = only("keys.invalid");
        assertThat(warn.getLevel()).hasToString("WARN");
        assertThat(kv(warn)).containsEntry("reason", "two CURRENT keys").containsEntry("currentKid", (String) current.get("kid"));
        assertThat(meters.get("account.jwt.keys.invalid").counter().count()).isEqualTo(1);

        write(TestKeys.json(current));   // put right again: the same set as before, so nothing to load
        loader.refresh();
        assertThat(loader.current()).isSameAs(before);
    }

    @Test
    void aSecretThatCannotBeReadLaterKeepsTheKeys() throws Exception {
        write(TestKeys.json(current));
        KeySetLoader loader = loader(1);
        KeySet before = loader.current();

        Files.delete(file);
        loader.refresh();

        assertThat(loader.current()).isSameAs(before);
        assertThat(kv(only("keys.invalid"))).containsEntry("reason",
                "the key set file can't be read (NoSuchFileException)");
        assertThat(meters.get("account.jwt.keys.invalid").counter().count()).isEqualTo(1);
    }

    @Test
    void theMetricsShowTheStatesAndTheCurrentKeysAge() throws Exception {
        write(TestKeys.json(current, next));
        Clock tenDaysLater = Clock.fixed(CREATED.plus(Duration.ofDays(10)).plusSeconds(43_200), ZoneOffset.UTC);

        new KeySetLoader(properties(1), meters, provider(tenDaysLater));

        assertThat(meters.get("account.jwt.keys").tag("state", "NEXT").gauge().value()).isEqualTo(1);
        assertThat(meters.get("account.jwt.keys").tag("state", "CURRENT").gauge().value()).isEqualTo(1);
        assertThat(meters.get("account.jwt.keys").tag("state", "PREVIOUS").gauge().value()).isZero();
        assertThat(meters.get("account.jwt.current.key.age.days").gauge().value()).isEqualTo(10.5);
        assertThat(meters.get("account.jwt.keys.invalid").counter().count()).isZero();
    }

    @Test
    void theScheduleReadsTheFileAgainEveryRefreshInterval() throws Exception {
        write(TestKeys.json(current));
        KeySetLoader loader = loader(1);
        loader.start();
        try {
            assertThat(loader.isRunning()).isTrue();
            write(TestKeys.json(TestKeys.entry("CURRENT", K2, true)));

            long until = System.nanoTime() + Duration.ofSeconds(10).toNanos();
            while (events("keys.loaded").size() < 2 && System.nanoTime() < until) {
                Thread.sleep(50);
            }
            assertThat(loader.current().current().kid()).isNotEqualTo(UUID.fromString((String) current.get("kid")));
        } finally {
            loader.stop();
        }
        assertThat(loader.isRunning()).isFalse();
    }

    @Test
    void noLogLineHoldsKeyMaterial() throws Exception {   // never_log: private keys
        write(TestKeys.json(current, next));
        KeySetLoader loader = loader(1);
        Map<String, Object> wrongPair = new HashMap<>(current);
        wrongPair.put("privateKeyPem", TestKeys.pem(K2));
        write(TestKeys.json(wrongPair));
        loader.refresh();

        String modulus = loader.current().current().publicJwk().getModulus().toString();
        for (ILoggingEvent event : logs.list) {
            String line = event.getFormattedMessage() + kv(event);
            assertThat(line).doesNotContain("PRIVATE KEY").doesNotContain("MII").doesNotContain(modulus);
        }
        assertThat(events("keys.invalid")).hasSize(1);
    }

    // ---------- helpers ----------

    private void write(String json) throws Exception {
        Files.writeString(file, json);
    }

    private KeySetLoader loader(int refreshSec) {
        return new KeySetLoader(properties(refreshSec), meters, provider(Clock.systemUTC()));
    }

    private AccountJwtProperties properties(int refreshSec) {
        return new AccountJwtProperties(new Jwt(file.toString(), 90, 600), new Jwks(300), new Secrets(refreshSec), new Token(60));
    }

    private static ObjectProvider<Clock> provider(Clock clock) {
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        beans.addBean("clock", clock);
        return beans.getBeanProvider(Clock.class);
    }

    private List<ILoggingEvent> events(String event) {
        return logs.list.stream().filter(e -> event.equals(e.getMessage())).toList();
    }

    private ILoggingEvent only(String event) {
        assertThat(events(event)).hasSize(1);
        return events(event).getFirst();
    }

    private static Map<String, String> kv(ILoggingEvent event) {
        return event.getKeyValuePairs() == null ? Map.of() : event.getKeyValuePairs().stream()
                .collect(Collectors.toMap(pair -> pair.key, pair -> String.valueOf(pair.value)));
    }
}
