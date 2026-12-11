package edu.cloudcomputing26.lambda;

import java.io.IOException;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;

import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.RequestHandler;
import com.amazonaws.services.lambda.runtime.events.APIGatewayV2HTTPEvent;
import com.amazonaws.services.lambda.runtime.events.APIGatewayV2HTTPResponse;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.sfn.SfnClient;
import software.amazon.awssdk.services.sfn.model.DescribeExecutionRequest;
import software.amazon.awssdk.services.sfn.model.DescribeExecutionResponse;
import software.amazon.awssdk.services.sfn.model.ExecutionStatus;
import software.amazon.awssdk.services.sfn.model.SfnException;
import software.amazon.awssdk.services.sfn.model.StartExecutionRequest;
import software.amazon.awssdk.services.sfn.model.StartExecutionResponse;

/**
 * Week 12 edit-note handler:
 *
 *   PUT <function URL>?key=example.txt
 *   Header: X-Note: <URL-encoded English note>
 *
 * Translates the new English note once via OpenRouter before starting
 * FileNoteEditOrchestration. A translation error returns 500 immediately
 * without starting any execution, leaving DynamoDB untouched. The state
 * machine overwrites noteEN on the existing fileKey, then updates noteVI
 * under a consistency condition, and reverts the item if the second
 * update fails after retries.
 *
 * Set OPENROUTER_API_KEY on the function (OPENROUTER_MODEL is optional
 * and defaults to openai/gpt-4o-mini). Set the function timeout to
 * 45 seconds to cover translation plus polling.
 */
public class S3UpdateNoteFunction implements RequestHandler<APIGatewayV2HTTPEvent, APIGatewayV2HTTPResponse> {

    private static final String STATE_MACHINE_ARN =
            "arn:aws:states:ap-southeast-1:353842237220:stateMachine:FileNoteEditOrchestration";
    private static final String OPENROUTER_URL = "https://openrouter.ai/api/v1/chat/completions";
    private static final String DEFAULT_MODEL = "openai/gpt-4o-mini";
    private static final String TRANSLATION_PROMPT =
            "You translate one short file note from English to Vietnamese. "
                    + "Reply with only the Vietnamese translation, without quotes or explanation.";

    private static final int MAX_POLL_ATTEMPTS = 50;
    private static final long POLL_INTERVAL_MILLIS = 500L;

    private static final SfnClient SFN = SfnClient.builder()
            .region(Region.AP_SOUTHEAST_1)
            .httpClientBuilder(UrlConnectionHttpClient.builder())
            .build();

    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    private static final ObjectMapper JSON = new ObjectMapper();

    @Override
    public APIGatewayV2HTTPResponse handleRequest(APIGatewayV2HTTPEvent event, Context context) {
        if (Cors.isPreflight(event)) {
            return Cors.preflightResponse();
        }

        if (!AuthCheck.isAuthorized(event.getHeaders())) {
            return error(401, "Missing or incorrect token.");
        }

        Map<String, String> queryParams = event.getQueryStringParameters();
        String key = (queryParams == null) ? null : queryParams.get("key");
        if (key == null || key.isBlank()) {
            return error(400, "Missing 'key' query parameter. Try: ?key=<object-key>");
        }

        String noteEn = extractNoteEn(event);

        final String noteVi;
        try {
            noteVi = noteEn.isBlank() ? "" : translateToVietnamese(noteEn);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return error(500, "Interrupted while translating the note.");
        } catch (IOException | RuntimeException e) {
            return error(500, "Translating the note failed: " + e.getMessage());
        }

        String executionInput = "{"
                + "\"fileKey\":\"" + escapeJson(key) + "\","
                + "\"noteEN\":\"" + escapeJson(noteEn) + "\","
                + "\"noteVI\":\"" + escapeJson(noteVi) + "\""
                + "}";

        try {
            StartExecutionResponse startResponse = SFN.startExecution(StartExecutionRequest.builder()
                    .stateMachineArn(STATE_MACHINE_ARN)
                    .input(executionInput)
                    .build());

            String executionArn = startResponse.executionArn();

            for (int attempt = 1; attempt <= MAX_POLL_ATTEMPTS; attempt++) {
                DescribeExecutionResponse describeResponse = SFN.describeExecution(DescribeExecutionRequest.builder()
                        .executionArn(executionArn)
                        .build());

                if (describeResponse.status() == ExecutionStatus.RUNNING) {
                    Thread.sleep(POLL_INTERVAL_MILLIS);
                    continue;
                }

                if (describeResponse.status() == ExecutionStatus.SUCCEEDED) {
                    return APIGatewayV2HTTPResponse.builder()
                            .withStatusCode(200)
                            .withHeaders(Cors.HEADERS)
                            .withBody("Note updated successfully.\n"
                                    + "Key:    " + key + "\n"
                                    + "NoteEN: " + noteEn + "\n"
                                    + "NoteVI: " + noteVi + "\n")
                            .build();
                }

                return error(500, formatFailure(describeResponse));
            }

            return error(500, "Note edit orchestration still running after " + MAX_POLL_ATTEMPTS
                    + " polls. Execution: " + executionArn);

        } catch (SfnException e) {
            return error(500, "Starting the note edit orchestration failed: "
                    + e.awsErrorDetails().errorMessage()
                    + " (status " + e.statusCode() + ")");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return error(500, "Interrupted while waiting for the note edit orchestration.");
        }
    }

