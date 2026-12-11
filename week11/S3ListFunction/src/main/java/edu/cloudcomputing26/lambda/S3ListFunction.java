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
 * Lists every object in the bucket and attaches both stored notes.
 * Week 11 items have noteEN and noteVI. Items written in week 9 and
 * week 10 only have note; that value is returned as noteEN and noteVI
 * is empty until the file is uploaded again.
 */
public class S3ListFunction implements RequestHandler<APIGatewayV2HTTPEvent, APIGatewayV2HTTPResponse> {

    private static final String BUCKET_NAME = "cloud26-phucnhan-bucket";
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

        try {
            ListObjectsV2Request listRequest = ListObjectsV2Request.builder()
                    .bucket(BUCKET_NAME)
                    .build();

            ListObjectsV2Response listResponse = S3.listObjectsV2(listRequest);

            StringBuilder json = new StringBuilder("[");
            boolean first = true;
            for (S3Object object : listResponse.contents()) {
                if (!first) {
                    json.append(",");
                }
                first = false;
                Notes notes = notesFor(object.key());
                json.append("{")
                        .append("\"key\":\"").append(escapeJson(object.key())).append("\",")
                        .append("\"size\":").append(object.size()).append(",")
                        .append("\"lastModified\":\"").append(object.lastModified()).append("\",")
                        .append("\"noteEN\":\"").append(escapeJson(notes.noteEn)).append("\",")
                        .append("\"noteVI\":\"").append(escapeJson(notes.noteVi)).append("\"")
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

    /** noteEN falls back to the week 9 attribute name "note" when noteEN was never written. */
    private static Notes notesFor(String key) {
        GetItemRequest getRequest = GetItemRequest.builder()
                .tableName(TABLE_NAME)
                .key(Map.of("fileKey", AttributeValue.fromS(key)))
                .build();

        GetItemResponse getResponse = DYNAMO_DB.getItem(getRequest);
        if (!getResponse.hasItem()) {
            return new Notes("", "");
        }

        Map<String, AttributeValue> item = getResponse.item();
        String noteEn = attributeText(item.get("noteEN"));
        if (item.get("noteEN") == null) {
            noteEn = attributeText(item.get("note"));
        }
        return new Notes(noteEn, attributeText(item.get("noteVI")));
    }

    private static String attributeText(AttributeValue value) {
        if (value == null || value.s() == null) {
            return "";
        }
        return value.s();
    }

    private static final class Notes {
        private final String noteEn;
        private final String noteVi;

        private Notes(String noteEn, String noteVi) {
            this.noteEn = noteEn;
            this.noteVi = noteVi;
        }
    }
}
