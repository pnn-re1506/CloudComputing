# Lab: Deploying `lambda-as-orchestrator-starter.zip`, and Keeping It Warm with EventBridge

## Abbreviations used in this document

| Abbreviation | Full term |
|---|---|
| ARN | Amazon Resource Name (AWS's unique identifier format for a resource) |
| IAM | Identity and Access Management (AWS's user/permissions service) |
| JSON | JavaScript Object Notation |
| ms | milliseconds |

**You will need:** `labs/lambda-as-orchestrator-starter.zip`, downloaded and extracted into its own folder — this zip already contains the warm-up mechanism (`isWarmupPing`, `AuthCheck.warmUp()`) wired into all seven Function URL-backed functions, so you're deploying working code, not writing it. **This lab is about getting that code live and genuinely warm, not about building the warm-up logic yourself** — that part is done; today you deploy it correctly and prove, with real numbers, that it's actually working.

**This starter zip is self-contained — eight folders, not seven.** Alongside the seven functions behind this app's webapp, it also includes `check-token-is-valid-lambda/` — the shared-token-checking function every one of those seven calls on every request. You're deploying all eight today, from this one zip, regardless of whether a `CheckTokenIsValid` function already exists in your account from an earlier session.

**The question this lab answers:** a Lambda function's execution environment ("sandbox") goes cold after a period of no traffic, and the next request pays a real, visible cold-start cost (an `Init Duration` on its `REPORT` line, sometimes several seconds). EventBridge can ping a function on a schedule to stop that sandbox from ever going fully cold. But "ping the function" turns out to hide two sharper questions this lab makes you answer with real evidence, not assumption: **which sandbox**, exactly, does a ping keep warm — and is a warm sandbox always enough?

---

## Part 0 — Extract and fill in the starter zip

Unzip `lambda-as-orchestrator-starter.zip` into its own folder. **Read `README.md` at its top level before touching any code** — it tells you exactly which values are placeholders and which functions are "already correct, deploy as-is" vs. "this session's own exercise."

Each function's `.java` file has values marked `EDIT ME` or `<angle brackets>`. Fill in:

- `<your-bucket-name>` — your S3 bucket, same value in every function that touches S3.
- `<YOUR-ACCOUNT-ID>` — only in `S3UpdateNoteFunction`/`S3UploadFunction`'s Bedrock inference-profile ARN.
- `TABLE_NAME` — already `"FileNotes"`; leave it unless your own table is named differently.
- `check-token-is-valid-lambda/` has no placeholders at all — its one configurable value, the shared secret token, is a Lambda **environment variable**, set after deployment, not a value in the source.

**Question to consider before building anything:** open any one of the seven functions' `AuthCheck.java` files and find `isWarmupPing(...)` and `warmUp()`. What does `isWarmupPing` actually check to decide "this is a ping, not a real request" — and why can't it just check whether the body is empty? (It checks whether `event.getRequestContext() == null` — a real API Gateway Function URL request always has a populated `requestContext`; a plain EventBridge-scheduled invocation, with payload `{}`, does not. An empty body alone wouldn't distinguish a ping from a real request that happens to have no body, like a `GET` with query parameters only.)

### Build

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

### Deploy

**Deploy `check-token-is-valid-lambda` first** — every one of the other seven functions calls it, over a real `lambda:InvokeFunction` call, on every single request, so nothing else works until it's live:

1. Create function `CheckTokenIsValid`, Java 21 runtime, upload `check-token-is-valid-lambda/target/check-token-is-valid-lambda.jar`.
2. Handler: `edu.cloudcomputing26.lambda.CheckTokenIsValid::handleRequest`.
3. Configuration → Environment variables → add `TOKEN` = a secret value of your choosing.
4. No Function URL — this function is only ever invoked via `lambda:InvokeFunction` from the other seven, never directly over HTTP.

Each of the other seven functions' execution role needs `lambda:InvokeFunction` permission on `CheckTokenIsValid`'s own ARN — without it, every request will fail at the `AuthCheck.isAuthorized(...)` call with an `AccessDenied` from the invoke itself, not a 401/403 from the token check.

- `S3UpdateNoteFunction` and `S3UploadFunction` are **this session's own exercise** (see that session's own lab for the rewrite itself) — deploy each as a **new** function, don't overwrite the Step Functions-backed originals.
- The other five are unchanged reference code — deploy them the same way you already did in earlier sessions, reusing their existing execution roles and Function URLs where you have them, or creating fresh ones if this is a clean environment.

✅ **Checkpoint:** all eight functions are live — `CheckTokenIsValid` plus the seven behind this app's webapp, each of the seven with its own Function URL — and the webapp (`labs/s3-serverless-webapp-lambda-orchestrator/index.html`, with every `*_URL` constant filled in) can sign in, upload, list, download, update, and delete a file end-to-end — every function actually exercised at least once, by hand, before you schedule anything.

---

## Part 1 — What EventBridge actually is, and the one decision that defines a rule

**Amazon EventBridge** is AWS's managed event-routing service — it watches for **events** (something happened: an S3 upload, an EC2 state change, or, in today's case, nothing more than a clock) and routes matching ones to **targets** (something that should run in response: a Lambda function, an SQS queue, a Step Functions execution). Today you use exactly one of its capabilities: a **scheduled rule**, which doesn't wait for a real event at all — it generates one itself, on a fixed interval, with no upstream trigger except time passing.

A rule has three parts, and today's exercise is really about understanding each one precisely enough to not get it wrong:

1. **A schedule expression** — `rate(5 minutes)` for every rule in this app. (EventBridge also supports `cron(...)` expressions for calendar-based schedules — not needed here, since "keep this warm, indefinitely, on a fixed interval" is exactly what `rate(...)` means.)
2. **A target** — the specific Lambda function ARN to invoke.
3. **An input** — the literal payload EventBridge sends as that invocation's event. **This is the part most worth getting exactly right, and the one place a small mistake produces a confusing, hard-to-diagnose failure** — see Part 2.

**Question to consider:** why `rate(5 minutes)`, specifically, and not `rate(15 minutes)` or `rate(1 minute)`? (AWS's own documented guidance is that a Lambda execution environment can be reclaimed after roughly 5–15 minutes of inactivity, though the exact window isn't contractually guaranteed. `rate(5 minutes)` is comfortably inside that window with margin, without pinging so often it meaningfully adds to the function's invocation count/cost. There's no magic in the number — it's "confidently inside the reclaim window," not an exact AWS-published constant.)

---

## Part 2 — Creating the rules, and the one detail that breaks everything if you get it wrong

**You're creating eight rules total today: one per function (seven) plus one more for a function you haven't deployed yourself at all — `CheckTokenIsValid`.** Read why before creating anything.

### Why `CheckTokenIsValid` needs its own rule, separate from all seven

You deployed `CheckTokenIsValid` yourself in Part 0, from this same starter zip's `check-token-is-valid-lambda/` folder — so its ARN is simply `arn:aws:lambda:ap-southeast-1:<your-account-id>:function:CheckTokenIsValid`, no separate lookup needed.

Every one of these seven functions' `AuthCheck.isAuthorized(...)` makes a real `lambda:InvokeFunction` call to `CheckTokenIsValid` on **every single request**, not a local check. **Question to consider before reading the answer:** if you only create warm-up rules for your own seven functions, does `CheckTokenIsValid` ever go cold? (Yes — nothing above warms it. Its own sandbox is a completely separate execution environment from any of these seven, invoked only when one of them actually calls it. Keeping your seven warm does nothing for it.)

**Here's the part that makes this gap genuinely hard to notice without deliberately checking for it:** if `CheckTokenIsValid` is cold, whichever of your seven functions happens to be invoked first after a quiet stretch pays `CheckTokenIsValid`'s cold-start cost — but that cost shows up **inside that caller's own `Duration`**, not as an `Init Duration` anywhere, because the caller's own sandbox was never cold at all. **Say the practical consequence plainly:** you can stare at `S3ListFunction`'s own CloudWatch Logs, see no `Init Duration` on a slow request, and correctly but misleadingly conclude "this function's sandbox is warm" — while missing entirely that the multi-second delay you're actually seeing came from a function you never thought to check.

### Creating the seven function-level rules

For each of the seven functions, create a rule:

```bash
aws events put-rule \
  --name S3ListFunction-warmup \
  --schedule-expression "rate(5 minutes)" \
  --profile CTO --region ap-southeast-1
```

Then attach the target — **the payload here is `{}`, matching `isWarmupPing`'s null-`requestContext` check:**

```bash
aws events put-targets \
  --rule S3ListFunction-warmup \
  --targets '[{"Id":"1","Arn":"<your S3ListFunction ARN>","Input":"{}"}]' \
  --profile CTO --region ap-southeast-1
```

And grant EventBridge permission to actually invoke the function (a rule with no matching invoke permission creates successfully and simply never fires anything — this step is not optional, and its absence produces no error at rule-creation time):

```bash
aws lambda add-permission \
  --function-name Cloud26S3ListFunctionLambdaOrchestrator \
  --statement-id AllowEventBridgeWarmup \
  --action lambda:InvokeFunction \
  --principal events.amazonaws.com \
  --source-arn <the rule's own ARN, from put-rule's output> \
  --profile CTO --region ap-southeast-1
```

Repeat for all seven of your deployed functions, with each one's own real ARN and a matching rule name (`<FunctionName>-warmup` is this app's own naming convention — keep using it).

### Creating `CheckTokenIsValid`'s rule — the one genuine difference

**`CheckTokenIsValid` implements `RequestHandler<String, Boolean>`, not an API-Gateway-event handler — its input is a plain string, not a JSON object.** Its own warm-up detection is a direct string comparison against a sentinel value (`WARMUP_SENTINEL.equals(submittedToken)`), not `isWarmupPing`'s null-`requestContext` check. **This means its EventBridge target's `Input` must be the JSON-encoded string `"__cloud26-warmup-ping__"` — quotes included** — not `{}`.

**Question to consider before writing the command, since this is the exact mistake that's easy to make here:** if you send `Input: "{}"` to `CheckTokenIsValid` the same way you did for the other seven, what happens? (`{}` gets deserialized as the string `"{}"`, not an empty JSON object — `CheckTokenIsValid` compares it against `WARMUP_SENTINEL`, finds no match, and falls through into real handler logic, treating `"{}"` as a submitted token to check. It won't crash. It will simply never recognize the ping as a ping — the rule fires every 5 minutes, "succeeds," and does nothing to keep anything warm. **This is the kind of failure that looks completely fine in CloudWatch's Invocations/Errors metrics and is only caught by actually reading what the function did with the payload.**)

```bash
aws events put-rule \
  --name CheckTokenIsValid-warmup \
  --schedule-expression "rate(5 minutes)" \
  --profile CTO --region ap-southeast-1

aws events put-targets \
  --rule CheckTokenIsValid-warmup \
  --targets '[{"Id":"1","Arn":"<CheckTokenIsValid ARN>","Input":"\"__cloud26-warmup-ping__\""}]' \
  --profile CTO --region ap-southeast-1

aws lambda add-permission \
  --function-name CheckTokenIsValid \
  --statement-id AllowEventBridgeWarmup \
  --action lambda:InvokeFunction \
  --principal events.amazonaws.com \
  --source-arn <the rule's own ARN> \
  --profile CTO --region ap-southeast-1
```

**Notice the escaping in that `Input` value: `"\"__cloud26-warmup-ping__\""`.** The outer quotes are the shell's; the inner `\"..\"` are what actually needs to reach EventBridge as a JSON string literal. Getting this wrong (sending the bare, unquoted sentinel) is the single most common mistake in this exact step — if your rule "fires" with no errors but `CheckTokenIsValid` still looks cold on its next real invocation, check this first.

---

## Part 3 — A third rule you might not expect, even after the first two are right

**Even with all eight rules above correctly firing, there is still one more place a connection can quietly go cold — found live in this app, not as a hypothetical.** Each of your seven functions' `AuthCheck` builds its own `LambdaClient`, the SDK object used to actually make the `lambda:InvokeFunction` call to `CheckTokenIsValid`. **Question to consider, using what Part 2 already established:** does keeping `CheckTokenIsValid`'s own sandbox warm, by itself, also keep every caller's *connection to it* warm? (No — these are two different things. `CheckTokenIsValid`'s own warm-up rule keeps *that function's* sandbox from going cold. It says nothing about whether any particular caller's own pooled HTTPS connection to it has gone idle and needs to be re-established.)

