# Lab: Adding Users with Accounts (Amazon Cognito)

## Abbreviations used in this document

| Abbreviation | Full term |
|---|---|
| JWT | JSON Web Token |
| JWKS | JSON Web Key Set |
| SDK | Software Development Kit |
| ARN | Amazon Resource Name (AWS's unique identifier format for a resource) |
| JSON | JavaScript Object Notation |
| RSA | Rivest–Shamir–Adleman (the public-key cryptosystem used to sign/verify these tokens) |
| UI | User Interface |
| IAM | Identity and Access Management (AWS's user/permissions service — careful not to confuse with Cognito, which manages *this app's* users, not AWS console access) |

**You will need:** your working app from "Lambda as Orchestrator" — `S3UploadFunction`/`S3UpdateNoteFunction` calling Bedrock and DynamoDB directly, no Step Functions. Today's starting point is a **fresh copy**, not an edit — download `labs/adding-users-with-accounts-starter.zip` and the webapp from `labs/s3-serverless-webapp-cognito/`. **Use the zip, not `labs/s3-serverless-lambdas-cognito/` directly** — that folder is the instructor's own completed reference solution for this whole session, including the Part 4 fix you're about to build yourself; the zip is the same starting code with that one gap still open, exactly as you're meant to find it.

**What's different about today, worth saying up front:** every other session has touched one or two functions. Today touches **all seven** — this is the first time this app has had the concept of an individual user at all, and that concept ripples through every single function that checks who's calling it.

**Before you start:** you'll need access to a Cognito User Pool and App Client — check with your instructor for the pool ID and app client ID (don't create your own pool; this course's pool already exists and is shared across the class, same as the shared S3 bucket and DynamoDB table). You'll also need the new IAM policy `cto-lambda-cognito-auth-execution-policy.json` attached to your `LoginFunction`'s execution role, and the existing `cto-lambda-dynamodb-execution-policy.json` attached to your `S3DownloadFunction`'s execution role (a new need — that function never touched DynamoDB before today). Finally, if you did not already build EventBridge warm-up rules for your seven functions in "Lambda as Orchestrator," Part 0b below walks you through adding them now — you'll need permission to run `events:PutRule`/`events:PutTargets` and `lambda:AddPermission`, scoped to your own functions; ask your instructor if `CTO` doesn't have this yet.

---

## Part 0a — Follow-up: what would Provisioned Concurrency actually cost on all seven functions?

**This is a real question from last week, worth working through before today's new material.** "More About Lambdas" introduced cold starts and named Provisioned Concurrency (PC) as the fix, but never priced it out.

**The pricing model:**
- PC is billed per **GB-second**, for as long as the configuration stays active — whether or not the function is actually invoked. This is different from Lambda's normal billing, which only charges for real invocation time.
- Rate in `ap-southeast-1`: **≈$0.0000041667 per GB-second**.
- `GB allocated × number of provisioned instances × price per GB-s × seconds the config stays active`.

**Work it out yourself before checking the numbers below:** if you left PC on, 1 instance, 24/7, for a 30-day month (2,592,000 seconds), what would it cost for one 512MB function? (≈$5.40/month per function → ≈$37.80/month for all seven. At 128MB instead: ≈$1.35/month per function → ≈$9.46/month for all seven.)

**Question to consider:** can PC be switched on and off the same way you'd stop/start an EC2 instance to save cost on evenings and weekends? (Yes, via `aws lambda put-provisioned-concurrency-config` / `delete-provisioned-concurrency-config`, scoped to a specific version or alias, not "the function" as a whole — but it is NOT instant. AWS has to actually spin up that many warm execution environments first, moving from `IN_PROGRESS` to `READY`, typically tens of seconds — and billing starts at `IN_PROGRESS`, not once it's actually ready.)

