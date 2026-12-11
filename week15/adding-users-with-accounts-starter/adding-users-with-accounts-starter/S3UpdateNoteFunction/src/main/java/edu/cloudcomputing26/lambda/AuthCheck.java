package edu.cloudcomputing26.lambda;

import java.math.BigInteger;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.RSAPublicKeySpec;
import java.time.Duration;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwsHeader;
import io.jsonwebtoken.Jws;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.SigningKeyResolverAdapter;

/**
 * Replaces the shared-secret scheme every function in this app used
 * before "Adding Users with Accounts": instead of asking a separate
 * "CheckTokenIsValid" Lambda whether a shared token string is correct,
 * this class verifies a Cognito-issued JWT (a signed, self-contained
 * proof of identity) ENTIRELY LOCALLY — no network call per request,
 * because the token itself carries everything needed to verify it,
 * plus Cognito's public signing keys, fetched once and cached.
 *
 * Same "duplicated small file" tradeoff as every earlier version of
 * this class — each function deploys as its own independent .jar.
 *
 * What changed, concretely: the old isAuthorized(...) only ever
 * answered yes/no. This version answers "yes, and here's WHO" in one
 * call — verifiedUsername(...) returns the caller's Cognito username
 * (the JWT's "sub" claim, a stable per-user ID) on success, or null on
 * any failure. Getting the identity back is not extra work bolted on
 * afterward; it falls out of the verification itself, because a valid
 * JWT's claims ARE the identity, once you've confirmed nobody tampered
 * with them.
 */
final class AuthCheck {

    private static final String USER_POOL_ID = "ap-southeast-1_kCmmw7qCF";
    private static final String APP_CLIENT_ID = "5jmu92lik4kb5889hqqrmltheu";
    private static final String REGION = "ap-southeast-1";
    private static final String ISSUER =
            "https://cognito-idp." + REGION + ".amazonaws.com/" + USER_POOL_ID;
    private static final String JWKS_URL = ISSUER + "/.well-known/jwks.json";

    private static final String HEADER_NAME = "authorization";
    private static final String HEADER_PREFIX = "Bearer ";

    /**
     * Cognito's public signing keys, fetched once per execution
     * environment and reused across every warm invocation — same
     * "build the expensive thing once, in a static field" pattern as
     * every AWS SDK client in this app, just applied to a plain HTTPS
     * fetch instead of an SDK client builder. Keyed by "kid" (key ID),
     * since Cognito can have more than one active signing key at once
     * (key rotation) and a token's header says which one signed it.
     */
    private static final Map<String, PublicKey> SIGNING_KEYS = fetchSigningKeys();

    /**
     * Returns the caller's verified Cognito username (the JWT "sub"
     * claim) if the Authorization header carries a valid, unexpired,
     * correctly-signed, correctly-issued token for this app's user
     * pool and app client — or null for anything else (missing
     * header, expired token, wrong signature, wrong issuer/audience,
     * tampered claims). Fails closed: any verification exception is
     * treated as "not authorized," never silently ignored.
     */
    static String verifiedUsername(Map<String, String> headers) {
        if (headers == null) {
            return null;
        }
        String header = headers.get(HEADER_NAME);
        if (header == null || !header.startsWith(HEADER_PREFIX)) {
            return null;
        }
        return verifiedUsername(header.substring(HEADER_PREFIX.length()));
    }

    static String verifiedUsername(String jwt) {
        try {
            Jws<Claims> parsed = Jwts.parserBuilder()
                    .setSigningKeyResolver(new SigningKeyResolverAdapter() {
                        @Override
                        public java.security.Key resolveSigningKey(JwsHeader header, Claims claims) {
                            String keyId = header.getKeyId();
                            PublicKey key = SIGNING_KEYS.get(keyId);
                            if (key == null) {
                                throw new JwtException("Unknown signing key id: " + keyId);
                            }
                            return key;
                        }
                    })
                    .requireIssuer(ISSUER)
                    .build()
                    .parseClaimsJws(jwt);

            Claims claims = parsed.getBody();

            // Cognito ID tokens carry the app client ID in "aud";
            // access tokens carry it in "client_id" instead — check
            // both, since either token type is a reasonable choice for
            // a caller to send and this app doesn't prescribe which.
            String audience = claims.get("aud", String.class);
            String clientId = claims.get("client_id", String.class);
            if (!APP_CLIENT_ID.equals(audience) && !APP_CLIENT_ID.equals(clientId)) {
                return null;
            }

            return claims.getSubject();

        } catch (JwtException | IllegalArgumentException e) {
            // Fail closed: an expired token, a bad signature, a
            // tampered payload, or any other verification failure all
            // land here and are treated identically — "not
            // authorized," with no partial trust extended to a token
            // that almost checked out.
            return null;
        }
    }

    /** Convenience for call sites that only need a yes/no answer. */
    static boolean isAuthorized(Map<String, String> headers) {
        return verifiedUsername(headers) != null;
    }

    /**
     * Fetches Cognito's JWKS (JSON Web Key Set) once, at class-load
     * time (during the cold start, same as every other static client
     * in this app), and converts each RSA key's modulus/exponent into
     * a real java.security.interfaces.RSAPublicKey, keyed by "kid."
     * Hand-parses the small JSON response rather than adding a JSON
     * library just for this — same style choice as this app's Bedrock
     * response parsing.
     */
    private static Map<String, PublicKey> fetchSigningKeys() {
        try {
            HttpClient httpClient = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(5))
                    .build();

            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(JWKS_URL))
                    .timeout(Duration.ofSeconds(5))
                    .GET()
                    .build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

