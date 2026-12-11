package edu.cloudcomputing26.lambda;

import java.nio.charset.StandardCharsets;

import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.InvokeRequest;
import software.amazon.awssdk.services.lambda.model.InvokeResponse;

/**
 * Same job as s3-v5-webapp's AuthConfig, moved here: take a submitted
 * token, ask the "CheckTokenIsValid" Lambda function whether it's
 * correct, and return whatever it says. There is no AuthFilter running
 * in front of this function the way there was in front of a servlet —
 * every Lambda function behind this app's Function URLs now calls this
 * itself, as the very first thing its handler does.
 *
 * This class is intentionally duplicated into every one of this app's
 * Lambda functions rather than shared from one library module — each
 * function deploys as its own independent .jar, with no shared
 * classpath between them, so "duplicated small file" is the actual
 * tradeoff of splitting one app into several separately deployed units.
 */
final class AuthCheck {

    private static final String FUNCTION_NAME = "CheckTokenIsValid";
    private static final Region REGION = Region.AP_SOUTHEAST_1;
    private static final String HEADER_NAME = "authorization";
    private static final String HEADER_PREFIX = "Bearer ";

    private static final LambdaClient CLIENT = LambdaClient.builder()
            .region(REGION)
            .httpClientBuilder(UrlConnectionHttpClient.builder())
            .build();

    /**
     * Reads the Authorization header out of an API Gateway v2.0 /
     * Function URL event's header map (keys arrive lower-cased) and
     * checks it the same way AuthConfig.isAuthorized(HttpServletRequest)
     * did.
     */
    static boolean isAuthorized(java.util.Map<String, String> headers) {
        if (headers == null) {
            return false;
        }
        String header = headers.get(HEADER_NAME);
        if (header == null || !header.startsWith(HEADER_PREFIX)) {
            return false;
        }
        return isAuthorized(header.substring(HEADER_PREFIX.length()));
    }

    /** Identical logic to AuthConfig.isAuthorized(String) in s3-v5-webapp. */
    static boolean isAuthorized(String submittedToken) {
        String jsonPayload = "\"" + submittedToken.replace("\"", "\\\"") + "\"";

        InvokeRequest invokeRequest = InvokeRequest.builder()
                .functionName(FUNCTION_NAME)
                .payload(SdkBytes.fromUtf8String(jsonPayload))
                .build();

        InvokeResponse invokeResponse = CLIENT.invoke(invokeRequest);

        // Fail closed: a broken/misconfigured CheckTokenIsValid locks
        // everyone out rather than letting everyone in.
        if (invokeResponse.functionError() != null) {
            return false;
        }

        String responseJson = invokeResponse.payload().asString(StandardCharsets.UTF_8).trim();
        return "true".equals(responseJson);
    }

    private static final String WARMUP_SENTINEL = "__cloud26-warmup-ping__";

    /**
     * Forces CLIENT's underlying HTTP connection to the Lambda Invoke
     * API to actually get used — and its first-use cost paid — during
     * the warm-up ping, not during the first real request.
     *
     * Why this is needed at all: isAuthorized(String) calls
     * CLIENT.invoke(...), a real network call to CheckTokenIsValid, on
     * every single real request. Every one of this app's EventBridge
     * warm-up pings short-circuits in its own handler's isWarmupPing
     * branch BEFORE ever reaching this call — so the ping keeps this
     * function's own sandbox warm, but never exercises CLIENT's pooled
     * connection to the Lambda Invoke endpoint. That connection goes
     * idle between real requests and pays a fresh connection cost on
     * the next real one — found live as a several-second Duration
     * with no Init Duration at all (so not a cold start by Lambda's
     * own accounting), exactly the same "first use of a client is
     * slow, every use after is fast" pattern this course has already
     * found in two other SDK clients (Cognito's and S3's), just a
     * third client needing its own separate fix.
     *
     * Calling isAuthorized with the warm-up sentinel is safe:
     * CheckTokenIsValid special-cases this exact string (see its own
     * WARMUP_SENTINEL) and returns false without ever comparing it
     * against the real TOKEN — so this never risks authorizing
     * anything, it only forces the connection to CheckTokenIsValid to
     * actually open now, during the ping.
     */
    static void warmUp() {
        isAuthorized(WARMUP_SENTINEL);
    }

    private AuthCheck() {
        // no instances
    }
}
