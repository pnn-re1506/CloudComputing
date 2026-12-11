package edu.cloudcomputing26.lambda;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.RequestHandler;
import com.amazonaws.services.lambda.runtime.events.APIGatewayV2HTTPEvent;
import com.amazonaws.services.lambda.runtime.events.APIGatewayV2HTTPResponse;

/**
 * Replaces s3-v5-webapp's LoginServlet. The submitted token arrives as
 * the raw POST body (same as before — the static page's fetch() still
 * does `body: submittedToken`, no form parsing either way), gets
 * checked via AuthCheck, and the response is just a status code: 200
 * means "that token is correct," 401 means it isn't. Nothing is
 * remembered here — the page itself holds onto the token afterward and
 * resends it on every later request, exactly as in every version of
 * this app since s3-v3-webapp.
 */
public class LoginFunction implements RequestHandler<APIGatewayV2HTTPEvent, APIGatewayV2HTTPResponse> {

    @Override
    public APIGatewayV2HTTPResponse handleRequest(APIGatewayV2HTTPEvent event, Context context) {
        if (isWarmupPing(event)) {
            // A scheduled EventBridge rule invokes this function on a
            // timer, purely to keep one execution environment warm —
            // see "Delete and Update, Then Cold Starts," Part 2. See
            // isWarmupPing's own comment for how this is actually
            // detected. Must come before Cors.isPreflight(event), which
            // calls event.getRequestContext().getHttp() with no
            // null-check and would NPE on this event otherwise.
            //
            // AuthCheck.warmUp() here is NOT optional: this branch
            // returns before ever calling AuthCheck.isAuthorized(...)
            // below, so a ping that skips this call never exercises
            // AuthCheck's own LambdaClient — its connection to
            // CheckTokenIsValid goes idle and pays a fresh connection
            // cost on the next real login. Found live: a real login,
            // on an execution environment with no Init Duration (not a
            // cold start), still took over 6 real seconds. See
            // AuthCheck.warmUp()'s own comment for the fuller story.
            AuthCheck.warmUp();
            return APIGatewayV2HTTPResponse.builder()
                    .withStatusCode(200)
                    .withBody("warm")
                    .build();
        }

        if (Cors.isPreflight(event)) {
            return Cors.preflightResponse();
        }

        String body = event.getBody();
        String submittedToken;
        if (body == null) {
            submittedToken = "";
        } else if (Boolean.TRUE.equals(event.getIsBase64Encoded())) {
            // This event is a JSON envelope API Gateway built from the
            // original HTTP request, not the request itself — the real
            // body only exists as this field's string value, base64
            // when it wasn't safe to carry as plain JSON text (observed
            // here with a plain-text POST sent via curl's default
            // application/x-www-form-urlencoded content type) — same
            // flag S3UploadFunction already checks.
            submittedToken = new String(Base64.getDecoder().decode(body), StandardCharsets.UTF_8);
        } else {
            submittedToken = body;
        }

        if (!AuthCheck.isAuthorized(submittedToken)) {
            return APIGatewayV2HTTPResponse.builder()
                    .withStatusCode(401)
                    .withHeaders(Cors.HEADERS)
                    .withBody("Missing or incorrect token.")
                    .build();
        }

        return APIGatewayV2HTTPResponse.builder()
                .withStatusCode(200)
                .withHeaders(Cors.HEADERS)
                .withBody("OK")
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
}
