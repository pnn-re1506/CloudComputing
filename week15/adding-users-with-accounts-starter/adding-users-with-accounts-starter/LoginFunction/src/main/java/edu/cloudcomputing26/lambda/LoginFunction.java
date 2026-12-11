package edu.cloudcomputing26.lambda;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;

import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.RequestHandler;
import com.amazonaws.services.lambda.runtime.events.APIGatewayV2HTTPEvent;
import com.amazonaws.services.lambda.runtime.events.APIGatewayV2HTTPResponse;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cognitoidentityprovider.CognitoIdentityProviderClient;
import software.amazon.awssdk.services.cognitoidentityprovider.model.AttributeType;
import software.amazon.awssdk.services.cognitoidentityprovider.model.AuthFlowType;
import software.amazon.awssdk.services.cognitoidentityprovider.model.ConfirmSignUpRequest;
import software.amazon.awssdk.services.cognitoidentityprovider.model.CognitoIdentityProviderException;
import software.amazon.awssdk.services.cognitoidentityprovider.model.InitiateAuthRequest;
import software.amazon.awssdk.services.cognitoidentityprovider.model.InitiateAuthResponse;
import software.amazon.awssdk.services.cognitoidentityprovider.model.SignUpRequest;
import software.amazon.awssdk.services.cognitoidentityprovider.model.UsernameExistsException;

/**
 * Replaces every earlier version of LoginFunction entirely — this is
 * "Adding Users with Accounts," not an extension of the shared-secret
 * scheme. Before this session, "logging in" meant typing one token
 * every student in the class shared; there was no concept of a USER at
 * all, just "knows the secret or doesn't." Today there are real,
 * individual Cognito accounts, each with their own username, password,
 * and verified email — and each file this app stores now has a real
 * owner, not just a note attached to a shared pool.
 *
 * One Function URL now handles three distinct actions, routed by an
 * "action" query parameter — ?action=signup, ?action=confirm,
 * ?action=signin — rather than three separate Lambda functions for
 * what is really one login flow, matching this app's existing style
 * of routing on a query parameter (see S3DownloadFunction's own
 * ?key=... parameter).
 *
 * Request bodies are small, flat JSON, parsed and built by hand — same
 * style choice as this app's Bedrock request/response handling,
 * avoiding a JSON library for a shape this narrow and well-known.
 */
public class LoginFunction implements RequestHandler<APIGatewayV2HTTPEvent, APIGatewayV2HTTPResponse> {

    private static final String USER_POOL_ID = "ap-southeast-1_kCmmw7qCF";
    private static final String APP_CLIENT_ID = "5jmu92lik4kb5889hqqrmltheu";

    private static final CognitoIdentityProviderClient COGNITO = CognitoIdentityProviderClient.builder()
            .region(Region.AP_SOUTHEAST_1)
            .httpClientBuilder(UrlConnectionHttpClient.builder())
            .build();

    @Override
    public APIGatewayV2HTTPResponse handleRequest(APIGatewayV2HTTPEvent event, Context context) {
        if (isWarmupPing(event)) {
            // See this class's own isWarmupPing comment for why this
            // check — and its placement before Cors.isPreflight, which
            // would NPE on this event — looks the way it does.
            //
            // warmUp() here is NOT optional, same reasoning as
            // AuthCheck.warmUp() in this app's other five functions:
            // this branch returns before ever calling
            // COGNITO.initiateAuth(...) in handleSignIn below, so a
            // ping that skips this call never exercises the Cognito
            // SDK client's underlying HTTP connection to Cognito's
            // own regional endpoint. Found live: a real sign-in
            // request — not a cold start, no Init Duration — still
            // took ~3s with no warm-up at all, and ~450ms even after
            // one earlier real call had already paid that cost once.
            // See warmUp()'s own comment for the fuller story.
            warmUp();
            return APIGatewayV2HTTPResponse.builder()
                    .withStatusCode(200)
                    .withBody("warm")
                    .build();
        }

        if (Cors.isPreflight(event)) {
            return Cors.preflightResponse();
        }

        Map<String, String> queryParams = event.getQueryStringParameters();
        String action = (queryParams == null) ? null : queryParams.get("action");
        if (action == null) {
            return badRequest("Missing 'action' query parameter. Try: ?action=signup, ?action=confirm, or ?action=signin");
        }

        String body = rawBody(event);
        if (body == null || body.isBlank()) {
            return badRequest("Missing request body.");
        }

        return switch (action) {
            case "signup" -> handleSignUp(body);
            case "confirm" -> handleConfirm(body);
            case "signin" -> handleSignIn(body);
            default -> badRequest("Unknown action \"" + action + "\". Try: signup, confirm, or signin.");
        };
    }

