package com.sparta.gateway;

import java.text.ParseException;
import java.time.Clock;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.crypto.RSASSAVerifier;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.util.Base64URL;
import com.nimbusds.jose.util.JSONObjectUtils;
import com.nimbusds.jwt.SignedJWT;

/**
 * The rules of an access token (GW-02, NFR-SE-15, NFR-SE-19), in two parts so the key can be found in between:
 * {@link #read} takes the Authorization header and checks the token's form and header (alg RS256, a kid);
 * {@link #verify} checks the signature with the key of that kid, then the claims. Account signs the tokens (ACC-01).
 *
 * <p>Nimbus JOSE JWT does the parsing and the RS256 check, the library Spring Security's JWT decoder uses inside;
 * the rules around it are the gateway's own, so that every failure gets the same reply and only the metric says why.
 * Nothing here logs: a token never appears in a log (NFR-SE-18).
 */
public final class TokenChecker {

    /** The longest token (NFR-SE-19: over 1 KB is refused); Account's are about 400 characters. */
    static final int MAX_TOKEN_CHARS = 1024;

    private static final String SCHEME = "Bearer ";
    // The signature may be empty (alg none has none): refused then as alg or signature, like every other bad token.
    private static final Pattern COMPACT_JWS = Pattern.compile("[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]*");
    private static final Pattern UUID_TEXT =
            Pattern.compile("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");
    private static final Set<String> CLAIMS = Set.of("sub", "role", "exp");
    private static final Set<String> ROLES = Set.of("CUSTOMER", "VENDOR", "SUPER_ADMIN");

    /** Why a token was refused: the tag of gateway_jwt_rejected_total{reason}, never told to the caller. */
    public enum Reason {
        MISSING, MALFORMED, ALG, KID, SIGNATURE, CLAIMS, EXPIRED, TOO_LONG;

        public String tag() {
            return name().toLowerCase(Locale.ROOT);
        }

        /** No usable header at all (WWW-Authenticate: Bearer), or a token that is bad (Bearer error="invalid_token"). */
        public boolean invalidToken() {
            return this != MISSING && this != MALFORMED;
        }
    }

    /** What {@link #read} gives: a token to verify, or a refusal. */
    public sealed interface Read permits Unverified, Rejected {
    }

    /** What {@link #verify} gives: the token's identity, or a refusal. */
    public sealed interface Result permits Accepted, Rejected {
    }

    /** A token of the right form and header, not yet checked: find the key of kid, then {@link #verify}. */
    public record Unverified(SignedJWT jwt, String kid) implements Read {
    }

    /** A checked token: the identity the services get (X-User-Id, X-Role, X-Token-Exp). */
    public record Accepted(UUID userId, String role, long exp) implements Result {
    }

    public record Rejected(Reason reason) implements Read, Result {
    }

    private final JwtProperties.Jwt settings;
    private final Clock clock;

    public TokenChecker(JwtProperties.Jwt settings, Clock clock) {
        this.settings = settings;
        this.clock = clock;
    }

    /** Steps 1 and 2: exactly one header "Bearer &lt;token&gt;", the token at most 1 KB, alg RS256 and a kid. */
    public Read read(List<String> authorization) {
        if (authorization == null || authorization.isEmpty()) {
            return new Rejected(Reason.MISSING);
        }
        if (authorization.size() > 1 || !authorization.getFirst().startsWith(SCHEME)) {
            return new Rejected(Reason.MALFORMED);
        }
        String token = authorization.getFirst().substring(SCHEME.length());
        if (token.length() > MAX_TOKEN_CHARS) {
            return new Rejected(Reason.TOO_LONG);
        }
        if (!COMPACT_JWS.matcher(token).matches()) {
            return new Rejected(Reason.MALFORMED);
        }
        Map<String, Object> header;
        try {   // read before Nimbus does: it refuses alg none as unreadable, and that is a reason of its own
            header = JSONObjectUtils.parse(new Base64URL(token.substring(0, token.indexOf('.'))).decodeToString());
        } catch (ParseException e) {
            return new Rejected(Reason.MALFORMED);
        }
        if (!"RS256".equals(header.get("alg"))) {
            return new Rejected(Reason.ALG);
        }
        if (!(header.get("kid") instanceof String kid) || kid.isBlank()) {
            return new Rejected(Reason.KID);
        }
        if (token.endsWith(".")) {   // no signature: no key can make it good, and Nimbus won't parse it
            return new Rejected(Reason.SIGNATURE);
        }
        try {
            return new Unverified(SignedJWT.parse(token), kid);
        } catch (ParseException e) {
            return new Rejected(Reason.MALFORMED);
        }
    }

    /**
     * Steps 4 and 5: the RS256 signature with the public key of the token's kid, then the claims: exactly sub (a
     * UUID), role (CUSTOMER, VENDOR or SUPER_ADMIN) and exp (whole epoch seconds, after now less the clock skew and
     * at most max-lifetime ahead).
     */
    public Result verify(Unverified token, RSAKey key) {
        try {
            if (!token.jwt().verify(new RSASSAVerifier(key))) {
                return new Rejected(Reason.SIGNATURE);
            }
        } catch (JOSEException | IllegalStateException e) {   // a key Nimbus can't use, a header it won't verify
            return new Rejected(Reason.SIGNATURE);
        }
        Map<String, Object> claims = token.jwt().getPayload().toJSONObject();
        if (claims == null || !claims.keySet().equals(CLAIMS)
                || !(claims.get("sub") instanceof String sub) || !UUID_TEXT.matcher(sub).matches()
                || !(claims.get("role") instanceof String role) || !ROLES.contains(role)
                || !(claims.get("exp") instanceof Number number) || !isWhole(number)) {
            return new Rejected(Reason.CLAIMS);
        }
        long exp = number.longValue();
        long now = clock.instant().getEpochSecond();
        if (exp + settings.clockSkewSec() <= now) {
            return new Rejected(Reason.EXPIRED);
        }
        if (exp > now + settings.maxLifetimeSec()) {
            return new Rejected(Reason.CLAIMS);
        }
        return new Accepted(UUID.fromString(sub), role, exp);
    }

    private static boolean isWhole(Number number) {
        return number instanceof Long || number instanceof Integer;
    }
}
