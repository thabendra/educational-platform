package com.sparta.gateway;

import java.net.URI;
import java.text.ParseException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.SmartLifecycle;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.KeyUse;
import com.nimbusds.jose.jwk.RSAKey;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.netty.channel.ChannelOption;
import reactor.core.Disposable;
import reactor.core.publisher.Mono;
import reactor.netty.http.client.HttpClient;

/**
 * Account's public keys (GW-02, §8.5), by kid, in memory: the gateway checks tokens without calling Account.
 *
 * <ul>
 *   <li>Fetched from Account's /.well-known/jwks.json (sparta.gateway.targets.account, the Service the routes use)
 *       at start, then every gateway.jwks.cache-sec (300 s) by a timer, so a request never waits for it.</li>
 *   <li>An unknown kid fetches once more, at most once per gateway.jwks.refresh-min-interval-sec (30 s): a token
 *       of a just-rotated key works, and forged kids can't flood Account. Requests that come during a fetch share
 *       it.</li>
 *   <li>A failed fetch (Account down, past 2 s, not 2xx, not a JWKS, or no usable key) keeps the keys there are and
 *       is tried again every 5 s; WARN gateway.jwks_refresh_failed at most once a minute. With no keys at all,
 *       {@link #hasKeys()} is false: bearer routes answer 503 then, the rest of the gateway works (AC-8).</li>
 *   <li>Only RSA keys with a kid, use sig (or none), alg RS256 (or none) and at least 2048 bits are kept; anything
 *       else in the set is skipped, so no other kind of key can ever check a token.</li>
 * </ul>
 * Metrics: gateway_jwks_refresh_total{result=ok|failed}, gateway_jwks_keys.
 */
@Component
public final class JwksKeys implements SmartLifecycle {   // final: the gauge holds this

    static final String PATH = "/.well-known/jwks.json";
    /** Tells the gateway's own fetches from the JWKS calls it routes for clients (the same path). */
    static final String USER_AGENT = "sparta-gateway-jwks";
    static final Duration FETCH_TIMEOUT = Duration.ofSeconds(2);
    static final Duration WARN_EVERY = Duration.ofMinutes(1);
    static final String REFRESH_METRIC = "gateway.jwks.refresh";
    static final String KEYS_METRIC = "gateway.jwks.keys";
    private static final int MIN_RSA_BITS = 2048;
    private static final Logger log = LoggerFactory.getLogger(JwksKeys.class);

    private final URI jwks;
    private final JwtProperties.Jwks settings;
    private final Duration retry;
    private final Clock clock;
    private final WebClient client;
    private final Counter refreshed;
    private final Counter failed;

    private volatile Map<String, RSAKey> keys = Map.of();
    private final AtomicReference<Mono<Boolean>> fetching = new AtomicReference<>();
    private volatile Instant lastUnknownKidFetch = Instant.MIN;
    private volatile Instant lastWarning = Instant.MIN;
    private volatile Disposable timer;

    @Autowired
    public JwksKeys(GatewayProperties gateway, JwtProperties properties, MeterRegistry meters) {
        this(jwksUri(gateway), properties.jwks(), Duration.ofSeconds(5), Clock.systemUTC(), meters);
    }