    /**
     * Expects {"username": "...", "password": "...", "email": "..."}.
     * Cognito itself enforces the password policy (this pool's
     * default: 8+ chars, upper/lower/number/symbol) and rejects a
     * duplicate username — this function doesn't duplicate that logic,
     * it just surfaces Cognito's own answer, WITH ONE DELIBERATE
     * EXCEPTION: see the UsernameExistsException catch below for why
     * that one specific case does NOT just forward Cognito's own
     * answer, unlike every other error this method handles.
     */
    private static APIGatewayV2HTTPResponse handleSignUp(String body) {
        String username = jsonField(body, "username");
        String password = jsonField(body, "password");
        String email = jsonField(body, "email");

        if (username == null || password == null || email == null) {
            return badRequest("Sign-up requires \"username\", \"password\", and \"email\".");
        }

        try {
            COGNITO.signUp(SignUpRequest.builder()
                    .clientId(APP_CLIENT_ID)
                    .username(username)
                    .password(password)
                    .userAttributes(AttributeType.builder().name("email").value(email).build())
                    .build());

            return ok("If this account doesn't already exist, check your email for a "
                    + "verification code, then confirm with ?action=confirm.");

        } catch (UsernameExistsException e) {
            // Deliberately the SAME response as the success path above
            // — not a 409, not "that username is already taken." A
            // response that differs only for already-taken usernames
            // is a username-enumeration oracle: an attacker can send
            // one sign-up attempt per guessed username and read the
            // response to learn, for free, exactly which usernames
            // have real accounts — information this app has no reason
            // to hand out to an unauthenticated caller. The cost is
            // real and worth naming, not hidden: a genuine new user
            // and someone retrying an already-taken username now see
            // an identical, slightly vaguer message, and can no longer
            // tell which case they were in from the response alone.
            // That's the actual trade-off, not a free fix — and it's
            // the same trade-off real identity providers (including
            // Cognito's own hosted UI) make for exactly this reason.
            return ok("If this account doesn't already exist, check your email for a "
                    + "verification code, then confirm with ?action=confirm.");

        } catch (CognitoIdentityProviderException e) {
            // Covers Cognito's own password-policy rejections among
            // other input-validation failures — its error message is
            // specific enough to show the user directly (e.g. "Password
            // did not conform with policy: Password must have
            // uppercase characters"), not worth re-wrapping.
            return badRequest(e.awsErrorDetails().errorMessage());
        }
    }

    /**
     * Expects {"username": "...", "code": "..."} — the code emailed by
     * Cognito at sign-up. Same enumeration reasoning as handleSignUp:
     * a nonexistent username here throws Cognito's own
     * UserNotFoundException, distinct from CodeMismatchException — if
     * this method forwarded that distinction to the caller (the
     * original, broader version of this method did, via the generic
     * catch below passing through e.awsErrorDetails().errorMessage()),
     * an attacker could tell "no such account" apart from "account
     * exists, wrong code" with no password and no login, the same
     * oracle as handleSignUp's original bug, just reached through a
     * different action. Both CodeMismatchException and
     * UserNotFoundException (and anything else Cognito might throw
     * here) now get the SAME generic response.
     */
    private static APIGatewayV2HTTPResponse handleConfirm(String body) {
        String username = jsonField(body, "username");
        String code = jsonField(body, "code");

        if (username == null || code == null) {
            return badRequest("Confirmation requires \"username\" and \"code\".");
        }

        try {
            COGNITO.confirmSignUp(ConfirmSignUpRequest.builder()
                    .clientId(APP_CLIENT_ID)
                    .username(username)
                    .confirmationCode(code)
                    .build());

            return ok("Account confirmed. You can now sign in with ?action=signin.");

        } catch (CognitoIdentityProviderException e) {
            // Deliberately one generic response for EVERY failure here
            // — CodeMismatchException, ExpiredCodeException,
            // UserNotFoundException, anything else — rather than
            // branching per exception type and risking a future
            // maintainer adding a branch that re-opens this same
            // enumeration gap without realizing it.
            return APIGatewayV2HTTPResponse.builder()
                    .withStatusCode(400)
                    .withHeaders(Cors.HEADERS)
                    .withBody("That confirmation code is incorrect or expired.")
                    .build();
        }
    }

