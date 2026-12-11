package edu.cloudcomputing26.lambda;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;

import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.RequestHandler;
import com.amazonaws.services.lambda.runtime.events.APIGatewayV2HTTPEvent;
import com.amazonaws.services.lambda.runtime.events.APIGatewayV2HTTPResponse;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.bedrockruntime.BedrockRuntimeClient;
import software.amazon.awssdk.services.bedrockruntime.model.InvokeModelRequest;
import software.amazon.awssdk.services.bedrockruntime.model.InvokeModelResponse;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest;

/**
 * Rewritten for "Lambda as Orchestrator" — the Step Functions version
 * (see "Delete and Update"'s UpdateNoteWithTranslation.asl.json, kept
 * in that session's lab folder for comparison) did exactly two things
 * in sequence: translate via Bedrock, then write to DynamoDB. That's
 * now just two blocking SDK calls, right here in handleRequest, in
 * the same order. There is no StartExecution, no execution ARN, no
 * DescribeExecution poll loop — the orchestration IS the method body.
 *
 * This works, and reads simpler, specifically BECAUSE this path never
 * touches S3: if translateToVietnamese() throws (after its own
 * retries), nothing has been written yet, and this handler can just
 * return an error straight away — there is nothing to undo. Compare
 * this to S3UploadFunction in this same lab folder, where a second,
 * real AWS resource (the uploaded S3 object) means failure handling
 * needs an actual compensating action, not just "return 500."
 *
 * What Step Functions' Retry block gave for free, this class now
 * writes by hand — see retryWithBackoff() below. Three attempts,
 * 1-second initial delay, 2x backoff: the exact same numbers
 * UpdateNoteWithTranslation.asl.json used, chosen so the two versions
 * behave identically under a transient failure, not just structurally
 * similar.
 */
public class S3UpdateNoteFunction implements RequestHandler<APIGatewayV2HTTPEvent, APIGatewayV2HTTPResponse> {

    /** EDIT ME: must match the DynamoDB table name created for this lab. */
    private static final String TABLE_NAME = "FileNotes";

    /** EDIT ME: same model/inference-profile ARN every Bedrock call in this course uses. */
    private static final String BEDROCK_MODEL_ID =
            "arn:aws:bedrock:ap-southeast-1:<YOUR-ACCOUNT-ID>:inference-profile/global.anthropic.claude-haiku-4-5-20251001-v1:0";

    private static final String TRANSLATE_SYSTEM_PROMPT =
            "You translate short, informal English notes into Vietnamese. Reply with ONLY "
                    + "the Vietnamese translation — no quotes, no explanation, no English.";

    /** Same numbers as UpdateNoteWithTranslation.asl.json's own Retry block, on purpose. */
    private static final int MAX_ATTEMPTS = 3;
    private static final long INITIAL_RETRY_DELAY_MILLIS = 1000;
    private static final double BACKOFF_RATE = 2.0;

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

        String body = event.getBody();
        if (body == null) {
            return APIGatewayV2HTTPResponse.builder()
                    .withStatusCode(400)
                    .withHeaders(Cors.HEADERS)
                    .withBody("No new note was submitted.")
                    .build();
        }

        String newNote = Boolean.TRUE.equals(event.getIsBase64Encoded())
                ? new String(Base64.getDecoder().decode(body), StandardCharsets.UTF_8)
                : body;

        // Step 1: translate. If this throws after MAX_ATTEMPTS, nothing
        // has been written anywhere yet — the old note and old
        // translation are both still sitting untouched in DynamoDB,
        // exactly as safely-retriable as the state machine version.
        String noteVi;
        try {
            noteVi = retryWithBackoff(() -> translateToVietnamese(newNote));
        } catch (RuntimeException e) {
            return APIGatewayV2HTTPResponse.builder()
                    .withStatusCode(500)
                    .withHeaders(Cors.HEADERS)
                    .withBody("Translation failed after " + MAX_ATTEMPTS + " attempts: "
                            + e.getMessage() + ". The old note and translation are unchanged.")
                    .build();
        }

        // Step 2: write both fields. If THIS throws after MAX_ATTEMPTS,
        // there is still nothing to compensate for — the translation
        // call had no side effect of its own, so the only possible
        // outcomes are "both fields written" or "neither field
        // written," never a half-updated row.
        try {
            retryWithBackoff(() -> {
                saveNote(key, newNote, noteVi);
                return null;
            });
        } catch (RuntimeException e) {
            return APIGatewayV2HTTPResponse.builder()
                    .withStatusCode(500)
                    .withHeaders(Cors.HEADERS)
                    .withBody("Saving the updated note failed after " + MAX_ATTEMPTS
                            + " attempts: " + e.getMessage() + ". The old note and translation "
                            + "should still be unchanged.")
                    .build();
        }

        return APIGatewayV2HTTPResponse.builder()
                .withStatusCode(200)
                .withHeaders(Cors.HEADERS)
                .withBody("Note updated successfully.\n"
                        + "Key:  " + key + "\n"
                        + "Note: " + newNote + "\n")
                .build();
    }

    /**
     * Same request shape as UpdateNoteWithTranslation.asl.json's
     * TranslateNoteToVietnamese state — same model ID, same system
     * prompt, same Anthropic Messages API body — just built as a JSON
     * string by hand instead of ASL's declarative Parameters block.
     * Blocking call: this thread does not proceed past BEDROCK.invokeModel(...)
     * until Bedrock's response (or an exception) comes back.
     */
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
        String responseJson = response.body().asUtf8String();

        // Same JSONPath as the state machine's ResultSelector
        // ($.Body.content[0].text), done by hand: find the "text"
        // field inside the first content block. A real production
        // parser would use a JSON library — this course has avoided
        // adding one so far (see S3ListFunction's own hand-built JSON),
        // and the same choice is kept here for consistency, not
        // because it's the better approach at any real scale.
        return extractTextField(responseJson);
    }

    /** Same PutItem shape as SaveUpdatedNoteToDynamoDB's Parameters block. */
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
     * BackoffRate: 2.0. Step Functions ran this logic for every Task
     * state in the old version, for free; every Lambda-orchestrator
     * function that wants the same resilience has to include this
     * itself, or call it from a shared helper — this course keeps it
     * inline per function, same "duplicated small file" tradeoff as
     * AuthCheck/Cors.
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