    /** For tests: another retry pause and clock. */
    JwksKeys(URI jwks, JwtProperties.Jwks settings, Duration retry, Clock clock, MeterRegistry meters) {
        this.jwks = jwks;
        this.settings = settings;
        this.retry = retry;
        this.clock = clock;
        this.client = WebClient.builder()
                .clientConnector(new ReactorClientHttpConnector(HttpClient.create()
                        .responseTimeout(FETCH_TIMEOUT)
                        .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, (int) FETCH_TIMEOUT.toMillis())))
                .defaultHeader(HttpHeaders.USER_AGENT, USER_AGENT)
                .build();
        this.refreshed = Counter.builder(REFRESH_METRIC).tag("result", "ok")
                .description("Fetches of Account's JWKS").register(meters);
        this.failed = Counter.builder(REFRESH_METRIC).tag("result", "failed")
                .description("Fetches of Account's JWKS").register(meters);
        Gauge.builder(KEYS_METRIC, this, k -> k.keys.size()).description("Account's public keys the gateway holds")
                .register(meters);
    }

    private static URI jwksUri(GatewayProperties gateway) {
        URI account = gateway.targets().get("account");
        if (account == null) {
            throw new IllegalArgumentException("sparta.gateway.targets.account must be set (the JWKS comes from it)");
        }
        return URI.create(account.toString().replaceAll("/+$", "") + PATH);
    }

    /** Whether any key is there: none only while no fetch has worked yet. */
    public boolean hasKeys() {
        return !keys.isEmpty();
    }

    /**
     * The key of kid. Unknown: joins the fetch going on, or starts one if the last unknown-kid fetch was at least
     * refresh-min-interval ago, and looks again after it; otherwise empty at once.
     */
    public Mono<Optional<RSAKey>> find(String kid) {
        RSAKey known = keys.get(kid);
        if (known != null) {
            return Mono.just(Optional.of(known));
        }
        Mono<Boolean> running = fetching.get();
        if (running == null) {
            synchronized (this) {   // one caller decides; the others then join its fetch
                running = fetching.get();
                if (running == null) {
                    Instant now = clock.instant();
                    if (lastUnknownKidFetch.plus(settings.refreshMinInterval()).isAfter(now)) {
                        return Mono.just(Optional.empty());
                    }
                    lastUnknownKidFetch = now;
                    running = fetch();
                }
            }
        }
        return running.map(ok -> Optional.ofNullable(keys.get(kid)));
    }

    /** One fetch; every caller during it gets the same one. True when it worked. */
    Mono<Boolean> fetch() {
        while (true) {
            Mono<Boolean> running = fetching.get();
            if (running != null) {
                return running;
            }
            AtomicReference<Mono<Boolean>> self = new AtomicReference<>();
            // Done: no longer the fetch to join, before its result reaches anyone (doFinally would be after), so
            // whoever comes next starts a fetch of their own. load() never fails: it gives false instead.
            Mono<Boolean> fresh = Mono.defer(this::load)
                    .doOnSuccess(ok -> fetching.compareAndSet(self.get(), null))
                    .doOnCancel(() -> fetching.compareAndSet(self.get(), null))
                    .cache();
            self.set(fresh);
            if (fetching.compareAndSet(null, fresh)) {
                return fresh;
            }
        }
    }

    private Mono<Boolean> load() {
        return client.get().uri(jwks).accept(MediaType.APPLICATION_JSON, MediaType.parseMediaType("application/jwk-set+json"))
                .retrieve()
                .bodyToMono(String.class)
                .timeout(FETCH_TIMEOUT)
                .map(JwksKeys::usable)
                .map(found -> {
                    keys = found;
                    refreshed.increment();
                    return true;
                })
                .onErrorResume(e -> {
                    failed.increment();
                    warn(e);
                    return Mono.just(false);
                });
    }

    /** The usable keys of a JWKS reply; none is a failure, so the keys there are stay. */
    static Map<String, RSAKey> usable(String body) {
        JWKSet set;
        try {
            set = JWKSet.parse(body);
        } catch (ParseException e) {
            throw new IllegalStateException("the reply is not a JWKS", e);
        }
        Map<String, RSAKey> found = new HashMap<>();
        for (JWK jwk : set.getKeys()) {
            if (jwk instanceof RSAKey rsa && rsa.getKeyID() != null && !rsa.getKeyID().isBlank()
                    && (rsa.getKeyUse() == null || KeyUse.SIGNATURE.equals(rsa.getKeyUse()))
                    && (rsa.getAlgorithm() == null || JWSAlgorithm.RS256.equals(rsa.getAlgorithm()))
                    && rsa.size() >= MIN_RSA_BITS && readable(rsa)) {
                found.put(rsa.getKeyID(), rsa.toPublicJWK());
            }
        }
        if (found.isEmpty()) {
            throw new IllegalStateException("the JWKS has no usable RS256 key");
        }
        return Map.copyOf(found);
    }

    private static boolean readable(RSAKey rsa) {
        try {
            rsa.toRSAPublicKey();
            return true;
        } catch (JOSEException e) {
            return false;
        }
    }

    private void warn(Throwable e) {
        Instant now = clock.instant();
        if (lastWarning.plus(WARN_EVERY).isAfter(now)) {
            return;
        }
        lastWarning = now;
        log.atWarn()
                .addKeyValue("event", "gateway.jwks_refresh_failed")
                .addKeyValue("error", e.getClass().getSimpleName() + ": " + e.getMessage())
                .addKeyValue("keys", keys.size())
                .log("Account's JWKS could not be fetched; the keys there are stay");
    }

    /** The timer: a fetch now, then every cache-sec after one that worked, every 5 s after one that failed. */
    private void tick(Duration delay) {
        timer = Mono.delay(delay)
                .then(Mono.defer(this::fetch))
                .subscribe(ok -> {
                    if (isRunning()) {
                        tick(ok ? settings.cache() : retry);
                    }
                });
    }

    @Override
    public synchronized void start() {
        if (timer == null) {
            tick(Duration.ZERO);
        }
    }

    @Override
    public synchronized void stop() {
        if (timer != null) {
            Disposable running = timer;
            timer = null;
            running.dispose();
        }
    }

    @Override
    public boolean isRunning() {
        return timer != null;
    }
}