    /**
     * Expects {"username": "...", "password": "..."}. On success,
     * returns the Cognito ID token as the response body — the page
     * stores THIS as its "token" going forward, same in-memory-only
     * storage every earlier version of this app has used since
     * s3-v3-webapp, just a longer, structured string instead of a
     * shared secret.
     *
     * Found by re-checking this method with the same lens as
     * handleSignUp/handleConfirm's own enumeration fixes, not assumed
     * safe just because its main NotAuthorizedException branch already
     * looked correct: the ORIGINAL version of this method separately
     * caught UserNotConfirmedException with its own distinct message
     * ("confirm your account first") — which, while genuinely useful
     * feedback for a real user, is ALSO a third, distinguishable
     * response an unauthenticated caller could use to learn "this
     * username exists and signed up, but never confirmed," on top of
     * whatever a nonexistent username's UserNotFoundException would
     * have leaked through the old generic catch-all. All three cases
     * — wrong password, unconfirmed account, nonexistent account — now
     * get the exact same response.
     */
    private static APIGatewayV2HTTPResponse handleSignIn(String body) {
        String username = jsonField(body, "username");
        String password = jsonField(body, "password");

        if (username == null || password == null) {
            return badRequest("Sign-in requires \"username\" and \"password\".");
        }

        try {
            InitiateAuthResponse response = COGNITO.initiateAuth(InitiateAuthRequest.builder()
                    .clientId(APP_CLIENT_ID)
                    .authFlow(AuthFlowType.USER_PASSWORD_AUTH)
                    .authParameters(Map.of("USERNAME", username, "PASSWORD", password))
                    .build());

            String idToken = response.authenticationResult().idToken();
            return ok(idToken);

        } catch (CognitoIdentityProviderException e) {
            // Deliberately one generic response for EVERY sign-in
            // failure — wrong password, nonexistent username, an
            // unconfirmed account, anything else — same reasoning as
            // handleConfirm's own catch-all. A more helpful,
            // specific message for "you haven't confirmed yet" is
            // tempting, and IS better UX for a legitimate user who
            // forgot — but it's also exactly the kind of per-exception
            // branch that reopens this gap, which is why it isn't
            // built here even though it would look like an improvement
            // in isolation.
            return APIGatewayV2HTTPResponse.builder()
                    .withStatusCode(401)
                    .withHeaders(Cors.HEADERS)
                    .withBody("Incorrect username or password, or account not yet confirmed.")
                    .build();
        }
    }

    /**
     * Minimal, hand-rolled extraction of one top-level string field
     * from a small, flat JSON object — same style choice as this app's
     * Bedrock response parsing (see S3UploadFunction.extractTextField).
     * Good enough for the narrow, known shape of these three request
     * bodies; not a general JSON parser.
     */
    private static String jsonField(String json, String field) {
        String marker = "\"" + field + "\"";
        int keyStart = json.indexOf(marker);
        if (keyStart < 0) {
            return null;
        }
        int colon = json.indexOf(':', keyStart + marker.length());
        if (colon < 0) {
            return null;
        }
        int valueStart = json.indexOf('"', colon);
        if (valueStart < 0) {
            return null;
        }
        valueStart++;
        StringBuilder value = new StringBuilder();
        for (int i = valueStart; i < json.length(); i++) {
            char c = json.charAt(i);
            if (c == '"' && json.charAt(i - 1) != '\\') {
                break;
            }
            value.append(c);
        }
        return value.toString().replace("\\\"", "\"").replace("\\\\", "\\");
    }

