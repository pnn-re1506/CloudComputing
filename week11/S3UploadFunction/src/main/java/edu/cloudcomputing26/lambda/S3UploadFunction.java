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
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.sfn.SfnClient;
import software.amazon.awssdk.services.sfn.model.DescribeExecutionRequest;
import software.amazon.awssdk.services.sfn.model.DescribeExecutionResponse;
import software.amazon.awssdk.services.sfn.model.ExecutionStatus;
import software.amazon.awssdk.services.sfn.model.SfnException;
import software.amazon.awssdk.services.sfn.model.StartExecutionRequest;
import software.amazon.awssdk.services.sfn.model.StartExecutionResponse;

/**
 * Week 11 upload. The note is always English. This handler translates
 * it once through OpenRouter, then uploads the file and asks
 * FileNotesOrchestration to store noteEN and noteVI. A translation
 * failure returns 500 before PutObject, so nothing is left in the bucket.
 *
 * Set OPENROUTER_API_KEY on the function. OPENROUTER_MODEL is optional
 * and defaults to openai/gpt-4o-mini. The function timeout must cover
 * the translation call plus the poll loop (45 seconds).
 */
public class S3UploadFunction implements RequestHandler<APIGatewayV2HTTPEvent, APIGatewayV2HTTPResponse> {

    private static final String BUCKET_NAME = "cloud26-phucnhan-bucket";
    private static final String STATE_MACHINE_ARN =
            "arn:aws:states:ap-southeast-1:353842237220:stateMachine:FileNotesOrchestration";
    private static final String OPENROUTER_URL = "https://openrouter.ai/api/v1/chat/completions";
    private static final String DEFAULT_MODEL = "openai/gpt-4o-mini";
    private static final String TRANSLATION_PROMPT =
            "You translate one short file note from English to Vietnamese. "
                    + "Reply with only the Vietnamese translation, without quotes or explanation.";

    private static final int MAX_POLL_ATTEMPTS = 40;
    private static final long POLL_INTERVAL_MILLIS = 500L;

    private static final S3Client S3 = S3Client.builder()
            .region(Region.AP_SOUTHEAST_1)
            .httpClientBuilder(UrlConnectionHttpClient.builder())
            .build();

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

        String encodedNote = (headers == null) ? null : headers.get("x-note");
        String noteEn = (encodedNote == null) ? "" : URLDecoder.decode(encodedNote, StandardCharsets.UTF_8);

        final String noteVi;
        try {
            noteVi = noteEn.isBlank() ? "" : translateToVietnamese(noteEn);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return error(500, "Interrupted while translating the note.");
        } catch (IOException | RuntimeException e) {
            return error(500, "Translating the note failed: " + e.getMessage());
        }

        try {
            PutObjectRequest putRequest = PutObjectRequest.builder()
                    .bucket(BUCKET_NAME)
                    .key(key)
                    .build();

            S3.putObject(putRequest, RequestBody.fromBytes(fileBytes));
        } catch (S3Exception e) {
            return error(500, "S3 error: " + e.awsErrorDetails().errorMessage()
                    + " (status " + e.statusCode() + ")");
        }

        String executionInput = "{"
                + "\"fileKey\":\"" + escapeJson(key) + "\","
                + "\"noteEN\":\"" + escapeJson(noteEn) + "\","
                + "\"noteVI\":\"" + escapeJson(noteVi) + "\","
                + "\"bucketName\":\"" + escapeJson(BUCKET_NAME) + "\""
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
                            .withBody("Uploaded successfully.\n"
                                    + "Bucket: " + BUCKET_NAME + "\n"
                                    + "Key:    " + key + "\n"
                                    + "Size:   " + fileBytes.length + " bytes\n"
                                    + "Note:   " + noteEn + "\n")
                            .build();
                }

                String errorName = describeResponse.error() == null
                        ? String.valueOf(describeResponse.status())
                        : describeResponse.error();
                String cause = describeResponse.cause() == null ? "" : describeResponse.cause();
                return error(500, errorName + (cause.isEmpty() ? "" : " — " + cause));
            }

            return error(500, "Orchestration still running after " + MAX_POLL_ATTEMPTS
                    + " polls. Execution: " + executionArn);

        } catch (SfnException e) {
            return error(500, "File uploaded, but starting the note orchestration failed: "
                    + e.awsErrorDetails().errorMessage()
                    + " (status " + e.statusCode() + ")");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return error(500, "Interrupted while waiting for the note orchestration.");
        }
    }

    /**
     * One chat completion. The key stays in the Lambda environment and
     * is never written into the page or the state-machine input.
     */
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