**Question to consider:** if billing starts the moment you request PC, not once it's actually warm, does toggling it on/off around exact class start/end times save the full amount you'd expect? (A bit less — there's a paid-but-not-yet-ready warm-up tail at the start of every activation, the same reason this course has never pretended EC2 boot time is free either.)

---

## Part 0b — Since Provisioned Concurrency isn't worth it here: keeping the seven functions warm with EventBridge instead

**The honest conclusion from Part 0a:** $9–$38/month is not worth paying for a classroom app invoked occasionally by a handful of students. But the underlying problem — cold starts after an idle stretch — is still real, and there's a cheaper, weaker alternative worth actually building: **a scheduled EventBridge rule that pings each function on a timer, just to keep one execution environment warm.**

**Be honest about the cost up front too, so this doesn't read as a free lunch:** a rule firing every 5 minutes, 24/7, is 288 invocations/day per function — tiny, but not literally $0, and it runs nights and weekends whether or not anyone's using the app. It only keeps **one** environment warm per function, so it does nothing for concurrent requests.

### Read before wiring anything up

Open `LoginFunction.java` (or any of your seven functions) and find the `isWarmupPing` check, near the very top of `handleRequest`:

```java
if (isWarmupPing(event)) {
    return APIGatewayV2HTTPResponse.builder()
            .withStatusCode(200)
            .withBody("warm")
            .build();
}
```
```java
private static boolean isWarmupPing(APIGatewayV2HTTPEvent event) {
    return event.getRequestContext() == null;
}
```

**Question to consider before touching the CLI:** every one of your functions is invoked via its Lambda Function URL, so the event it normally receives is an `APIGatewayV2HTTPEvent` with a populated `requestContext`, built by AWS from the real HTTP request. What's the simplest possible JSON payload that makes `isWarmupPing` return `true`? (The literal two-character object `{}`. Jackson, the JSON deserializer Lambda uses to build this event, leaves any field missing from the incoming JSON as `null` on the Java object — so a payload with no fields at all leaves `requestContext` null, which is the one signal this check looks for. No field needs to look like a real request; it only needs to be falsy on the one field the handler actually reads.)

**Confirm this yourself, live, by reading the code — don't take it on faith:** check that all seven of your functions (`LoginFunction`, `S3UploadFunction`, `S3UpdateNoteFunction`, `S3ListFunction`, `S3DownloadFunction`, `S3GetBucketNameFunction`, `S3DeleteFunction`) actually have this guard, and that it runs before anything else in `handleRequest` — in particular, before any CORS preflight check, which calls methods on `requestContext` that would throw a `NullPointerException` on a warm-up ping if reached first.

### Wire up the EventBridge side

One rule per function, same three commands each time, on a 5-minute schedule:

```bash
aws events put-rule \
  --name <function-name>-warmup \
  --schedule-expression "rate(5 minutes)" \
  --profile CTO --region ap-southeast-1

aws lambda add-permission \
  --function-name <function-name> \
  --statement-id <function-name>-warmup-eventbridge \
  --action lambda:InvokeFunction \
  --principal events.amazonaws.com \
  --source-arn arn:aws:events:ap-southeast-1:<account-id>:rule/<function-name>-warmup \
  --profile CTO --region ap-southeast-1

aws events put-targets \
  --rule <function-name>-warmup \
  --targets '[{"Id":"1","Arn":"arn:aws:lambda:ap-southeast-1:<account-id>:function:<function-name>","Input":"{}"}]' \
  --profile CTO --region ap-southeast-1
```

Repeat for each of your seven functions, substituting the real function name and your own account ID each time.

**Question to consider:** which field in these three commands is the one that actually has to be exactly `{}` for `isWarmupPing` to work, and what does the other command (`add-permission`) do instead? (`put-targets`' `"Input":"{}"` is the literal JSON string EventBridge hands the function on every scheduled firing — that's the field `isWarmupPing` depends on. `add-permission` has no payload of its own; it's a separate, necessary step granting EventBridge permission to invoke a Lambda it otherwise couldn't call — the same resource-policy concept as any other cross-service Lambda permission this course has granted.)

### Checkpoint — then an open question worth sitting with

✅ **Checkpoint:** wait at least 10 minutes, then check each function's CloudWatch Logs (or metrics) and confirm it's actually being invoked roughly every 5 minutes, with no errors.

**A harder question, worth testing yourself rather than assuming the ping fixes everything:** right after setting this up, open your webapp cold (first visit in a while) and use it end to end — sign in, list files, download, etc. Does every single function feel instantly fast, or does at least one step still feel slow the first time, even though you just confirmed via the checkpoint above that nothing is cold? **If something still feels slow:** check that function's CloudWatch Logs for the slow request's `REPORT` line. Does it have an `Init Duration` field? (If it doesn't, the Lambda sandbox itself wasn't cold — the time went somewhere *inside* the handler. The most likely cause: the handler's AWS SDK client — to Cognito, DynamoDB, or S3 — had its own connection go idle between pings, since `isWarmupPing`'s short-circuit returns before the handler ever touches that client. The `{}` ping keeps the sandbox warm; it does nothing for a connection it never opens.) **What would actually fix this, if you wanted to chase it further:** not a higher ping frequency on its own — making the warm-up branch issue one cheap, real call through the same SDK client the handler's real logic uses (e.g. a `DescribeTable`/`GetItem` for DynamoDB, a `HeadBucket` for S3, a `GetUser` for Cognito) before returning `"warm"`, so the ping actually exercises the connection, not just the sandbox.

### Don't stop at your seven functions — `CheckTokenIsValid` needs warming up too

**Open `AuthCheck.java` in any of your seven functions and look at `isAuthorized(String submittedToken)` closely.** It doesn't check anything locally — it makes a real `lambda:InvokeFunction` call to a separate, already-deployed function, `CheckTokenIsValid` (from the "AWS Lambda" session), on every single request.

**Question to consider, before assuming the five rules you just built cover everything:** does warming up your seven functions also keep `CheckTokenIsValid` warm? (No. It's a genuinely separate function with its own independent cold-start risk, invoked indirectly, that none of your seven rules touch at all. If `CheckTokenIsValid` goes cold, whichever of your seven functions happens to be called first after a quiet stretch pays its cold-start cost — but that cost lands *inside that caller's own `Duration`*, not as a visible `Init Duration` anywhere, because the caller's own sandbox was never actually cold. This is the exact same slow-but-not-cold signature from the question above, just one hop further downstream — inside a function your function calls, not inside your function's own handler.)

**Confirm this yourself before fixing it:** check `CheckTokenIsValid`'s own `Invocations` metric in CloudWatch. A function with a real warm-up rule shows a clean drumbeat — an invocation roughly every 5 minutes, no gaps. One without shows sparse, bursty activity that only tracks real usage.

**Now wire up its warm-up rule — same shape, one real difference.** `CheckTokenIsValid implements RequestHandler<String, Boolean>` — its input is a plain JSON string, not an API Gateway event, so the `isWarmupPing` null-`requestContext` trick doesn't apply here. **Question to consider:** if this function can't check for a missing `requestContext`, how does it recognize a warm-up ping instead? Look at `CheckTokenIsValid.WARMUP_SENTINEL` before answering. (A direct string comparison against `"__cloud26-warmup-ping__"` — so the EventBridge payload for this one function has to be that exact JSON-encoded string, quotes included, not `{}`.)

```bash
aws events put-rule \
  --name CheckTokenIsValid-warmup \
  --schedule-expression "rate(5 minutes)" \
  --profile CTO --region ap-southeast-1

aws lambda add-permission \
  --function-name CheckTokenIsValid \
  --statement-id CheckTokenIsValid-warmup-eventbridge \
  --action lambda:InvokeFunction \
  --principal events.amazonaws.com \
  --source-arn arn:aws:events:ap-southeast-1:<account-id>:rule/CheckTokenIsValid-warmup \
  --profile CTO --region ap-southeast-1

aws events put-targets \
  --rule CheckTokenIsValid-warmup \
  --targets '[{"Id":"1","Arn":"arn:aws:lambda:ap-southeast-1:<account-id>:function:CheckTokenIsValid","Input":"\"__cloud26-warmup-ping__\""}]' \
  --profile CTO --region ap-southeast-1
```

✅ **Checkpoint:** wait at least 10 minutes, then confirm `CheckTokenIsValid`'s `Invocations` metric shows the same clean ~5-minute drumbeat your other seven functions already have, with zero errors.

**The general lesson worth taking away from this, past just this one function:** a warm-up strategy built by listing the functions your frontend calls directly can still miss a function none of them are, but all of them call internally. The question isn't just "which functions does my webapp talk to" — it's "which functions does a request actually touch, all the way down," including any hop happening behind the scenes.

### Still slow after all that? One more connection the ping skips — inside your OWN functions

Even with `CheckTokenIsValid`'s own warm-up rule live and confirmed, a real login can still take **several seconds**, with no `Init Duration` on the `REPORT` line — a warm sandbox, slow handler, same signature as before. Check `CheckTokenIsValid`'s own metrics at that exact moment: it can be warm and fast (1–2 ms) while the login itself is still slow. **Question to consider before reading on:** if `CheckTokenIsValid` itself is warm, where else could the time be going?

Look again at your own `AuthCheck.isAuthorized(String)` — specifically, the `LambdaClient CLIENT` it builds and calls `CLIENT.invoke(...)` on. Then look at your `isWarmupPing` branch again. Does it ever call `AuthCheck.isAuthorized(...)`? (No — it returns `"warm"` before reaching it, same as every other early-return warm-up branch in this app.) **So the ping keeps your function's own sandbox warm, and even keeps `CheckTokenIsValid` warm, but never exercises `AuthCheck`'s own `LambdaClient` connection** — the thing that actually makes the `lambda:InvokeFunction` call to `CheckTokenIsValid` in the first place. That connection goes idle between real requests and pays a fresh connection cost on the next real one.

**Worth sitting with:** `CheckTokenIsValid` being warm and `AuthCheck`'s connection *to* `CheckTokenIsValid` being warm are two different things. Fixing one doesn't fix the other.

**Fix it the same way you'd fix the Cognito/DynamoDB/S3 version of this problem from earlier in this lab — one cheap, real call through the client during the ping, using the sentinel string `CheckTokenIsValid` already treats specially:**

```java
private static final String WARMUP_SENTINEL = "__cloud26-warmup-ping__";

static void warmUp() {
    isAuthorized(WARMUP_SENTINEL);
}
```

Then call it from your warm-up branch, before returning:

```java
if (isWarmupPing(event)) {
    AuthCheck.warmUp();
    return APIGatewayV2HTTPResponse.builder()
            .withStatusCode(200)
            .withBody("warm")
            .build();
}
```

**Question to consider:** why is calling `isAuthorized(WARMUP_SENTINEL)` here safe — why can't this ever accidentally authorize a real request? (`CheckTokenIsValid` special-cases `WARMUP_SENTINEL` and returns `false` immediately, without ever comparing it to the real `TOKEN` — so this always returns `false`, same as any other wrong token would.)

**Before moving on, re-check your own seven functions against the claim that all of them have an `isWarmupPing` branch.** At least one function in this app was found, live, to have none at all — its ping fell straight through into real handler logic every time, which still *happened* to keep its sandbox warm, but never warmed anything inside the handler. Don't trust a table (even this lab's own) over the actual code in front of you.