**This is exactly why every `isWarmupPing` branch in this starter zip calls `AuthCheck.warmUp()` before returning** — open `AuthCheck.java` and find it:

```java
static void warmUp() {
    isAuthorized(WARMUP_SENTINEL);
}
```

This makes a **real** `lambda:InvokeFunction` call to `CheckTokenIsValid` during every warm-up ping — not skipping past it the way an early return otherwise would — which is what actually exercises (and keeps warm) this function's own `LambdaClient` connection. **It's safe to call during a ping specifically because `CheckTokenIsValid` already special-cases this exact sentinel string and returns `false` without ever comparing it to a real token** — so this call never succeeds, never needs to, and never risks treating a ping as a real authenticated request.

**You don't need to build this — it's already in the starter zip's `AuthCheck.java` and already wired into every function's `isWarmupPing` branch.** But if you ever add an eighth function of your own to this app, this is the one step that does **not** happen automatically just because `AuthCheck.java` has the method: you have to remember to call `AuthCheck.warmUp()` from that new function's own `isWarmupPing` branch yourself.

---

## Part 4 — Prove it's actually working, with real CloudWatch numbers, not a guess

**"I created the rules" is not the same claim as "this is actually warm." Prove it, the same way this course has asked you to prove every claim since the very first debugging session: with real evidence, not assumption.**

