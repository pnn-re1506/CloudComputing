# Adding Users with Accounts — starter source

Source code for all seven Lambda functions behind this app's webapp, as of the start of
the "Adding Users with Accounts" session. This is a **fresh copy**, not an edit of last
session's "Lambda as Orchestrator" code — every function here already has real Cognito
authentication wired in (`AuthCheck.verifiedUsername(...)`, replacing the old shared-token
`AuthCheck.isAuthorized(...)`), and `S3ListFunction` already filters the file list down to
only the caller's own files.

**What this starter deliberately does NOT have yet: a real ownership check on
`S3DeleteFunction`, `S3DownloadFunction`, or `S3UpdateNoteFunction`.** Each of these three
functions checks `AuthCheck.verifiedUsername(...)` — "is this a real, logged-in user" — and
nothing else. None of them compare the file's own `owner` attribute (written by
`S3UploadFunction` at upload time) against the caller's own verified username. This is the
**intentional gap for this session's own exercise** (see the lab handout, Part 4) — not a
bug to report, a bug to find and fix yourself. `S3ListFunction` hiding other users' files
from the *list* does nothing to protect those same files from a *direct* request to delete,
download, or edit them by key — proving that gap yourself, then closing it, is the point of
this session.

Every function here includes the `isWarmupPing` EventBridge warm-up guard, and
`AuthCheck.warmUp()` is already wired into each one's own warm-up branch — this part is not
the exercise, it's carried forward working from last session.

## Before building

Each function's `.java` file has values marked `EDIT ME` or wrapped in `<angle brackets>` —
fill these in before `mvn clean package`:

- `<YOUR-ACCOUNT-ID>` (`S3UpdateNoteFunction` and `S3UploadFunction` only) — your AWS
  account ID, inside the Bedrock inference-profile ARN. Use the same ARN you've already
  confirmed working in earlier sessions.
- `<your-bucket-name>` (every function except `LoginFunction` and `S3UpdateNoteFunction`,
  neither of which ever touches S3) — the S3 bucket this app has used since the "S3" session.
  Must be the same value in every function that has it.
- `TABLE_NAME` (every function except `S3GetBucketNameFunction` and `LoginFunction`, which
  never touch DynamoDB) — already set to `"FileNotes"`, matching the table name from
  "Database Layer with DynamoDB." Change only if your own table is named differently.
- `USER_POOL_ID` / `APP_CLIENT_ID` in `LoginFunction.java` — ask your instructor for this
  course's shared Cognito User Pool ID and App Client ID. Don't create your own pool.

## Building and deploying

```bash
cd LoginFunction && mvn clean package
cd ../S3DeleteFunction && mvn clean package
cd ../S3DownloadFunction && mvn clean package
cd ../S3GetBucketNameFunction && mvn clean package
cd ../S3ListFunction && mvn clean package
cd ../S3UpdateNoteFunction && mvn clean package
cd ../S3UploadFunction && mvn clean package
```

Deploy each over your existing functions from "Lambda as Orchestrator," with the IAM
policies named in the lab handout's "Before you start" section (`LoginFunction` needs a new
Cognito-auth execution policy; `S3DownloadFunction` needs DynamoDB read access it never
needed before today).

See the lab handout for the full walkthrough, the questions to work through before writing
any code, and the checkpoints — including the live `curl` attack in Part 4 that proves the
ownership gap is real before you fix it.