✅ **Checkpoint:** redeploy all seven functions with this fix, wait at least 10 minutes, then open your webapp cold and sign in. It should feel fast now — if it doesn't, pull the `REPORT` log line for that request and check for `Init Duration` again before assuming this fix didn't work.

---

## Part 0 — Two different questions this app has never asked separately

Before touching any code, get precise about two terms you'll see used all through this lab:

- **Authentication ("AuthN"): *who are you?*** Proving an identity — a password check, a token, a JWT signature.
- **Authorization ("AuthZ"): *what are you allowed to do?*** A separate question, which only makes sense to ask once authentication has already been answered. "This is definitely Alice" and "Alice is allowed to delete this specific file" are two different claims — the first can be true while the second is false.

**Question to consider, using this app's own history:** has any earlier version of this app — any session before today — ever actually done authorization? (No, not really, and barely even authentication. `CheckTokenIsValid` only ever checked "does this caller know the one shared secret" — it couldn't tell one real person from another, so there was never more than one indistinguishable "identity" for an authorization question to apply to.)

### What Amazon Cognito actually is, before you touch any of it

Today's authentication is built on **Amazon Cognito** — AWS's managed user-identity service. Two pieces of vocabulary you'll see constantly for the rest of this lab:

- **A User Pool** is the actual directory of accounts — every username, (hashed, never plaintext) password, and verified email. This app's pool is `Cloud26UserPool`. Cognito itself stores and checks passwords; this app's own code never sees one come back, only sends one *to* Cognito.
- **An App Client** is a registered caller against that pool — not a user, a specific *application* allowed to sign people up and sign them in, with its own settings. This app has exactly one, `Cloud26WebAppClient`, deliberately created **without** a client secret, because a secret can never actually stay confidential in client-side JavaScript running in a browser — anyone can open dev tools and read it straight out of the page.