Wait at least 15–20 minutes after creating all eight rules (enough for several `rate(5 minutes)` cycles to have actually fired), then check:

```bash
aws cloudwatch get-metric-data \
  --metric-data-queries '[
    {"Id":"invocations","MetricStat":{"Metric":{"Namespace":"AWS/Lambda","MetricName":"Invocations","Dimensions":[{"Name":"FunctionName","Value":"Cloud26S3ListFunctionLambdaOrchestrator"}]},"Period":60,"Stat":"Sum"}},
    {"Id":"errors","MetricStat":{"Metric":{"Namespace":"AWS/Lambda","MetricName":"Errors","Dimensions":[{"Name":"FunctionName","Value":"Cloud26S3ListFunctionLambdaOrchestrator"}]},"Period":60,"Stat":"Sum"}},
    {"Id":"duration","MetricStat":{"Metric":{"Namespace":"AWS/Lambda","MetricName":"Duration","Dimensions":[{"Name":"FunctionName","Value":"Cloud26S3ListFunctionLambdaOrchestrator"}]},"Period":60,"Stat":"Maximum"}}
  ]' \
  --start-time "$(date -u -d '-20 minutes' +%Y-%m-%dT%H:%M:%SZ)" \
  --end-time "$(date -u +%Y-%m-%dT%H:%M:%SZ)" \
  --profile CTO --region ap-southeast-1
```

