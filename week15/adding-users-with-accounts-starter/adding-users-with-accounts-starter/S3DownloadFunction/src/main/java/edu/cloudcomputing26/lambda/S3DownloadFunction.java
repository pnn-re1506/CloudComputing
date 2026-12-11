package edu.cloudcomputing26.lambda;

import java.util.Base64;
import java.util.Map;

import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.RequestHandler;
import com.amazonaws.services.lambda.runtime.events.APIGatewayV2HTTPEvent;
import com.amazonaws.services.lambda.runtime.events.APIGatewayV2HTTPResponse;
import software.amazon.awssdk.core.ResponseBytes;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.GetItemResponse;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.S3Exception;

/**
 * Replaces s3-v5-webapp's S3DownloadServlet:
 *
 *   GET <function URL>?key=example.txt
 *
 * Same "stream every byte through the function, never a public/
 * pre-signed S3 URL" design as the servlet version. New here: the
 * response body is base64-encoded with isBase64Encoded(true) set,
 * since API Gateway v2.0 payloads are JSON and can't carry raw binary
 * directly — the browser's fetch() still gets the real bytes back,
 * decoding happens for you before your JS ever sees the response.
 *
 * Worth flagging in class: a Lambda Function URL's synchronous
 * response is capped at 6 MB. The old servlet had no such limit (it
 * streamed straight from S3 to the HTTP response). For this lab's
 * small files it's invisible, but it's a real constraint of this
 * architecture that the old one didn't have.
 *
 * New in "Adding Users with Accounts": AuthCheck.verifiedUsername(...)
 * replaces the old shared-token AuthCheck.isAuthorized(...) check —
 * same idea, a real answer to "is this a real, logged-in user," now
 * backed by a verified Cognito identity instead of a shared secret.
 */
public class S3DownloadFunction implements RequestHandler<APIGatewayV2HTTPEvent, APIGatewayV2HTTPResponse> {

    /** EDIT ME: must match the bucket name used by every other function in this app. */
    private static final String BUCKET_NAME = "<your-bucket-name>";

    /** EDIT ME: must match the DynamoDB table name created for this lab. */
    private static final String TABLE_NAME = "FileNotes";

    private static final S3Client S3 = S3Client.builder()
            .region(Region.AP_SOUTHEAST_1)
            .httpClientBuilder(UrlConnectionHttpClient.builder())
            .build();

    private static final DynamoDbClient DYNAMO_DB = DynamoDbClient.builder()
            .region(Region.AP_SOUTHEAST_1)
            .httpClientBuilder(UrlConnectionHttpClient.builder())
            .build();

    @Override
    public APIGatewayV2HTTPResponse handleRequest(APIGatewayV2HTTPEvent event, Context context) {
        if (isWarmupPing(event)) {
            // See LoginFunction.isWarmupPing's comment for why this
            // check — and its placement before Cors.isPreflight, which
            // would NPE on this event — looks the way it does.
            //
            // AuthCheck.warmUp() here is NOT optional: this branch
            // returns before ever calling AuthCheck.verifiedUsername(...)
            // below, which means a ping that skips this call never
            // forces AuthCheck's class to load, and SIGNING_KEYS'
            // live JWKS fetch never happens on this invocation. See
            // AuthCheck.warmUp()'s own comment for what this fixed.
            AuthCheck.warmUp();
            // Same reasoning, different clients — see S3ListFunction's
            // own warmUpS3AndDynamoDb() for the fuller story and live
            // evidence. Deliberately read-only, never this function's
            // real S3.getObjectAsBytes/DYNAMO_DB.getItem calls.
            warmUpS3AndDynamoDb();
            return APIGatewayV2HTTPResponse.builder()
                    .withStatusCode(200)
                    .withBody("warm")
                    .build();
        }

        if (Cors.isPreflight(event)) {
            return Cors.preflightResponse();
        }

        String username = AuthCheck.verifiedUsername(event.getHeaders());
        if (username == null) {
            return APIGatewayV2HTTPResponse.builder()
                    .withStatusCode(401)
                    .withHeaders(Cors.HEADERS)
                    .withBody("Missing or invalid token.")
                    .build();
        }

        Map<String, String> queryParams = event.getQueryStringParameters();
        String key = (queryParams == null) ? null : queryParams.get("key");
        if (key == null || key.isBlank()) {
            return APIGatewayV2HTTPResponse.builder()
                    .withStatusCode(400)
                    .withHeaders(Cors.HEADERS)
                    .withBody("Missing 'key' query parameter. Try: ?key=<object-key>")
                    .build();
        }

        try {
            GetObjectRequest getRequest = GetObjectRequest.builder()
                    .bucket(BUCKET_NAME)
                    .key(key)
                    .build();

            ResponseBytes<GetObjectResponse> objectBytes = S3.getObjectAsBytes(getRequest);

            String contentType = objectBytes.response().contentType();
            if (contentType == null || contentType.isBlank()) {
                contentType = "application/octet-stream";
            }

            return APIGatewayV2HTTPResponse.builder()
                    .withStatusCode(200)
                    .withHeaders(Map.of(
                            "Access-Control-Allow-Origin", "*",
                            "content-type", contentType,
                            "content-disposition", "inline; filename=\"" + key + "\""))
                    .withIsBase64Encoded(true)
                    .withBody(Base64.getEncoder().encodeToString(objectBytes.asByteArray()))
                    .build();

        } catch (NoSuchKeyException e) {
            return APIGatewayV2HTTPResponse.builder()
                    .withStatusCode(404)
                    .withHeaders(Cors.HEADERS)
                    .withBody("No object with key \"" + key + "\" in this bucket.")
                    .build();

        } catch (S3Exception e) {
            return APIGatewayV2HTTPResponse.builder()
                    .withStatusCode(500)
                    .withHeaders(Cors.HEADERS)
                    .withBody("S3 error: " + e.awsErrorDetails().errorMessage()
                            + " (status " + e.statusCode() + ")")
                    .build();
        }
    }

    /** See LoginFunction.isWarmupPing's comment for the full explanation. */
    private static boolean isWarmupPing(APIGatewayV2HTTPEvent event) {
        return event.getRequestContext() == null;
    }

    /**
     * Forces S3's and DynamoDB's own first-use connection costs to be
     * paid during the warm-up ping — see S3ListFunction's own copy of
     * this method for the fuller story and the live evidence that
     * motivated it. Deliberately read-only and distinct from this
     * function's real S3.getObjectAsBytes/DYNAMO_DB.getItem calls:
     * maxKeys(1) reads at most one real object's metadata, and the
     * GetItem key is a sentinel that cannot collide with any real
     * fileKey.
     */
    private static void warmUpS3AndDynamoDb() {
        try {
            S3.listObjectsV2(ListObjectsV2Request.builder()
                    .bucket(BUCKET_NAME)
                    .maxKeys(1)
                    .build());
        } catch (S3Exception ignored) {
            // Only the connection needed to open.
        }
        try {
            DYNAMO_DB.getItem(GetItemRequest.builder()
                    .tableName(TABLE_NAME)
                    .key(Map.of("fileKey", AttributeValue.fromS("__cloud26-warmup-ping__")))
                    .build());
        } catch (RuntimeException ignored) {
            // Same reasoning as the S3 call above.
        }
    }
}