**Don't let "no client secret" sound like "this app sends no secrets" — it doesn't mean that.** Your own password still goes out over the wire every time you sign in. These are two different credentials: the client secret would identify *the application itself* to Cognito (the same role an API key plays for a backend service); your password identifies *you*, and `InitiateAuth` genuinely needs it to prove that. Dropping the client secret didn't make this app less careful with secrets — it just removed a credential a browser could never have protected anyway. Your password is protected a different way entirely: TLS on the connection to Cognito, plus Cognito storing it hashed on its own side, never anything to do with whether the app client has a secret.

**Question to consider:** if the User Pool holds every account, what would it mean for the SAME pool to have a second App Client? (A second application — say, a future mobile app — authenticating the exact same users, with its own separate settings, but against the identical account directory. One pool, more than one registered caller, is a normal, supported shape — this app just happens to have only one.)

**One more thing worth knowing, even though this lab doesn't build it:** Cognito can do considerably more than sign-up/sign-in — multi-factor authentication, password-reset-via-email (this pool's account-recovery setting is already configured for it, even though `LoginFunction` never calls the API that would use it), and federated social sign-in (Google, Apple, and similar) are all real, existing features of the exact same service, just not ones today's app turns on. Keep this in mind for the closing discussion.

**What the rest of this lab actually is, in these terms:**
- **Parts 1 and 2 build real authentication** — a real Cognito identity, verified locally, for the first time ever in this app.
- **Part 3 finds a bug that's neither authentication nor authorization — a third category, information disclosure** — where the system correctly knows who's real and who isn't, but its own error messages accidentally tell an outside attacker more than they should ever learn.
- **Part 4 is where authorization finally becomes possible — and where you'll find a second, different real bug in this app's own current code.** Having a real, verified identity is necessary for authorization, but it is **not sufficient on its own** — a function can correctly verify exactly who you are and still have no idea whether you're allowed to do the specific thing you're asking to do. Part 4 is exactly that gap, and you'll both find it and fix it yourself.