Run the same query, with the right `FunctionName`, against each of your seven functions and `CheckTokenIsValid`.

✅ **Checkpoint — three things to confirm, not one:**
1. **`Invocations` shows roughly one per 5-minute window**, for every one of the eight functions — not just your seven, and not skipping `CheckTokenIsValid`.
2. **`Errors` is zero** everywhere. A non-zero count here, with the rule otherwise "firing," is exactly the symptom of the escaping mistake named in Part 2 — or of a missing `lambda:AddPermission` grant.
3. **`Duration` on the ping invocations themselves is small** (low tens of ms for the simple functions; `CheckTokenIsValid`'s own warm-ping `Duration` should be a handful of ms, since it returns `false` on the sentinel immediately, before any real token comparison logic runs).

**The real test, the one that actually matters, isn't a metric at all — it's a live login, timed by hand, after a quiet stretch of at least 10–15 minutes with no other traffic:** sign in through the actual webapp and watch how long it takes. **If every rule above is correct, this should be fast — consistently under half a second, not several seconds.** If it's still slow, check CloudWatch Logs for that specific login's `REPORT` line:

- **An `Init Duration` present** → a genuine cold start — a brand-new sandbox was created for this request, meaning your warm-up rule for that specific function either isn't firing, isn't reaching this exact function, or isn't on a tight enough schedule. Check `events:PutTargets`'s own `Input` and the function ARN it points at.
- **No `Init Duration`, but still slow** → the sandbox was warm, but some *connection inside it* wasn't — exactly the `AuthCheck.warmUp()` scenario from Part 3, or (less likely, since this starter already includes the fix) a missing warm-up branch in some function entirely.

**The general lesson to walk away from this lab with, stated plainly:** "the function is warm" is not one fact — it's at least three separable facts (this function's own sandbox; the function it calls on every request; that caller's own SDK connection to it), each kept warm by a different, deliberate mechanism, and each one invisible to the others' metrics. A system can look warm from three different angles and still be cold from a fourth you haven't checked yet.
