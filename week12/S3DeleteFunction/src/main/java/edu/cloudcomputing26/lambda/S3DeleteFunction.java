package edu.cloudcomputing26.lambda;

import java.util.Map;

import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.RequestHandler;
import com.amazonaws.services.lambda.runtime.events.APIGatewayV2HTTPEvent;
import com.amazonaws.services.lambda.runtime.events.APIGatewayV2HTTPResponse;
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
 * Week 12 delete handler:
 *
 *   DELETE <function URL>?key=example.txt
 *
 * Starts FileDeleteOrchestration, which snapshots any existing note in
 * FileNotes, deletes the note first (with retries), and then deletes
 * the S3 object (with retries). If S3 deletion fails after retries,
 * the state machine restores the original DynamoDB item.
 *
 * Set the function timeout to 30 seconds so the poll loop covers both
 * S3 retries and compensating DynamoDB retries.
 */
public class S3DeleteFunction implements RequestHandler<APIGatewayV2HTTPEvent, APIGatewayV2HTTPResponse> {

    private static final String BUCKET_NAME = "cloud26-phucnhan-bucket";
    private static final String STATE_MACHINE_ARN =
            "arn:aws:states:ap-southeast-1:353842237220:stateMachine:FileDeleteOrchestration";

    private static final int MAX_POLL_ATTEMPTS = 50;
    private static final long POLL_INTERVAL_MILLIS = 500L;

    private static final SfnClient SFN = SfnClient.builder()
            .region(Region.AP_SOUTHEAST_1)
            .httpClientBuilder(UrlConnectionHttpClient.builder())
            .build();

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

        String executionInput = "{"
                + "\"fileKey\":\"" + escapeJson(key) + "\","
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
                            .withBody("Deleted successfully.\n"
                                    + "Bucket: " + BUCKET_NAME + "\n"
                                    + "Key:    " + key + "\n")
                            .build();
                }

                return error(500, formatFailure(describeResponse));
            }

            return error(500, "Delete orchestration still running after " + MAX_POLL_ATTEMPTS
                    + " polls. Execution: " + executionArn);

        } catch (SfnException e) {
            return error(500, "Starting the delete orchestration failed: "
                    + e.awsErrorDetails().errorMessage()
                    + " (status " + e.statusCode() + ")");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return error(500, "Interrupted while waiting for the delete orchestration.");
        }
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