**Keep this question in mind as you work through Parts 1–4:** at every point where this app checks a token, ask yourself — is this check actually asking "who is this?", or has it quietly started asking "is this person allowed to do THIS specific thing?" The two questions look similar in code (often just one `if` statement either way) and it's easy to write one when you meant the other. **And in Part 3 specifically, a third question to keep separate from both:** is this response accidentally answering a question nobody asked — "does this account exist at all" — just by the shape of what it says back?

---

## Part 1 — What a JWT is, and why `AuthCheck` no longer needs to call another Lambda

### Read before changing anything

Open `labs/s3-serverless-lambdas-cognito/S3ListFunction/.../AuthCheck.java` — **this is already rewritten, this session's reference solution, not something you build from scratch.** Your job in this part is to understand it well enough to deploy it correctly and explain what it's doing, not to write it yourself.

**Decode a real JWT before reading the code that verifies one.** Sign in once (console, CLI, or the old webapp's sign-in form once it exists) and get a real Cognito ID token. Paste it into [jwt.io](https://jwt.io) (or just `base64 -d` its middle, dot-separated segment yourself). **Look at the payload — `sub`, `email`, `aud`, `iss`, `exp`.** None of it is encrypted; all of it is just base64-encoded JSON, readable by anyone. **Question to consider:** if anyone can read a JWT's contents, what actually stops someone from editing the payload — say, changing `sub` to someone else's user ID — and using the edited token? (The signature. The payload and header are signed together; editing either one, even by a single character, makes the signature no longer match. Verifying a JWT means checking that signature, not "trusting" the readable claims on their own.)

**A harder question, worth actually working through rather than taking "the signature doesn't match" on faith:** verifying a signature uses Cognito's PUBLIC key — the one anyone can get from the JWKS endpoint. If the key is public, what actually stops someone from forging a brand-new signature for their own edited payload? Think about what "signing" and "verifying" each really do, step by step, before reading the answer. (Verifying first hashes the token's own header+payload locally — SHA-256, no key involved, anyone could compute this same hash for any input they want. The actual security is in the NEXT step: the signature segment is Cognito's private key encrypting that hash; verifying means decrypting the signature with the public key and checking it matches a hash you just computed fresh. An attacker can edit the payload AND compute its new hash freely — what they can't do is produce a signature that decrypts to that new hash, because that requires the PRIVATE key, which only Cognito has. The hash itself needs no key and proves nothing by itself; it only exists to make RSA signing practical on an arbitrary-length message. The forgery-proof part is entirely the encrypt-with-private-key / decrypt-with-public-key step.)

### Questions to work through

**The one question this whole part hinges on:** the old `AuthCheck.isAuthorized(String)` called a separate Lambda function (`CheckTokenIsValid`) over the network, on every single request. The new `verifiedUsername(...)` never calls another Lambda at all. What does it do instead, and why doesn't it need a network call per request? (It fetches Cognito's public signing keys — the JWKS — ONCE, cached in a `static final` field, same pattern as every AWS SDK client this app has ever built. After that, verifying any individual token is pure local computation: check the signature against the cached public key, check `exp`/`iss`/`aud` against expected values. No further network calls, ever, for that execution environment's lifetime.)

**A sharper question, about what changed in the method's own signature:** the old method returned `boolean`. The new one returns a `String` (the username) or `null`. Why is this change necessary, not just a style preference? (A shared-secret check can only ever answer yes/no — the secret itself carries no identity. A verified JWT's claims genuinely ARE an identity, once the signature checks out — `sub` is a real, stable, per-user value. Returning only `true`/`false` would throw that identity away right after computing it, forcing every caller that needs to know WHO (not just whether) to redo work that already happened.)

### Deploy and verify

```bash
cd labs/s3-serverless-lambdas-cognito/S3GetBucketNameFunction && mvn clean package
```

Deploy as a new Lambda function (e.g. `Cloud26S3GetBucketNameFunctionCognito`), create a Function URL, and confirm:

