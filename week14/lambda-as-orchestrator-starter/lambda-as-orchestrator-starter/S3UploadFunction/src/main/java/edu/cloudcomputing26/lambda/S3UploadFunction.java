package edu.cloudcomputing26.lambda;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.net.URLDecoder;
import java.util.Map;

import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.RequestHandler;
import com.amazonaws.services.lambda.runtime.events.APIGatewayV2HTTPEvent;
import com.amazonaws.services.lambda.runtime.events.APIGatewayV2HTTPResponse;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.bedrockruntime.BedrockRuntimeClient;
import software.amazon.awssdk.services.bedrockruntime.model.InvokeModelRequest;
import software.amazon.awssdk.services.bedrockruntime.model.InvokeModelResponse;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;

/**
 * Rewritten for "Lambda as Orchestrator" — the Step Functions version
 * (FileNotesWithTranslation.asl.json, from "Adding AI to the Pipeline")
 * is gone entirely. This function still does the S3 upload itself —
 * that part of the design never depended on Step Functions, and still
 * doesn't — but everything after the file lands in S3 is now direct,
 * sequential Java: translate via Bedrock, write to DynamoDB, and if
 * either fails after its own retries, delete the orphaned S3 object as
 * a compensating action, all inside this one handler. No
 * StartExecution, no execution ARN, no DescribeExecution poll loop —
 * the whole thing finishes within this one invocation's own 15-minute
 * Lambda timeout.
 *
 * The multipart/form-data vs. raw-body reasoning is unchanged from
 * every earlier version of this function — see S3UploadFunction in
 * "Delete and Update" for that history, it has nothing to do with
 * today's change.
 */
public class S3UploadFunction implements RequestHandler<APIGatewayV2HTTPEvent, APIGatewayV2HTTPResponse> {

    /** EDIT ME: must match the bucket name used by every other function in this app. */
    private static final String BUCKET_NAME = "<your-bucket-name>";

    /** EDIT ME: must match the DynamoDB table name created for this lab. */
    private static final String TABLE_NAME = "FileNotes";

    /** EDIT ME: same model/inference-profile ARN every Bedrock call in this course uses. */
    private static final String BEDROCK_MODEL_ID =
            "arn:aws:bedrock:ap-southeast-1:<YOUR-ACCOUNT-ID>:inference-profile/global.anthropic.claude-haiku-4-5-20251001-v1:0";

    private static final String TRANSLATE_SYSTEM_PROMPT =
            "You translate short, informal English notes into Vietnamese. Reply with ONLY "
                    + "the Vietnamese translation — no quotes, no explanation, no English.";

    /** Same numbers as FileNotesWithTranslation.asl.json's own Retry blocks, on purpose. */
    private static final int MAX_ATTEMPTS = 3;
    private static final long INITIAL_RETRY_DELAY_MILLIS = 1000;
    private static final double BACKOFF_RATE = 2.0;

    private static final S3Client S3 = S3Client.builder()
            .region(Region.AP_SOUTHEAST_1)
            .httpClientBuilder(UrlConnectionHttpClient.builder())
            .build();

    private static final BedrockRuntimeClient BEDROCK = BedrockRuntimeClient.builder()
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
            // Deliberately the FIRST check in this handler, before
            // anything else — this function has real side effects
            // (S3.putObject, Bedrock, DynamoDB) if it ever falls
            // through past this point. See LoginFunction.isWarmupPing's
            // comment for why requestContext == null is the signal.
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

        Map<String, String> headers = event.getHeaders();
        String key = (headers == null) ? null : headers.get("x-filename");
        if (key == null || key.isBlank()) {
            return APIGatewayV2HTTPResponse.builder()
                    .withStatusCode(400)
                    .withHeaders(Cors.HEADERS)
                    .withBody("Missing X-Filename header.")
                    .build();
        }

        String body = event.getBody();
        if (body == null) {
            return APIGatewayV2HTTPResponse.builder()
                    .withStatusCode(400)
                    .withHeaders(Cors.HEADERS)
                    .withBody("No file was submitted.")
                    .build();
        }

        byte[] fileBytes = Boolean.TRUE.equals(event.getIsBase64Encoded())
                ? Base64.getDecoder().decode(body)
                : body.getBytes(StandardCharsets.UTF_8);

        String encodedNote = headers.get("x-note");
        String note = (encodedNote == null) ? "" : URLDecoder.decode(encodedNote, StandardCharsets.UTF_8);

        try {
            S3.putObject(PutObjectRequest.builder()
                    .bucket(BUCKET_NAME)
                    .key(key)
                    .build(), RequestBody.fromBytes(fileBytes));

        } catch (S3Exception e) {
            return APIGatewayV2HTTPResponse.builder()
                    .withStatusCode(500)
                    .withHeaders(Cors.HEADERS)
                    .withBody("S3 error: " + e.awsErrorDetails().errorMessage()
                            + " (status " + e.statusCode() + ")")
                    .build();
        }

