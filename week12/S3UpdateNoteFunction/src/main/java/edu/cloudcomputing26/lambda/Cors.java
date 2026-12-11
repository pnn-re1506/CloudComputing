package edu.cloudcomputing26.lambda;

import java.util.Map;

import com.amazonaws.services.lambda.runtime.events.APIGatewayV2HTTPEvent;
import com.amazonaws.services.lambda.runtime.events.APIGatewayV2HTTPResponse;

/**
 * CORS headers and OPTIONS preflight handling for S3UpdateNoteFunction.
 */
final class Cors {

    static final Map<String, String> HEADERS = Map.of(
            "Access-Control-Allow-Origin", "*",
            "Access-Control-Allow-Headers", "authorization,content-type,x-filename,x-note",
            "Access-Control-Allow-Methods", "GET,POST,PUT,DELETE,OPTIONS"
    );

    static Map<String, String> headersWith(String key, String value) {
        Map<String, String> combined = new java.util.HashMap<>(HEADERS);
        combined.put(key, value);
        return combined;
    }

    static boolean isPreflight(APIGatewayV2HTTPEvent event) {
        return event.getRequestContext() != null
                && event.getRequestContext().getHttp() != null
                && "OPTIONS".equalsIgnoreCase(event.getRequestContext().getHttp().getMethod());
    }

    static APIGatewayV2HTTPResponse preflightResponse() {
        return APIGatewayV2HTTPResponse.builder()
                .withStatusCode(200)
                .withHeaders(HEADERS)
                .build();
    }

    private Cors() {
        // no instances
    }
}