✅ **Checkpoint:** a request with no `Authorization` header, or an old shared-token-style header, gets `401`. A request carrying a real, valid Cognito ID token (get one via AWS CLI: `aws cognito-idp initiate-auth --auth-flow USER_PASSWORD_AUTH --client-id <your app client id> --auth-parameters USERNAME=<you>,PASSWORD=<yours>` — ask your instructor if you don't have a confirmed account yet) succeeds.

---

## Part 2 — Rewrite `LoginFunction`: real sign-up, confirmation, and sign-in

### The requirement

Rewrite `labs/s3-serverless-lambdas-cognito/LoginFunction/.../LoginFunction.java` so one Function URL handles three actions, routed by `?action=...`:

1. **`?action=signup`** — body `{"username": ..., "password": ..., "email": ...}`, calling Cognito's `SignUp`.
2. **`?action=confirm`** — body `{"username": ..., "code": ...}`, calling `ConfirmSignUp` with the code Cognito emails.
3. **`?action=signin`** — body `{"username": ..., "password": ...}`, calling `InitiateAuth` with `AuthFlowType.USER_PASSWORD_AUTH`, returning the resulting ID token as the raw response body.

### Questions to work through before you write any code

**Think about ordering, concretely:** can a freshly signed-up account sign in immediately? Try it and see, before reading further. (No — this pool requires email verification first. A sign-in attempt before confirming returns `UserNotConfirmedException`. This is a real requirement, not an artificial one: it's what stops someone signing up with an email address they don't control.)

**Think about what the response to a successful sign-in actually is.** It's not a status code, not a JSON wrapper — it's the ID token itself, as the entire response body: the same JWT you decoded back in Part 1 (`sub`, `email`, `aud`, `iss`, `exp`), just arriving from a real sign-in instead of a test token your instructor handed you. **Is it stored as a cookie?** Check `index.html` yourself before answering — search for where the response body is assigned. Where should the webapp store this, and for how long? (A plain `let token = null;` variable, set on a successful sign-in — never `localStorage`/`sessionStorage`/a cookie, gone the moment the page closes or reloads. Same answer as every prior session's shared token. The *content* changed from a shared secret to a real per-user credential; the storage reasoning from "Security of vs. in the Cloud" didn't.) **A practical consequence worth noticing, not just the security reasoning behind it:** there's no "remember me" and no silent token refresh anywhere in this app — reload the page, and you're logged out, every time. Is that a bug, or the direct, intended result of the storage choice you just explained?

**A question about this app client specifically:** `USER_PASSWORD_AUTH` has to be explicitly enabled on a Cognito App Client — it isn't on by default. Why might AWS make you opt into this specific flow, rather than it just being how sign-in always works? (This flow sends the raw password to Cognito over the network, trusting the surrounding HTTPS transport rather than Cognito's more involved password-free challenge-response flow (SRP). That's a reasonable choice for this app — a browser talking directly to a Lambda Function URL over HTTPS — but it's a real trust decision, not a default nobody had to think about.)

**The question that follows naturally from this:** your sign-in request really does send the actual password, in plaintext JSON, as the request body. Why is this still considered secure? Think it through yourself before reading on. (TLS encrypts the entire request — body included — before it ever leaves the browser; anyone intercepting the traffic sees only encrypted bytes, the same protection every ordinary password-based login on the web already relies on.

**Be careful not to overstate the next part — check it yourself in `LoginFunction.java` before trusting it.** Find `String password = jsonField(body, "password");` in `handleSignIn`. That's a real, unhashed, plaintext string, fully readable by this function's own code — `LoginFunction` genuinely does see the real password, it's not hidden from this app's own code at all. What IS true: `LoginFunction` never hashes it itself (that happens on Cognito's own backend), and never logs it, stores it, or forwards it anywhere except straight into `InitiateAuth`'s `authParameters`. **But ask yourself honestly: does anything in the code stop it from doing something else with that string first?** No — nothing structurally prevents it. The real guarantee is "this code, as written, doesn't," not "this code couldn't." **And say the honest version of the SRP trade-off too, not just 'it's fine':** `USER_PASSWORD_AUTH` really is a weaker guarantee than SRP, which proves knowledge of a password mathematically without ever transmitting it at all — this app traded that stronger guarantee for a much simpler client, and that's a real trade-off, not a free win.)

**A question about what's NOT in this file, which is just as worth noticing as what is.** Go back to `labs/check-token-is-valid-lambda/.../CheckTokenIsValid.java` from the "AWS Lambda" session and find its `System.getenv("TOKEN")` call. Now check your new `LoginFunction.java` — does it read anything from an environment variable? (No — and this isn't an oversight to fix, it's a direct consequence of what changed. `CheckTokenIsValid` needed an environment variable specifically because it held one rotatable secret that had to be changeable without a redeploy. `LoginFunction`'s `USER_POOL_ID` and `APP_CLIENT_ID` are hardcoded constants instead, because they aren't secrets at all — they're public identifiers, the same category of thing as this app's S3 bucket name. There is no secret anywhere in this file for an environment variable to protect; the app client was even created deliberately with no client secret at all — which is about the *application's own* credential, not about whether your password still gets sent on sign-in; see Part 1 for that distinction.)

### Build it

