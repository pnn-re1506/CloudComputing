package edu.cloudcomputing26.lambda;

import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.RequestHandler;
import com.amazonaws.services.lambda.runtime.events.APIGatewayV2HTTPEvent;
import com.amazonaws.services.lambda.runtime.events.APIGatewayV2HTTPResponse;

/**
 * Replaces s3-v5-webapp's S3GetBucketName servlet. Returns the
 * configured bucket name as plain text, after checking the caller's
 * token itself (there is no AuthFilter here — every function in this
 * app checks the token on its own, as the first line of its handler).
 */
public class S3GetBucketNameFunction implements RequestHandler<APIGatewayV2HTTPEvent, APIGatewayV2HTTPResponse> {

    /** EDIT ME: must match the bucket name used by every other function in this app. */
    private static final String BUCKET_NAME = "<your-bucket-name>";

    @Override
    public APIGatewayV2HTTPResponse handleRequest(APIGatewayV2HTTPEvent event, Context context) {
        if (isWarmupPing(event)) {
            // See LoginFunction.isWarmupPing's comment for why this
            // check — and its placement before Cors.isPreflight, which
            // would NPE on this event — looks the way it does.
            //
            // AuthCheck.warmUp() here is NOT optional: this branch
            // returns before ever calling AuthCheck.isAuthorized(...)
            // below, which means a ping that skips this call never
            // forces AuthCheck's class to load, and SIGNING_KEYS'
            // live JWKS fetch never happens on this invocation. See
            // AuthCheck.warmUp()'s own comment for what this fixed.
            AuthCheck.warmUp();
            return APIGatewayV2HTTPResponse.builder()
                    .withStatusCode(200)
                    .withBody("warm")
                    .build();
        }

        if (Cors.isPreflight(event)) {
            return Cors.preflightResponse();
        }

        if (!AuthCheck.isAuthorized(event.getHeaders())) {
            return APIGatewayV2HTTPResponse.builder()
                    .withStatusCode(401)
                    .withHeaders(Cors.HEADERS)
                    .withBody("Missing or incorrect token.")
                    .build();
        }

        return APIGatewayV2HTTPResponse.builder()
                .withStatusCode(200)
                .withHeaders(Cors.HEADERS)
                .withBody(BUCKET_NAME)
                .build();
    }

    /** See LoginFunction.isWarmupPing's comment for the full explanation. */
    private static boolean isWarmupPing(APIGatewayV2HTTPEvent event) {
        return event.getRequestContext() == null;
    }
}
