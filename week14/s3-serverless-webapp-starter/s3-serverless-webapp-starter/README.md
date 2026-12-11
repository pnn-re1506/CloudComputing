# S3 Serverless WebApp — pre-Cognito starter

The front end that calls all seven Lambda functions from
`labs/lambda-as-orchestrator-starter.zip`. This is the last version of the app before
Cognito-based per-user authentication — login still works by submitting a single shared
token (`AuthCheck.isAuthorized`) checked by each function, the same scheme since "Security
of vs. in the Cloud." No Cognito code, JWTs, or per-user identity is present anywhere in
this file.

## Before using

Every `*_URL` constant near the top of `index.html` is a placeholder:

```js
const LOGIN_URL = "https://EDIT-ME.lambda-url.ap-southeast-1.on.aws/";
const BUCKET_NAME_URL = "https://EDIT-ME.lambda-url.ap-southeast-1.on.aws/";
const LIST_URL = "https://EDIT-ME.lambda-url.ap-southeast-1.on.aws/";
const DOWNLOAD_URL = "https://EDIT-ME.lambda-url.ap-southeast-1.on.aws/";
const DELETE_URL = "https://EDIT-ME.lambda-url.ap-southeast-1.on.aws/";
const UPLOAD_URL = "https://EDIT-ME.lambda-url.ap-southeast-1.on.aws/";
const UPDATE_URL = "https://EDIT-ME.lambda-url.ap-southeast-1.on.aws/";
```

Build and deploy all seven functions from `labs/lambda-as-orchestrator-starter.zip` first,
create a Function URL for each in the Lambda console (Configuration → Function URL), then
paste each real URL in over its matching `EDIT-ME` placeholder above:

| Constant | Function |
|---|---|
| `LOGIN_URL` | `LoginFunction` |
| `BUCKET_NAME_URL` | `S3GetBucketNameFunction` |
| `LIST_URL` | `S3ListFunction` |
| `DOWNLOAD_URL` | `S3DownloadFunction` |
| `DELETE_URL` | `S3DeleteFunction` |
| `UPLOAD_URL` | `S3UploadFunction` |
| `UPDATE_URL` | `S3UpdateNoteFunction` |

`UPLOAD_URL` and `UPDATE_URL` point at this session's own rewritten functions (direct
Bedrock/DynamoDB calls, no Step Functions) — same wiring as every other endpoint, just a
new function behind it.

## Running it

Open `index.html` directly in a browser (no build step, no server) once every URL above is
filled in. Log in with the shared token, then upload, list, download, edit the note on,
and delete a file — the same feature set as every prior session's webapp, now entirely
served by Lambda Function URLs instead of Tomcat.