```bash
cd labs/s3-serverless-lambdas-cognito/LoginFunction && mvn clean package
```

Deploy as a new function, fill in `LOGIN_URL` in `labs/s3-serverless-webapp-cognito/index.html`.

✅ **Checkpoint — the full flow, through the actual webapp UI:** sign up with a brand-new username/email/password, retrieve the verification code (check the email you used, or ask your instructor how test accounts' codes are retrieved in this course's setup), confirm, then sign in. Confirm the app actually loads past the login screen — paste the stored token into jwt.io and confirm it's your own real `sub`/`email`, not a shared value every student sees.

---

## Part 3 — Find and close a second gap: what your own error messages reveal

### The gap, in code you just wrote

Look back at the `handleSignUp` you just built in Part 2. Find the branch that catches `UsernameExistsException`. **Before reading further, answer this:** if an attacker (nobody logged in, no password) wants to find out whether a specific username — say, `alice2026` — has an account on this app, what can they do with your current code?

They can send one sign-up attempt using that exact username and read your response. If it's different from a genuine new sign-up's response (a `409` and "that username is already taken," versus a `200` and "account created"), **you've just told an unauthenticated stranger exactly which usernames are real** — one guess at a time, no rate limit, no login required. This has a name: **username (or account) enumeration**.

**Question to consider before fixing it:** this is neither an authentication bug (Cognito still correctly knows who's real) nor an authorization bug (nobody's files are at risk — nobody's even logged in yet). What category of bug is this, if it's neither of Part 0's two terms? (A third one: **information disclosure** — the system is doing its actual job correctly, but a side channel (here, the response body) leaks something it never needed to reveal to answer the request it was actually asked.)

### The fix, and its real cost

Make the success response and the already-exists response **identical** — same status code, same body, in both the `try` block and the `UsernameExistsException` catch.

**Question to consider, honestly, before assuming this is a free fix:** what does a genuine new user lose by this change? (They can no longer tell, from the response alone, whether their sign-up actually created a brand-new account or collided with an existing username. That's a real cost to legitimate users' clarity, not a flaw in the fix — it's the actual, standard trade-off every real identity provider (including Cognito's own hosted sign-up UI) makes for the same reason. Closing an enumeration oracle always costs the legitimate user some information; there's no version of this fix that doesn't.)

### Now check the other two actions — don't assume the fix generalized

**This is the part most worth taking seriously, because it's the realistic failure mode, not a hypothetical one.** Fixing `handleSignUp` does nothing at all for `handleConfirm` or `handleSignIn` — they're separate methods, separate response paths, and nothing connects them.

**Check `handleConfirm` yourself:** does its catch-all branch (`catch (CognitoIdentityProviderException e)`) forward Cognito's own raw error message? If so, does that message differ for a nonexistent username (`UserNotFoundException`) versus a wrong code for a real one (`CodeMismatchException`)? If it does, you have the exact same gap, reached through a different action.

