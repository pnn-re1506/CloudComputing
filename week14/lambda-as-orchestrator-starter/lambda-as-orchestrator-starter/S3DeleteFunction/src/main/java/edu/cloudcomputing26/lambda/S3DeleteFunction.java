package edu.cloudcomputing26.lambda;

import java.util.Map;

import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.RequestHandler;
import com.amazonaws.services.lambda.runtime.events.APIGatewayV2HTTPEvent;
import com.amazonaws.services.lambda.runtime.events.APIGatewayV2HTTPResponse;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.DeleteItemRequest;
import software.amazon.awssdk.services.dynamodb.model.DynamoDbException;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;

/**
 * New in the database-layer lab's delete exercise:
 *
 *   DELETE <function URL>?key=example.txt
 *
 * Deletes one S3 object and its FileNotes item. This is the exact same
 * "two independent AWS services, two independent calls" shape as
 * S3UploadFunction's upload-plus-save-note, just in reverse — and it has
 * the same non-atomicity problem: nothing here makes both deletes
 * succeed or both roll back together (see the lecture's discussion of
 * why, and why DynamoDB Transactions don't help, since they can't span
 * into S3).
 *
 * The order matters, and is chosen deliberately: DynamoDB first, then
 * S3. If the DynamoDB delete fails, this function stops — nothing has
 * changed yet, and the whole request can simply be retried. If the
 * DynamoDB delete succeeds but the S3 delete then fails, the result is
 * a file with no note — the same, already-accepted gap from the upload
 * side (see S3UploadFunction), not a new kind of mess. The opposite
 * order would risk the worse failure mode this exercise exists to
 * avoid: a note that outlives the file it was about.
 */
public class S3DeleteFunction implements RequestHandler<APIGatewayV2HTTPEvent, APIGatewayV2HTTPResponse> {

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
            // AuthCheck.warmUp() here is NOT optional — see its own
            // comment for why: without it, this ping never exercises
            // AuthCheck's LambdaClient connection to CheckTokenIsValid,
            // and the first real request pays that cost instead.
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
            DeleteItemRequest deleteItemRequest = DeleteItemRequest.builder()
                    .tableName(TABLE_NAME)
                    .key(Map.of("fileKey", AttributeValue.fromS(key)))
                    .build();

            DYNAMO_DB.deleteItem(deleteItemRequest);

        } catch (DynamoDbException e) {
            // Nothing has been deleted yet at this point — the file and
            // its note are both still there, consistent. Safe to just
            // report the failure and let the caller retry from scratch.
            return APIGatewayV2HTTPResponse.builder()
                    .withStatusCode(500)
                    .withHeaders(Cors.HEADERS)
                    .withBody("Failed to delete note, nothing was deleted: "
                            + e.awsErrorDetails().errorMessage()
                            + " (status " + e.statusCode() + ")")
                    .build();
        }

        try {
            DeleteObjectRequest deleteObjectRequest = DeleteObjectRequest.builder()
                    .bucket(BUCKET_NAME)
                    .key(key)
                    .build();

            S3.deleteObject(deleteObjectRequest);

            return APIGatewayV2HTTPResponse.builder()
                    .withStatusCode(200)
                    .withHeaders(Cors.HEADERS)
                    .withBody("Deleted successfully.\n"
                            + "Bucket: " + BUCKET_NAME + "\n"
                            + "Key:    " + key + "\n")
                    .build();

        } catch (S3Exception e) {
            // The note is already gone, but the file isn't — a file
            // with no note, the same gap this lab already accepts on
            // the upload side, not a new orphaned-note problem.
            return APIGatewayV2HTTPResponse.builder()
                    .withStatusCode(500)
                    .withHeaders(Cors.HEADERS)
                    .withBody("Note deleted, but the file itself failed to delete: "
                            + e.awsErrorDetails().errorMessage()
                            + " (status " + e.statusCode() + ")")
                    .build();
        }
    }

    /** See LoginFunction.isWarmupPing's comment for the full explanation. */
    private static boolean isWarmupPing(APIGatewayV2HTTPEvent event) {
        return event.getRequestContext() == null;
    }
}
