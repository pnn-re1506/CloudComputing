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
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.GetItemResponse;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Response;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.model.S3Object;

/**
 * Replaces s3-v5-webapp's S3ListServlet, same as every earlier version of
 * this function — plus one new step: for each object S3 returns, look up
 * whether a note exists for it in DynamoDB (table FileNotes, partition
 * key "fileKey") and include it in the JSON. A GetItem per object is
 * simplest to teach, at the cost of N DynamoDB calls for N objects — see
 * the lecture notes for the BatchGetItem alternative and when it's worth
 * the extra complexity.
 *
 * New in "Adding AI to the Pipeline": the DynamoDB item now carries a
 * second attribute, "noteVi" — the Vietnamese translation the state
 * machine's Bedrock call wrote alongside "note" at upload time (see
 * FileNotesWithTranslation.asl.json). This function reads both out of
 * the same item in the same GetItem call — no extra DynamoDB round
 * trip, since translation and note live together on one row.
 *
 * New in "Adding Users with Accounts": every FileNotes item now also
 * carries an "owner" attribute — the Cognito username of whoever
 * uploaded it (see S3UploadFunction). This function reads the caller's
 * OWN verified username from their JWT (AuthCheck.verifiedUsername),
 * and filters the S3 listing down to only files that item's "owner"
 * matches. A file with no FileNotes item at all — which shouldn't
 * happen for anything uploaded after this session, but could for
 * anything already in the bucket from before it — has no legitimate
 * owner to match, so it's excluded rather than shown to everyone.
 *
 * Lambda keeps this class "warm" between invocations on the same
 * execution environment, so both clients are built once in a static
 * initializer (same reasoning as S3Config's shared client in every
 * previous version of this app) rather than once per invocation.
 */
public class S3ListFunction implements RequestHandler<APIGatewayV2HTTPEvent, APIGatewayV2HTTPResponse> {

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
            // Same reasoning, a different client: S3.listObjectsV2(...)
            // below is never reached by this branch either, so the
            // S3Client's and DynamoDbClient's own first-use connection
            // costs would otherwise land on the first real request —
            // found live: a real List call right after a fast (57ms)
            // ping still took 2099ms, no @initDuration, memory jumping
            // from 167MB to 179MB. maxKeys(1) and a key that cannot
            // exist keep both calls read-only, free of any side
            // effect, while still forcing each client's real
            // connection to open now instead of on a real request.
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

        try {
            ListObjectsV2Request listRequest = ListObjectsV2Request.builder()
                    .bucket(BUCKET_NAME)
                    .build();

            ListObjectsV2Response listResponse = S3.listObjectsV2(listRequest);

            StringBuilder json = new StringBuilder("[");
            boolean first = true;
            for (S3Object object : listResponse.contents()) {
                NotesForFile notes = notesFor(object.key());
                if (!username.equals(notes.owner())) {
                    // Either someone else's file, or a file with no
                    // FileNotes item at all (no owner to match) — see
                    // this class's own Javadoc for why both cases are
                    // excluded rather than shown.
                    continue;
                }
                if (!first) {
                    json.append(",");
                }
                first = false;
                json.append("{")
                        .append("\"key\":\"").append(escapeJson(object.key())).append("\",")
                        .append("\"size\":").append(object.size()).append(",")
                        .append("\"lastModified\":\"").append(object.lastModified()).append("\",")
                        .append("\"note\":\"").append(escapeJson(notes.note())).append("\",")
                        .append("\"noteVi\":\"").append(escapeJson(notes.noteVi())).append("\"")
                        .append("}");
            }
            json.append("]");

            return APIGatewayV2HTTPResponse.builder()
                    .withStatusCode(200)
                    .withHeaders(Cors.headersWith("content-type", "application/json;charset=UTF-8"))
                    .withBody(json.toString())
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

    private static String escapeJson(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private record NotesForFile(String note, String noteVi, String owner) {
    }

    /** See LoginFunction.isWarmupPing's comment for the full explanation. */
    private static boolean isWarmupPing(APIGatewayV2HTTPEvent event) {
        return event.getRequestContext() == null;
    }

    /**
     * Forces S3's and DynamoDB's own first-use connection costs to be
     * paid during the warm-up ping, same reasoning as AuthCheck.warmUp()
     * and LoginFunction.warmUp() — this function's S and DYNAMO_DB
     * clients build instantly (no network call at construction), but
     * the underlying HTTP client doesn't actually open a connection to
     * S3's or DynamoDB's own endpoints until the first real API call,
     * and this branch returns before this function's real handler ever
     * reaches S3.listObjectsV2(...) or notesFor(...)'s own GetItem.
     *
     * Both calls are deliberately read-only and side-effect-free:
     * maxKeys(1) reads at most one real object's metadata (no file
     * contents, no write); the GetItem key is a sentinel that cannot
     * collide with any real fileKey, so it always returns "no item,"
     * never a real note. Either call failing outright (a transient S3
     * or DynamoDB error) is fine to ignore here — this call's only job
     * is forcing the connection open, not succeeding at anything.
     */
    private static void warmUpS3AndDynamoDb() {
        try {
            S3.listObjectsV2(ListObjectsV2Request.builder()
                    .bucket(BUCKET_NAME)
                    .maxKeys(1)
                    .build());
        } catch (S3Exception ignored) {
            // Only the connection needed to open; a real failure here
            // isn't this method's concern.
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

    /** Looks up this key's English/Vietnamese notes and owner in one GetItem call; "" or null if missing. */
    private static NotesForFile notesFor(String key) {
        GetItemRequest getRequest = GetItemRequest.builder()
                .tableName(TABLE_NAME)
                .key(Map.of("fileKey", AttributeValue.fromS(key)))
                .build();

        GetItemResponse getResponse = DYNAMO_DB.getItem(getRequest);
        if (!getResponse.hasItem()) {
            return new NotesForFile("", "", null);
        }

        AttributeValue note = getResponse.item().get("note");
        AttributeValue noteVi = getResponse.item().get("noteVi");
        AttributeValue owner = getResponse.item().get("owner");
        return new NotesForFile(
                (note == null) ? "" : note.s(),
                (noteVi == null) ? "" : noteVi.s(),
                (owner == null) ? null : owner.s());
    }
}