**Check `handleSignIn` yourself, and pay close attention here — this one is the sharpest version of the lesson.** If your version has a dedicated branch catching `UserNotConfirmedException`, returning something like "confirm your account first" — **that message, however helpful it feels, is itself an enumeration leak.** It tells an attacker "this username exists and signed up, but never confirmed" — a third, distinguishable answer, alongside whatever "wrong password" and "doesn't exist" already tell them. **Question to consider:** is a more specific, more helpful error message always a usability improvement with no downside? (No — this is the concrete counterexample. A message that is genuinely more useful to a real, honest user can simultaneously be more useful to an attacker, for the exact same reason: it's more specific. "More helpful" and "reveals more" are often the same change.)

Fix both the same way: one generic response per action, covering every failure case that action can produce, with no exception-type-specific wording that differs based on whether the account exists.

### Build and verify

```bash
cd labs/s3-serverless-lambdas-cognito/LoginFunction && mvn clean package
```

Redeploy.

✅ **Checkpoint:** attempt sign-up twice with the same username — the two responses should be byte-for-byte identical. Attempt sign-in with a nonexistent username, a real-but-unconfirmed username, and a real-but-wrong-password username — all three responses should also be identical to each other.

---

## Part 4 — Find and close the ownership gap

### The gap, found the same way you're about to find it

`S3ListFunction` already filters the file list to only the caller's own files (read its code — the filter is a straightforward `owner` comparison after a `GetItem` lookup per object). **Before reading `S3DeleteFunction`'s current code, answer this:** if the list correctly hides other users' files, are those files actually protected from being deleted or downloaded by someone who isn't their owner?

Now open your own `S3DeleteFunction.java`, from the starter zip, as it exists **right now, before you fix it**. It checks `AuthCheck.verifiedUsername(...)` — "is this a real, valid, logged-in user" — and nothing about whose file this actually is. **In Part 0's terms: this is authentication only, with no authorization at all** — it correctly answers "who is this," then never asks "is this specific action allowed for this specific person."

**Try this, concretely, with a partner or a second test account:** sign in as User A, upload a file, note its exact key. Sign in as User B (different tab, or sign out and back in). Confirm the file does NOT show up in User B's list. Then, still as User B, send a direct request:
```bash
curl -X DELETE "<YOUR_DELETE_URL>?key=<User A's exact file key>" -H "Authorization: Bearer <User B's token>"
```
**If this succeeds, you've just proven the gap is real, not hypothetical** — a filtered list told you nothing about whether the underlying action was actually protected.

### The fix

Add an ownership check to `S3DeleteFunction`, `S3DownloadFunction`, and `S3UpdateNoteFunction` — a `GetItem` read of the file's `FileNotes` row, comparing its `owner` attribute against `AuthCheck.verifiedUsername(...)`'s result, returning `403` if they don't match, **before** doing anything else (deleting, reading, or writing).

### Questions to work through

**Think about ordering again, the same instinct this course has asked for since input-validation basics:** should the ownership check happen before or after the actual delete/download/write? Why does it matter here specifically, more than it might elsewhere? (Before — checking after the delete has already happened doesn't prevent anything, it just tells you too late that it shouldn't have happened. An access-control check that runs after the controlled action isn't actually controlling anything.)

**A sharper question, specific to `S3UpdateNoteFunction`:** `PutItem` replaces an item's ENTIRE set of attributes — it doesn't merge new fields into the old ones. If your rewritten `saveNote` writes `fileKey`, `note`, and `noteVi`, but forgets to also write `owner`, what happens to that file's ownership record — and when would you actually notice? (It would be silently deleted — the next `PutItem` call simply wouldn't include it, so DynamoDB wouldn't keep it either. The edit itself would appear to succeed with no visible problem. You'd only notice the next time anyone tried to delete, download, or edit that file again and found it belonged to nobody. This is worth sitting with: a bug in access-control code can have zero symptoms at the exact moment it's introduced.)

### Build and verify

```bash
cd labs/s3-serverless-lambdas-cognito/S3DeleteFunction && mvn clean package
cd ../S3DownloadFunction && mvn clean package
cd ../S3UpdateNoteFunction && mvn clean package
```

Redeploy all three.

✅ **Checkpoint — repeat the exact `curl` attack from above.** It should now return `403`, with a body saying you don't own that file — not `200`, and not a generic `500`. Try it against `S3DownloadFunction` and `S3UpdateNoteFunction` too, not just delete.

---

## Wrapping up

You've given this app its first real notion of a user, and in the process found and fixed TWO real security bugs — neither of which could have existed in any earlier version of this app, because neither is possible without real, distinguishable users. Be ready to discuss, using your own rewritten code as evidence:

- **What does `AuthCheck.verifiedUsername(...)` actually trust, and what does it check before trusting it?** Be specific: signature (against which key?), issuer, audience, expiry — not just "it checks if the token is valid."
- **Why does local JWT verification need zero AWS IAM permissions, while the old `CheckTokenIsValid`-calling design needed `lambda:InvokeFunction`?** What does this say about the actual cost, in access granted, of each design?
- **Where did you find the ownership gap — by reading the code, or by actually trying the attack?** If you only read the code, would you have caught it? (Probably not — "checks `isAuthorized`" reads as correct at a glance; the gap only becomes obvious when you ask "but whose file is this?")
- **The enumeration fix in `handleSignIn` meant giving up a more specific, more helpful error message for unconfirmed accounts. Was that the right trade to make?** Argue both sides before settling — there's a real cost to legitimate users here, not just a free win.
- **Using Part 0's vocabulary precisely: which parts of this entire lab were authentication, which part was authorization, and which part was neither?** Point to specific code for each, not just the general idea. (Authentication: everything in Cognito itself, plus `AuthCheck.verifiedUsername(...)`. Authorization: only the `owner`-comparison checks you added in Part 4 — nothing Cognito does, and nothing AWS provides for you anywhere in this app. Neither: Part 3's fix — `LoginFunction` already knew exactly who was real or not; the bug was in what it said out loud about that, not in getting the identity question wrong.)
- **Is "add Cognito" the same kind of decision as adding DynamoDB or Bedrock was — a new capability this app didn't have — or something different?** What's actually new about today, compared to every other new-service session this course has built?
- **This app used exactly one slice of what Cognito can do — sign-up, email verification, sign-in.** Pick one feature from Part 0 that this app didn't build (MFA, password reset, social sign-in) and explain concretely what would change in `LoginFunction` to add it, versus what Cognito would already handle for you without any code change at all.