            Map<String, PublicKey> keys = new HashMap<>();
            for (Map<String, String> keyFields : extractKeyObjects(response.body())) {
                String kid = keyFields.get("kid");
                String n = keyFields.get("n");
                String e = keyFields.get("e");
                if (kid == null || n == null || e == null) {
                    continue;
                }
                keys.put(kid, toRsaPublicKey(n, e));
            }
            return keys;

        } catch (Exception e) {
            // A function that can never verify any token is a function
            // that denies every request, which is the fail-closed
            // behavior this class is built around — see
            // verifiedUsername's own catch block for the same
            // reasoning applied per-request instead of at cold start.
            return Map.of();
        }
    }

    /**
     * Hand-rolled JSON object extraction for the JWKS response's
     * "keys" array — each element is a small, flat object of string
     * fields ("kid", "n", "e", "kty", "alg", "use"). Good enough for
     * this one, narrow, known shape; not a general JSON parser.
     */
    private static java.util.List<Map<String, String>> extractKeyObjects(String jwksJson) {
        java.util.List<Map<String, String>> result = new java.util.ArrayList<>();
        int keysArrayStart = jwksJson.indexOf("\"keys\"");
        if (keysArrayStart < 0) {
            return result;
        }
        int pos = jwksJson.indexOf('[', keysArrayStart);
        int depth = 0;
        int objectStart = -1;
        for (int i = pos; i < jwksJson.length(); i++) {
            char c = jwksJson.charAt(i);
            if (c == '{') {
                if (depth == 0) {
                    objectStart = i;
                }
                depth++;
            } else if (c == '}') {
                depth--;
                if (depth == 0 && objectStart >= 0) {
                    result.add(parseFlatJsonObject(jwksJson.substring(objectStart, i + 1)));
                }
            } else if (c == ']' && depth == 0) {
                break;
            }
        }
        return result;
    }

    private static Map<String, String> parseFlatJsonObject(String json) {
        Map<String, String> fields = new HashMap<>();
        java.util.regex.Matcher matcher =
                java.util.regex.Pattern.compile("\"(\\w+)\"\\s*:\\s*\"([^\"]*)\"").matcher(json);
        while (matcher.find()) {
            fields.put(matcher.group(1), matcher.group(2));
        }
        return fields;
    }

    /** Converts a JWK's base64url-encoded modulus (n) and exponent (e) into a usable RSAPublicKey. */
    private static PublicKey toRsaPublicKey(String modulusB64Url, String exponentB64Url) throws Exception {
        byte[] modulusBytes = Base64.getUrlDecoder().decode(modulusB64Url);
        byte[] exponentBytes = Base64.getUrlDecoder().decode(exponentB64Url);
        BigInteger modulus = new BigInteger(1, modulusBytes);
        BigInteger exponent = new BigInteger(1, exponentBytes);
        RSAPublicKeySpec spec = new RSAPublicKeySpec(modulus, exponent);
        return KeyFactory.getInstance("RSA").generatePublic(spec);
    }

    /**
     * Forces every lazy, first-use cost this class can incur — not
     * just SIGNING_KEYS' fetch, but JJWT's own parser machinery too —
     * so a warm-up ping pays them instead of the first real request.
     *
     * Why this needs to exist at all: a warm-up ping short-circuits
     * BEFORE calling AuthCheck, by design (see each function's own
     * isWarmupPing comment). That's correct for keeping the execution
     * environment itself warm, but this class has TWO separate lazy
     * costs, not one, and an earlier version of this method only
     * forced the first:
     *
     *   1. SIGNING_KEYS' static initializer, fetchSigningKeys() — a
     *      live HTTPS round-trip to Cognito's JWKS endpoint. Forced
     *      just by referencing the class (any static field access
     *      triggers class init if not already loaded).
     *
     *   2. Jwts.parserBuilder()'s own first-use cost, inside
     *      verifiedUsername(String) — JJWT builds its whole parsing
     *      pipeline on first call (JSON-deserializer discovery, JCE
     *      signature-verification setup), and NOTHING about merely
     *      referencing SIGNING_KEYS touches any of that machinery.
     *      Found live: a ping that only forced #1 still left a real
     *      request's FIRST call to verifiedUsername(...) paying this
     *      second cost alone — ~1.2s on an otherwise fully warm
     *      invocation (confirmed via CloudWatch: @duration showed the
     *      real time, Max Memory Used jumped from the ping's own
     *      flat baseline, and there was no @initDuration at all,
     *      easy to mistake for "still cold" when it's actually this).
     *
     * Calling verifiedUsername with deliberately-invalid input forces
     * #2 as a side effect: it's caught internally and returns null,
     * exactly like any other bad token — nothing about this call
     * needs to succeed, it only needs to run the same code path a
     * real request would, once, during the ping instead of during
     * the first real request.
     */
    static void warmUp() {
        verifiedUsername("warmup.ping.not-a-real-token");
    }

    private AuthCheck() {
        // no instances
    }
}
