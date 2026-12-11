# Lambda as Orchestrator — starter source

Source code for all eight Lambda functions behind this app's webapp, as of the start of
the "Lambda as Orchestrator" session — the seven Function URL-backed functions, plus
`check-token-is-valid-lambda/`, the shared-token-checking function every one of them calls
on every request. **This starter is self-contained: everything needed to deploy and warm
up this app's Lambda layer from scratch is included here**, even though
`check-token-is-valid-lambda/` is, in terms of course history, unchanged since the "AWS
Lambda" session — it's included again here so this zip never depends on a function from
an earlier session still existing in your account.

Two of the seven Function URL-backed functions — `S3UpdateNoteFunction` and
`S3UploadFunction` — are this session's own exercise: each is rewritten to call Bedrock
and DynamoDB directly instead of going through a Step Functions state machine. The other
five (`LoginFunction`, `S3DeleteFunction`, `S3DownloadFunction`, `S3GetBucketNameFunction`,
`S3ListFunction`) are included unchanged, as reference/working code, so the whole app can
be deployed and exercised end-to-end, not just the two functions being rewritten.

Every function here includes the `isWarmupPing` EventBridge warm-up guard (see
`LoginFunction.isWarmupPing`'s comment for the mechanism, and its own placement before
`Cors.isPreflight`, which would otherwise throw on a warm-up ping's event).

**No Cognito code is present anywhere in this starter.** Authentication here is still the
single shared-token check (`AuthCheck.isAuthorized`) from "Security of vs. in the Cloud" /
"AWS Lambda" — Cognito-based per-user authentication is new material for a later session
and is deliberately not part of this one.

**Important — `CheckTokenIsValid` needs its own warm-up rule too, separate from all seven
functions above.** Every one of these seven functions' `AuthCheck.isAuthorized(...)` calls
`check-token-is-valid-lambda/`'s own deployed function, `CheckTokenIsValid`, via a real
`lambda:InvokeFunction` call, on every single request — not a local check. Warming up
these seven functions' own sandboxes does nothing for `CheckTokenIsValid`
if it's cold: whichever of the seven happens to be invoked first after a quiet stretch pays
`CheckTokenIsValid`'s own cold-start cost *inline*, inside its own `Duration` — invisible as
an `Init Duration` on the caller's side, since the caller's own sandbox was never cold at
all. `CheckTokenIsValid` needs its own EventBridge rule, on the same `rate(5 minutes)`
schedule, with one real difference: its payload must be the **JSON-encoded string**
`"__cloud26-warmup-ping__"` (quotes included), not `{}` — `CheckTokenIsValid` implements
`RequestHandler<String, Boolean>`, so its input is a plain string, not an API Gateway event,
and its own warm-up detection is a direct string comparison against that exact sentinel
(see `CheckTokenIsValid.WARMUP_SENTINEL`), not `isWarmupPing`'s null-`requestContext` check.

**One more gap, found live even after `CheckTokenIsValid` got its own warm-up rule —
`AuthCheck.warmUp()`, already included in this starter's `AuthCheck.java`, and already
called from every function's own `isWarmupPing` branch.** Giving `CheckTokenIsValid` its own
warm-up rule keeps *that function* warm — it does nothing for *this function's own connection
to it*. Each of these seven functions' `AuthCheck` builds its own `LambdaClient`, used to make
the `lambda:InvokeFunction` call to `CheckTokenIsValid`. Every `isWarmupPing` branch used to
return before ever calling `AuthCheck.isAuthorized(...)` — so the ping kept the sandbox warm,
and even kept `CheckTokenIsValid` warm, but never touched `AuthCheck`'s own `LambdaClient`
connection. That connection went idle between real requests and paid a fresh connection cost
on the next real one — found live as a 6+ second login with no `Init Duration` on its
`REPORT` line, even with `CheckTokenIsValid` confirmed warm and fast at that exact moment.
`AuthCheck.warmUp()` fixes this by calling `isAuthorized(WARMUP_SENTINEL)` during the ping —
safe, since `CheckTokenIsValid` already special-cases that exact string and returns `false`
without ever comparing it to the real token. If you're extending this starter and add a new
function of your own, remember to add the matching `AuthCheck.warmUp()` call to its own
`isWarmupPing` branch — it does not happen automatically just because `AuthCheck.java` has
the method.

## Before building

Each function's `.java` file has values marked `EDIT ME` or wrapped in `<angle brackets>` —
fill these in before `mvn clean package`:

- `<YOUR-ACCOUNT-ID>` (`S3UpdateNoteFunction` and `S3UploadFunction` only) — your AWS
  account ID, inside the Bedrock inference-profile ARN. Use the same ARN you've already
  confirmed working in earlier sessions ("Adding AI to the Pipeline," "Delete and Update").
- `<your-bucket-name>` (every function except `LoginFunction` and `S3UpdateNoteFunction`,
  neither of which ever touches S3 — the second one only updates DynamoDB and re-translates
  via Bedrock) — the S3 bucket this app has used since the "S3" session. Must be the same
  value in every function that has it.
- `TABLE_NAME` (every function except `S3GetBucketNameFunction` and `LoginFunction`, which
  never touch DynamoDB) — already set to `"FileNotes"`, matching the table name from
  "Database Layer with DynamoDB." Change only if your own table is named differently.
- `check-token-is-valid-lambda/` has no `EDIT ME`/`<angle bracket>` values at all — its one
  configurable value, the shared secret token, is a Lambda **environment variable**
  (`TOKEN`), set after deployment in the Lambda console, not in the source.

## Building and deploying

```bash
cd check-token-is-valid-lambda && mvn clean package
cd ../S3UpdateNoteFunction && mvn clean package
cd ../S3UploadFunction && mvn clean package
cd ../LoginFunction && mvn clean package
cd ../S3DeleteFunction && mvn clean package
cd ../S3DownloadFunction && mvn clean package
cd ../S3GetBucketNameFunction && mvn clean package
cd ../S3ListFunction && mvn clean package
```

**Deploy `check-token-is-valid-lambda` first** — every one of the other seven functions
calls it on every request, so nothing else in this app works until it's live:
1. Create function `CheckTokenIsValid`, Java 21 runtime, upload
   `check-token-is-valid-lambda/target/check-token-is-valid-lambda.jar`.
2. Handler: `edu.cloudcomputing26.lambda.CheckTokenIsValid::handleRequest`.
3. Configuration → Environment variables → add `TOKEN` = your own secret value.
4. No Function URL needed — this one is only ever invoked via `lambda:InvokeFunction` from
   the other seven, never directly over HTTP.

See `check-token-is-valid-lambda/README.md` for the full walkthrough and a console test
checkpoint before wiring up anything else.

For `S3UpdateNoteFunction` and `S3UploadFunction`, deploy each as a **new** Lambda
function — don't overwrite the existing Step Functions-backed
`Cloud26S3UpdateNoteFunction`/`Cloud26S3UploadFunction`, so the old versions stay runnable
for comparison. Attach `resources/cto-lambda-bedrock-dynamodb-execution-policy.json` to
each one's execution role (same policy both functions need: Bedrock `InvokeModel` +
DynamoDB `PutItem`, plus S3 `PutObject`/`DeleteObject` for the upload function), and
create a Function URL for each.

The other five functions are unchanged from "Delete and Update, Then Cold Starts" and can
be deployed the same way they already were in that session, with their own execution
roles and Function URLs — each one's execution role needs `lambda:InvokeFunction` on
`CheckTokenIsValid`'s ARN, same as every session since "AWS Lambda."

See the lab handout for the full walkthrough, the questions to work through before
writing any code, and the checkpoints to verify both the happy path and the forced-failure
path.
