package com.sparta.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.InetSocketAddress;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.io.ClassPathResource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.ServerWebExchange;

import reactor.core.publisher.Mono;

/**
 * Web server calls (CR-27): with the right X-Sparta-Web-Key the client IP is the last address the web server put in
 * X-Forwarded-For; a missing or wrong key changes nothing, and a wrong one is logged. Two trusted hops here, so the
 * two rules give different addresses.
 */
@ExtendWith(OutputCaptureExtension.class)
class WebServerKeyTest {

    static final String FORWARDED = "1.1.1.1, 2.2.2.2, 9.9.9.9";

    static ForwardedHeadersFilter filter(String key) {
        return new ForwardedHeadersFilter(new GatewayProperties(Map.of(), 1048576, 2,
                new GatewayProperties.WebServer(key, "sparta/shared/web-gateway-key"), null));
    }

    /** The exchange the next filter gets. */
    static ServerWebExchange run(ForwardedHeadersFilter filter, String sentKey) {
        MockServerHttpRequest.BaseBuilder<?> request = MockServerHttpRequest.post("/v1/auth/login")
                .remoteAddress(new InetSocketAddress("10.0.0.7", 40000)).header("X-Forwarded-For", FORWARDED);
        if (sentKey != null) {
            request.header("X-Sparta-Web-Key", sentKey);
        }
        AtomicReference<ServerWebExchange> next = new AtomicReference<>();
        filter.filter(MockServerWebExchange.from(request), e -> {
            next.set(e);
            return Mono.empty();
        }).block();
        return next.get();
    }

    static String clientIp(ServerWebExchange exchange) {
        return exchange.getAttribute(ForwardedHeadersFilter.CLIENT_IP);
    }

    @Test
    void theRightKeyTrustsTheWebServersLastAddress(CapturedOutput output) {
        ServerWebExchange next = run(filter("s3cret-key"), "s3cret-key");

        assertThat(clientIp(next)).isEqualTo("9.9.9.9");
        assertThat(next.getRequest().getHeaders().get("X-Forwarded-For")).containsExactly("9.9.9.9");
        assertThat(next.getRequest().getHeaders().containsHeader("X-Sparta-Web-Key")).isFalse();
        assertThat(output).doesNotContain("gateway.web_key_invalid");
    }

    @Test
    void noKeyUsesTheNormalRuleQuietly(CapturedOutput output) {
        assertThat(clientIp(run(filter("s3cret-key"), null))).isEqualTo("2.2.2.2");
        assertThat(output).doesNotContain("gateway.web_key_invalid");
    }

    @Test
    void aWrongKeyIsIgnoredAndLoggedWithoutItsValue(CapturedOutput output) {
        ServerWebExchange next = run(filter("s3cret-key"), "guess");

        assertThat(clientIp(next)).isEqualTo("2.2.2.2");
        assertThat(next.getRequest().getHeaders().containsHeader("X-Sparta-Web-Key")).isFalse();
        assertThat(output).contains("gateway.web_key_invalid").doesNotContain("guess");
    }

    @Test
    void withoutAConfiguredKeyNoCallIsTheWebServers(CapturedOutput output) {
        assertThat(clientIp(run(filter(null), "anything"))).isEqualTo("2.2.2.2");
        assertThat(clientIp(run(filter(" "), " "))).isEqualTo("2.2.2.2");
        assertThat(output).contains("gateway.web_key_invalid");
    }

    @Test
    void theKeyComesFromTheEnvironmentVariableOfItsDoc() throws Exception {   // with the real application.yml
        StandardEnvironment environment = new StandardEnvironment();
        new YamlPropertySourceLoader().load("application.yml", new ClassPathResource("application.yml"))
                .forEach(environment.getPropertySources()::addLast);
        environment.getPropertySources().addFirst(new SystemEnvironmentPropertySource("env", Map.of(
                "SPARTA_GATEWAY_WEB_SERVER_KEY", "from-env", "SPARTA_GATEWAY_MAX_BODY_BYTES", "1048576",
                "SPARTA_GATEWAY_TRUSTED_PROXY_HOPS", "1")));

        GatewayProperties properties = Binder.get(environment).bind("sparta.gateway", GatewayProperties.class).get();

        assertThat(properties.webServer().key()).isEqualTo("from-env");
    }

    @Test
    void withoutTheVariableThereIsNoKey() throws Exception {
        StandardEnvironment environment = new StandardEnvironment();
        new YamlPropertySourceLoader().load("application.yml", new ClassPathResource("application.yml"))
                .forEach(environment.getPropertySources()::addLast);
        environment.getPropertySources().addFirst(new SystemEnvironmentPropertySource("env", Map.of(
                "SPARTA_GATEWAY_MAX_BODY_BYTES", "1048576", "SPARTA_GATEWAY_TRUSTED_PROXY_HOPS", "1")));

        GatewayProperties properties = Binder.get(environment).bind("sparta.gateway", GatewayProperties.class).get();

        assertThat(properties.webServer().hasKey()).isFalse();
    }

    @Test
    void theSettingsNeverPrintTheKey() {
        GatewayProperties properties = new GatewayProperties(Map.of(), 1048576, 1,
                new GatewayProperties.WebServer("s3cret-key", "sparta/shared/web-gateway-key"), null);

        assertThat(properties.toString()).doesNotContain("s3cret-key").contains("webServerKey=set");
    }
}
