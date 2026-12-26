package com.sparta.gateway;

import java.net.URI;
import java.util.Map;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The gateway's settings (sparta.gateway.*, defaults in contracts/config/config-catalogue.yaml).
 *
 * @param targets          each route target's base URL, by service name (http://account:8080 in the cluster)
 * @param maxBodyBytes     the largest request body (1 MB, common.yaml x-transport-policy)
 * @param trustedProxyHops how many X-Forwarded-For entries, from the right, our own proxies added (1)
 * @param webServer        the web server's calls from inside the cluster (CR-27)
 * @param cors             the browser origins allowed to call the API (only the web app's; locally also
 *                         http://localhost:3000, the chart's values-local.yaml)
 */
@ConfigurationProperties("sparta.gateway")
public record GatewayProperties(Map<String, URI> targets, long maxBodyBytes, int trustedProxyHops,
        WebServer webServer, Cors cors) {

    /** @param allowedOrigins exact origins (scheme://host[:port]); no wildcard */
    public record Cors(java.util.List<String> allowedOrigins) {

        public Cors {
            allowedOrigins = allowedOrigins == null ? java.util.List.of() : java.util.List.copyOf(allowedOrigins);
        }
    }

    /**
     * @param key       the key the web server sends as X-Sparta-Web-Key: the secret sparta/shared/web-gateway-key,
     *                  given as the environment variable SPARTA_GATEWAY_WEB_SERVER_KEY (never in a file; application.yml
     *                  names the variable). Empty: no call is taken as the web server's.
     * @param keySecret the secret's name in Secrets Manager (catalogue: sparta/shared/web-gateway-key)
     */
    public record WebServer(String key, String keySecret) {

        public boolean hasKey() {
            return key != null && !key.isBlank();
        }
    }

    public GatewayProperties {
        targets = targets == null ? Map.of() : Map.copyOf(targets);
        webServer = webServer == null ? new WebServer(null, null) : webServer;
        cors = cors == null ? new Cors(null) : cors;
        if (maxBodyBytes <= 0) {
            throw new IllegalArgumentException("sparta.gateway.max-body-bytes must be above 0");
        }
        if (trustedProxyHops < 0) {
            throw new IllegalArgumentException("sparta.gateway.trusted-proxy-hops must be 0 or more");
        }
    }

    @Override
    public String toString() {   // never the key
        return "GatewayProperties[targets=" + targets + ", maxBodyBytes=" + maxBodyBytes + ", trustedProxyHops="
                + trustedProxyHops + ", webServerKey=" + (webServer.hasKey() ? "set" : "none") + ", cors=" + cors + "]";
    }
}