    private static String rawBody(APIGatewayV2HTTPEvent event) {
        String body = event.getBody();
        if (body == null) {
            return null;
        }
        return Boolean.TRUE.equals(event.getIsBase64Encoded())
                ? new String(Base64.getDecoder().decode(body), StandardCharsets.UTF_8)
                : body;
    }

    private static APIGatewayV2HTTPResponse ok(String body) {
        return APIGatewayV2HTTPResponse.builder()
                .withStatusCode(200)
                .withHeaders(Cors.HEADERS)
                .withBody(body)
                .build();
    }

    private static APIGatewayV2HTTPResponse badRequest(String message) {
        return APIGatewayV2HTTPResponse.builder()
                .withStatusCode(400)
                .withHeaders(Cors.HEADERS)
                .withBody(message)
                .build();
    }

    /**
     * True for the EventBridge warm-up ping, false for a real Function
     * URL invocation. The ping's payload is a raw {"warmup": true}
     * JSON object with no field matching any of APIGatewayV2HTTPEvent's
     * named properties (there's no catch-all for unknown keys), so
     * Jackson leaves every object-typed field — including
     * requestContext — null when deserializing it. A genuine Function
     * URL invocation always populates requestContext, so its absence
     * is the actual signal here, not the "warmup" key itself, which
     * this event type has no way to read back out.
     */
    private static boolean isWarmupPing(APIGatewayV2HTTPEvent event) {
        return event.getRequestContext() == null;
    }

    /**
     * Forces COGNITO's underlying HTTP connection to Cognito's own
     * regional API endpoint to actually get used — and its first-use
     * cost paid — during the warm-up ping, not during the first real
     * sign-in.
     *
     * Why this is needed at all: unlike this app's other five
     * functions, LoginFunction never calls AuthCheck — it ISSUES
     * tokens via Cognito's own API, it doesn't verify them locally.
     * So the AuthCheck.warmUp() fix built for those five functions
     * doesn't apply here at all; this is a different client, with its
     * own separate first-use cost, and needed its own separate fix.
     *
     * Found live: a real sign-in request, on an execution environment
     * with NO Init Duration (not a cold start by Lambda's own
     * accounting), still took ~3 real seconds inside the handler —
     * and a second real sign-in, moments later, still took ~450ms,
     * well above this function's otherwise-warm baseline (a handful
     * of milliseconds). The AWS SDK's CognitoIdentityProviderClient
     * builds instantly at construction time (no network call there),
     * but the underlying HTTP client doesn't actually open a
     * connection to Cognito's endpoint until the first real API call
     * — exactly the "first use of a client is slow, every use after
     * is fast" pattern this course has now found twice, in two
     * different clients, across two different fixes.
     *
     * Calling initiateAuth with credentials that cannot possibly
     * belong to any real account forces that first connection to
     * happen now, during the ping — the resulting exception is
     * caught and discarded here, the same "safe to fail, only the
     * side effect of warming the client matters" reasoning as
     * AuthCheck.warmUp()'s own deliberately-invalid token.
     */
    private static void warmUp() {
        try {
            COGNITO.initiateAuth(InitiateAuthRequest.builder()
                    .clientId(APP_CLIENT_ID)
                    .authFlow(AuthFlowType.USER_PASSWORD_AUTH)
                    .authParameters(Map.of(
                            "USERNAME", "__cloud26-warmup-ping__",
                            "PASSWORD", "__cloud26-warmup-ping__"))
                    .build());
        } catch (CognitoIdentityProviderException expected) {
            // Expected and fine: this "account" doesn't exist. The
            // only thing this call needed to do was force the real
            // HTTP connection to Cognito's endpoint to actually open.
        }
    }
}
