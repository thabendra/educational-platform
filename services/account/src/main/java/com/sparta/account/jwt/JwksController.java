package com.sparta.account.jwt;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import com.nimbusds.jose.util.JSONObjectUtils;

/**
 * GET /.well-known/jwks.json (ACC-01, contracts/openapi/account-api.yaml getJwks): the public keys of NEXT, CURRENT
 * and PREVIOUS, so the gateway (GW-02) and Chat (CHT-08) check tokens without calling Account. Public, no token.
 * Each key has only kty, n, e, kid, alg and use: never a private part.
 *
 * <p>The document is built once per {@link KeySet} and then served from memory, so a flood of requests costs nothing
 * and the first request after a refresh already shows the new set. Readers may cache it for account.jwks.max-age-sec
 * (Cache-Control: public, max-age=300), the only cacheable reply of the API. The security headers of the contract are
 * the gateway's (GW-01), on every public reply. Off in migrate-only mode, like {@link KeySetLoader}.
 */
@RestController
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public final class JwksController {

    static final MediaType JWK_SET = MediaType.parseMediaType("application/jwk-set+json");   // RFC 7517

    private final KeySetLoader keys;
    private final String cacheControl;
    private volatile Document document;

    private record Document(KeySet keys, String json) {
    }

    public JwksController(KeySetLoader keys, AccountJwtProperties properties) {
        this.keys = keys;
        this.cacheControl = "public, max-age=" + properties.jwks().maxAgeSec();
    }

    @GetMapping("/.well-known/jwks.json")
    public ResponseEntity<String> jwks() {
        KeySet set = keys.current();
        Document served = document;
        if (served == null || served.keys() != set) {
            served = new Document(set, JSONObjectUtils.toJSONString(set.publicJwks().toJSONObject(true)));
            document = served;
        }
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, cacheControl).contentType(JWK_SET)
                .body(served.json());
    }
}