        // The file is in S3. Everything from here used to be the state
        // machine's job — translate, write, and compensate on failure.
        // It's now this try/catch, nothing more.
        try {
            String noteVi = retryWithBackoff(() -> translateToVietnamese(note));
            retryWithBackoff(() -> {
                saveNote(key, note, noteVi);
                return null;
            });

        } catch (RuntimeException e) {
            // Translation or the DynamoDB write failed after
            // MAX_ATTEMPTS. Compensate by deleting the orphaned S3
            // object — the direct equivalent of the state machine's
            // Catch -> DeleteOrphanedUpload -> SaveFailed path.
            try {
                S3.deleteObject(DeleteObjectRequest.builder()
                        .bucket(BUCKET_NAME)
                        .key(key)
                        .build());

                return APIGatewayV2HTTPResponse.builder()
                        .withStatusCode(500)
                        .withHeaders(Cors.HEADERS)
                        .withBody("Upload failed: " + e.getMessage()
                                + ". The uploaded file was removed as a compensating action.")
                        .build();

            } catch (S3Exception compensationFailure) {
                // The direct equivalent of SaveFailedCompensationAlsoFailed:
                // the original failure AND the compensating delete both
                // failed — the file is now orphaned with no note in
                // either language, and this response says so plainly
                // rather than hiding it behind a generic 500.
                return APIGatewayV2HTTPResponse.builder()
                        .withStatusCode(500)
                        .withHeaders(Cors.HEADERS)
                        .withBody("Upload failed (" + e.getMessage() + "), AND the compensating "
                                + "delete also failed (" + compensationFailure.awsErrorDetails().errorMessage()
                                + "). The file \"" + key + "\" is now orphaned in S3 with no note "
                                + "in either language — this needs manual cleanup.")
                        .build();
            }
        }

        return APIGatewayV2HTTPResponse.builder()
                .withStatusCode(200)
                .withHeaders(Cors.HEADERS)
                .withBody("Uploaded successfully.\n"
                        + "Bucket: " + BUCKET_NAME + "\n"
                        + "Key:    " + key + "\n"
                        + "Size:   " + fileBytes.length + " bytes\n"
                        + "Note:   " + note + "\n")
                .build();
    }

    /** Same request shape as FileNotesWithTranslation.asl.json's TranslateNoteToVietnamese state. */
    private static String translateToVietnamese(String englishNote) {
        String requestBody = "{"
                + "\"anthropic_version\":\"bedrock-2023-05-31\","
                + "\"max_tokens\":1024,"
                + "\"system\":\"" + escapeJson(TRANSLATE_SYSTEM_PROMPT) + "\","
                + "\"messages\":[{\"role\":\"user\",\"content\":\"" + escapeJson(englishNote) + "\"}]"
                + "}";

        InvokeModelRequest request = InvokeModelRequest.builder()
                .modelId(BEDROCK_MODEL_ID)
                .contentType("application/json")
                .accept("application/json")
                .body(SdkBytes.fromUtf8String(requestBody))
                .build();

        InvokeModelResponse response = BEDROCK.invokeModel(request);
        return extractTextField(response.body().asUtf8String());
    }

    /** Same PutItem shape as SaveNotesToDynamoDB's Parameters block. */
    private static void saveNote(String fileKey, String note, String noteVi) {
        DYNAMO_DB.putItem(PutItemRequest.builder()
                .tableName(TABLE_NAME)
                .item(Map.of(
                        "fileKey", AttributeValue.fromS(fileKey),
                        "note", AttributeValue.fromS(note),
                        "noteVi", AttributeValue.fromS(noteVi)))
                .build());
    }

    /**
     * Hand-written equivalent of an ASL Retry block with
     * ErrorEquals: ["States.ALL"], IntervalSeconds: 1, MaxAttempts: 3,
     * BackoffRate: 2.0 — see S3UpdateNoteFunction's own copy of this
     * method for the fuller comment on what this replaces.
     */
    private static <T> T retryWithBackoff(java.util.concurrent.Callable<T> action) {
        long delayMillis = INITIAL_RETRY_DELAY_MILLIS;
        RuntimeException lastFailure = null;

        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            try {
                return action.call();
            } catch (Exception e) {
                lastFailure = (e instanceof RuntimeException re) ? re : new RuntimeException(e);
                if (attempt == MAX_ATTEMPTS) {
                    break;
                }
                try {
                    Thread.sleep(delayMillis);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw lastFailure;
                }
                delayMillis = (long) (delayMillis * BACKOFF_RATE);
            }
        }
        throw lastFailure;
    }

    private static String extractTextField(String json) {
        String marker = "\"text\":\"";
        int start = json.indexOf(marker);
        if (start < 0) {
            throw new RuntimeException("Unexpected Bedrock response shape, no \"text\" field found: " + json);
        }
        start += marker.length();
        StringBuilder text = new StringBuilder();
        for (int i = start; i < json.length(); i++) {
            char c = json.charAt(i);
            if (c == '"' && json.charAt(i - 1) != '\\') {
                break;
            }
            text.append(c);
        }
        return text.toString().replace("\\\"", "\"").replace("\\n", "\n");
    }

    private static String escapeJson(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n");
    }

    /** See LoginFunction.isWarmupPing's comment for the full explanation. */
    private static boolean isWarmupPing(APIGatewayV2HTTPEvent event) {
        return event.getRequestContext() == null;
    }
}