    /**
     * Reads the URL-encoded X-Note header (same convention as S3UploadFunction).
     * Falls back to request body if X-Note is absent and a body was supplied.
     */
    private static String extractNoteEn(APIGatewayV2HTTPEvent event) {
        Map<String, String> headers = event.getHeaders();
        String encodedNote = (headers == null) ? null : headers.get("x-note");
        if (encodedNote != null) {
            return URLDecoder.decode(encodedNote, StandardCharsets.UTF_8);
        }
        String body = event.getBody();
        if (body == null || body.isEmpty()) {
            return "";
        }
        return Boolean.TRUE.equals(event.getIsBase64Encoded())
                ? new String(Base64.getDecoder().decode(body), StandardCharsets.UTF_8)
                : body;
    }

    static String translateToVietnamese(String english) throws IOException, InterruptedException {
        String apiKey = System.getenv("OPENROUTER_API_KEY");
        if (apiKey == null || apiKey.isBlank()) {
            throw new IllegalStateException("OPENROUTER_API_KEY is not set.");
        }
        String model = System.getenv("OPENROUTER_MODEL");
        if (model == null || model.isBlank()) {
            model = DEFAULT_MODEL;
        }

        String requestJson = "{"
                + "\"model\":\"" + escapeJson(model) + "\","
                + "\"temperature\":0,"
                + "\"messages\":["
                + "{\"role\":\"system\",\"content\":\"" + escapeJson(TRANSLATION_PROMPT) + "\"},"
                + "{\"role\":\"user\",\"content\":\"" + escapeJson(english) + "\"}"
                + "]}";

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(OPENROUTER_URL))
                .timeout(Duration.ofSeconds(15))
                .header("Authorization", "Bearer " + apiKey)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(requestJson))
                .build();

        HttpResponse<String> response = HTTP.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new IOException("OpenRouter returned HTTP " + response.statusCode()
                    + ": " + truncate(response.body()));
        }

        JsonNode content = JSON.readTree(response.body())
                .path("choices")
                .path(0)
                .path("message")
                .path("content");
        String translated = unwrap(contentText(content));
        if (translated.isBlank()) {
            throw new IOException("OpenRouter response did not include a translation.");
        }
        return translated;
    }

    private static String contentText(JsonNode content) {
        if (content.isTextual()) {
            return content.asText();
        }
        if (!content.isArray()) {
            return "";
        }
        StringBuilder text = new StringBuilder();
        for (JsonNode part : content) {
            if (part.isTextual()) {
                text.append(part.asText());
            } else if (part.path("text").isTextual()) {
                text.append(part.path("text").asText());
            }
        }
        return text.toString();
    }

    /** Drops one matching pair of quotes when the model wraps the translation. */
    static String unwrap(String text) {
        if (text == null) {
            return "";
        }
        String trimmed = text.trim();
        if (trimmed.length() >= 2) {
            char first = trimmed.charAt(0);
            char last = trimmed.charAt(trimmed.length() - 1);
            if ((first == '"' && last == '"') || (first == '\'' && last == '\'')) {
                return trimmed.substring(1, trimmed.length() - 1).trim();
            }
        }
        return trimmed;
    }

    private static String truncate(String value) {
        if (value == null) {
            return "";
        }
        String oneLine = value.replaceAll("\\s+", " ").trim();
        return oneLine.length() <= 300 ? oneLine : oneLine.substring(0, 300);
    }

    private static String formatFailure(DescribeExecutionResponse describeResponse) {
        String errorName = describeResponse.error() == null
                ? String.valueOf(describeResponse.status())
                : describeResponse.error();
        String cause = describeResponse.cause() == null ? "" : describeResponse.cause();
        return errorName + (cause.isEmpty() ? "" : " — " + cause);
    }

    private static APIGatewayV2HTTPResponse error(int status, String message) {
        return APIGatewayV2HTTPResponse.builder()
                .withStatusCode(status)
                .withHeaders(Cors.HEADERS)
                .withBody(message)
                .build();
    }

    static String escapeJson(String value) {
        if (value == null) {
            return "";
        }
        return value
                .replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", "\\n")
                .replace("\r", "\\r")
                .replace("\t", "\\t");
    }
}
