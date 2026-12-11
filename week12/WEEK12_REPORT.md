# Week 12 Report: Delete files and edit notes with Step Functions

## 1. Goal

Week 11 completed the bilingual file list, download button, and upload-time English-to-Vietnamese note translation. Delete and edit-note were left for week 12.

This week adds both capabilities, each orchestrated by its own Standard Step Functions state machine:

- **Delete (file + note)**: delete the note in DynamoDB first, then delete the object in S3, with retries on every step. If deleting the S3 object still fails, restore the exact DynamoDB item that was removed.
- **Edit (note)**: overwrite the note on the existing `fileKey` rather than creating a second record, keep `noteEN` and `noteVI` consistent with each other, and revert the item to its pre-edit state if updating `noteVI` fails after `noteEN` has already been written.

Week 9, week 10, and week 11 remain untouched. Only new and modified files live under `week12/`.

## 2. What was done

```
Browser (week12/index.html)
   |-- Login            -> LoginFunction                         (unchanged)
   |-- Bucket name      -> S3GetBucketNameFunction               (unchanged)
   |-- List             -> S3ListFunction                        (unchanged)
   |-- Upload (+ note)  -> S3UploadFunction                      (unchanged)
   |                         '-- FileNotesOrchestration          (unchanged)
   |-- Download         -> S3DownloadFunction                    (unchanged)
   |-- Delete           -> S3DeleteFunction                      (new)
   |                         '-- StartExecution + poll DescribeExecution
   |                                |
   |                                v
   |                          FileDeleteOrchestration
   |                             |-- getItem (snapshot $.old)
   |                             |-- deleteItem (retry x3)
   |                             |-- s3:deleteObject (retry x3)
   |                             '-- on S3 failure: putItem $.old.Item, then Fail
   '-- Edit note        -> S3UpdateNoteFunction                  (new)
                             |-- OpenRouter, once, before StartExecution
                             '-- StartExecution + poll DescribeExecution
                                    |
                                    v
                              FileNoteEditOrchestration
                                 |-- getItem (snapshot $.old)
                                 |-- updateItem SET noteEN, REMOVE note (retry x3)
                                 |-- updateItem SET noteVI IF noteEN = :en (retry x3)
                                 '-- on VI failure: putItem $.old.Item (or deleteItem), then Fail
```

### 2.1 Page (`week12/index.html`)

`week12/index.html` keeps the five Function URLs from week 11 and adds two constants at the top of `<script>`:

- `DELETE_URL` (`Cloud26S3DeleteFunction`): `https://dana6wwfihs4kvlxoava7w3f3m0vjprj.lambda-url.ap-southeast-1.on.aws/`
- `UPDATE_NOTE_URL` (`Cloud26S3UpdateNoteFunction`): `https://h7tbgj2qkgqa3pioxz6ocygdte0xyjht.lambda-url.ap-southeast-1.on.aws/`

Each row now renders three action buttons: **Download**, **Edit**, and **Delete** (**Tải xuống**, **Sửa**, **Xóa** in Vietnamese).

- **Delete** asks for confirmation (`confirm()`) in the active page language, disables row actions while waiting, sends `DELETE <DELETE_URL>?key=<encodedKey>` with the bearer token, and reloads the list when the execution succeeds.
- **Edit** switches that row's Note cell into an inline text input pre-filled with the current English note (`noteEN`, falling back to legacy `note`), alongside **Save** and **Cancel** (**Lưu** / **Hủy**).
  - Typing updates `editingDraft` in memory so toggling the page language between English and Vietnamese redraws labels without losing unsaved text.
  - Pressing `Enter` saves; pressing `Escape` cancels.
  - Clicking **Save** locks the input and buttons (`Saving...` / `Đang lưu...`) while OpenRouter translates and Step Functions runs `FileNoteEditOrchestration`, sends `PUT <UPDATE_NOTE_URL>?key=<encodedKey>` with header `X-Note: <URL-encoded English note>`, and refreshes the table on 200. On error, the draft stays open so the user does not lose what they typed.

### 2.2 Delete (`S3DeleteFunction` and `FileDeleteOrchestration`)

`week12/S3DeleteFunction` handles CORS preflight, validates the bearer token via `CheckTokenIsValid`, reads `?key=`, starts `FileDeleteOrchestration` with `{fileKey, bucketName}`, and polls `DescribeExecution` every 500 ms (up to 50 polls). Timeout should be 30 seconds.

`week12/FileDeleteOrchestration.asl.json` runs the following sequence:

1. **`GetOldNote`** (`dynamodb:getItem`, `ConsistentRead: true`, `ResultPath: $.old`, retry 3x): snapshots the current `FileNotes` item before anything changes. If this fails, `DeleteNoteFailed` terminates before touching DynamoDB or S3.
2. **`DeleteNote`** (`dynamodb:deleteItem`, retry 3x): deletes the note first. If it fails after retries, `DeleteNoteFailed` terminates while both the note and the S3 object are still intact.
3. **`DeleteObject`** (`aws-sdk:s3:deleteObject`, retry 3x): deletes the object from `cloud26-phucnhan-bucket`. On success, transitions to `DeleteSucceeded`.
4. **Compensating restore on S3 failure**: `CheckOldNoteToRestore` checks whether `$.old.Item.fileKey` was present.
   - Present: **`RestoreNote`** (`dynamodb:putItem` with `Item.$: $.old.Item`, retry 3x) writes back the exact original attributes (whether `noteEN`/`noteVI` or a legacy week-9 `note`), ending in `DeleteObjectFailedNoteRestored` (or `DeleteObjectFailedRestoreAlsoFailed` if compensation itself fails).
   - Absent (a file uploaded before week 9 with no note item): ends directly in `DeleteObjectFailed`.

### 2.3 Edit (`S3UpdateNoteFunction` and `FileNoteEditOrchestration`)

`week12/S3UpdateNoteFunction` reads `?key=` and the URL-encoded English note from header `X-Note`.

- If `noteEN` is blank, `noteVI` is `""` without calling OpenRouter.
- Otherwise `translateToVietnamese(noteEN)` calls OpenRouter once (`OPENROUTER_API_KEY`, optional `OPENROUTER_MODEL` defaulting to `openai/gpt-4o-mini`).
- If translation fails or `OPENROUTER_API_KEY` is missing, the Lambda returns 500 immediately without starting the state machine, so DynamoDB is untouched and retries inside Step Functions never re-bill OpenRouter.
- Timeout should be 45 seconds to cover the OpenRouter request plus execution polling.

`week12/FileNoteEditOrchestration.asl.json` takes `{fileKey, noteEN, noteVI}`:

1. **`GetOldNote`** (`dynamodb:getItem`, `ConsistentRead: true`, `ResultPath: $.old`, retry 3x): snapshots the existing item (if any) before writing.
2. **`UpdateNoteEN`** (`dynamodb:updateItem`, `SET #noteEN = :en REMOVE #note`, retry 3x): overwrites `noteEN` in place on the partition key `fileKey` (creating the single item for that `fileKey` if the file previously had no note, and removing any legacy week-9 `note` attribute). Failure here goes to `EditFailedNothingChanged`.
3. **`UpdateNoteVI`** (`dynamodb:updateItem`, `SET #noteVI = :vi`, `ConditionExpression: #noteEN = :en`, retry 3x): writes `noteVI` only when `noteEN` on the item matches the English text that was translated. On success, transitions to `EditSucceeded`.
4. **Compensating revert on failure**: if `UpdateNoteVI` fails after retries, `noteEN` is already new while `noteVI` is stale or missing. `CheckOldNoteToRevert` checks `$.old.Item.fileKey`:
   - Present: **`RevertNote`** (`dynamodb:putItem` with `Item.$: $.old.Item`, retry 3x) restores the previous consistent item and fails with `EditFailedReverted`.
   - Absent: **`RevertByDelete`** (`dynamodb:deleteItem`, retry 3x) removes the partially created item and fails with `EditFailedReverted`.
   - If the revert task also fails after retries, the execution ends in `EditFailedRevertAlsoFailed`.

### 2.4 IAM policies (`week12/policies/`)

| Policy file | Attach to | Permissions |
|---|---|---|
| `cto-lambda-delete-execution-policy.json` | Execution role of `Cloud26S3DeleteFunction` | `lambda:InvokeFunction` on `CheckTokenIsValid`; `states:StartExecution` and `states:DescribeExecution` on `FileDeleteOrchestration` |
| `cto-lambda-updatenote-execution-policy.json` | Execution role of `Cloud26S3UpdateNoteFunction` | `lambda:InvokeFunction` on `CheckTokenIsValid`; `states:StartExecution` and `states:DescribeExecution` on `FileNoteEditOrchestration` |
| `cto-lambda-stepfunctions-execution-policy.json` | Optional combined policy if one Lambda role is shared | `states:StartExecution` and `states:DescribeExecution` on `FileNotesOrchestration`, `FileDeleteOrchestration`, `FileNoteEditOrchestration` |
| `stepfunctions-filedelete-orchestration-execution-policy.json` | New role `FileDeleteOrchestrationRole` (trust `states.amazonaws.com`) | `dynamodb:GetItem`, `DeleteItem`, `PutItem` on `FileNotes`; `s3:DeleteObject` on `cloud26-phucnhan-bucket/*` |
| `stepfunctions-filenoteedit-orchestration-execution-policy.json` | New role `FileNoteEditOrchestrationRole` (trust `states.amazonaws.com`) | `dynamodb:GetItem`, `UpdateItem`, `PutItem`, `DeleteItem` on `FileNotes` |

Both new Lambdas also need permission to invoke `CheckTokenIsValid` and write CloudWatch Logs (already included if they reuse the existing Lambda execution role from weeks 9–11).

## 3. What changed compared with week 11

| | Week 11 | Week 12 |
|---|---|---|
| Row actions | Download | Download, inline Edit (Save/Cancel), Delete (with confirmation) |
| Deleting files | Not built | `S3DeleteFunction` + `FileDeleteOrchestration` (note first, then S3 object, restore note if S3 fails) |
| Editing notes | Re-upload whole file | `S3UpdateNoteFunction` (translates once) + `FileNoteEditOrchestration` (overwrites `noteEN` then `noteVI`, reverts on failure) |
| Legacy week-9 `note` attribute | Read as fallback by `S3ListFunction` | Automatically cleaned up (`REMOVE #note`) when edited, and preserved if an edit reverts or a delete restores |
| Upload / List / Download / Login | Updated in week 11 (`Upload`, `List`, `index.html`) | Unchanged on AWS |

## 4. How the checks work

1. **Delete succeeds**: click **Delete** on a file with a note and confirm. Expect 200. The row disappears from the list, the S3 object is gone, and the `FileNotes` item is gone. Execution graph: `GetOldNote -> DeleteNote -> DeleteObject -> DeleteSucceeded`.
2. **Delete rollback**: temporarily remove `s3:DeleteObject` from `FileDeleteOrchestrationRole` (or change `Bucket.$` in `DeleteObject` to a non-permitted bucket). Click **Delete** again. After 3 retries (~1s + 2s + 4s), `DeleteObject` catches into `CheckOldNoteToRestore -> RestoreNote -> DeleteObjectFailedNoteRestored`. The browser alerts 500 with `DeleteObjectFailedNoteRestored`, and both the file and its note remain intact. Restore the permission afterward.
3. **Edit succeeds**: click **Edit** on a row, enter a new English note, and click **Save**. Expect 200. DynamoDB still has one item for that `fileKey` with updated `noteEN` and `noteVI`. Toggling **Tiếng Việt / English** displays both updated versions without extra API calls. Execution graph: `GetOldNote -> UpdateNoteEN -> UpdateNoteVI -> EditSucceeded`.
4. **Edit translation fails**: set an invalid `OPENROUTER_API_KEY` on `Cloud26S3UpdateNoteFunction` and click **Save**. Expect 500 `Translating the note failed...`, no new execution in `FileNoteEditOrchestration`, and the old note unchanged.
5. **Edit revert**: temporarily set `TableName` in `UpdateNoteVI` to `FileNotes-broken` (or attach an inline `Deny` on `dynamodb:UpdateItem` when `dynamodb:Attributes` contains `noteVI`). Edit an existing note. `UpdateNoteEN` succeeds, `UpdateNoteVI` fails after 3 retries, and `CheckOldNoteToRevert -> RevertNote -> EditFailedReverted` puts back the previous `noteEN` and `noteVI`. Restore `TableName` to `FileNotes`.
6. **Edit a file that had no note item**: edit a pre-week-9 file (or clear an item manually in DynamoDB first). Normal run creates the single item for that `fileKey`. Repeating check 5 on that file takes `CheckOldNoteToRevert -> RevertByDelete -> EditFailedReverted`, leaving no item in `FileNotes`, matching its pre-edit state.
7. **Edit a legacy week-9 file** (item only has `note`): after a successful edit, the item has `noteEN` and `noteVI`, and `note` is removed.

## 5. Deploy

Region `ap-southeast-1`, account `353842237220`. Keep existing functions and Function URLs unchanged.

1. Create IAM roles `FileDeleteOrchestrationRole` and `FileNoteEditOrchestrationRole` (trusted entity: Step Functions / `states.amazonaws.com`) using the two state-machine policies in `week12/policies/`.
2. Create two **Standard** Step Functions state machines in `ap-southeast-1`:
   - `FileDeleteOrchestration` from `week12/FileDeleteOrchestration.asl.json` with `FileDeleteOrchestrationRole`
   - `FileNoteEditOrchestration` from `week12/FileNoteEditOrchestration.asl.json` with `FileNoteEditOrchestrationRole`
3. Update the Lambda execution role's Step Functions policy with `week12/policies/cto-lambda-stepfunctions-execution-policy.json`.
4. Create `Cloud26S3DeleteFunction` (Java 21, same Lambda execution role):
   - Handler: `edu.cloudcomputing26.lambda.S3DeleteFunction::handleRequest`
   - Timeout: `30` seconds
   - Upload shaded JAR: `week12/S3DeleteFunction/target/s3-delete-function.jar` (do **not** upload `original-s3-delete-function.jar`)
   - Enable Function URL with Auth type `NONE` (CORS is handled in code).
5. Create `Cloud26S3UpdateNoteFunction` (Java 21, same Lambda execution role):
   - Handler: `edu.cloudcomputing26.lambda.S3UpdateNoteFunction::handleRequest`
   - Timeout: `45` seconds
   - Environment variable: `OPENROUTER_API_KEY` (and optional `OPENROUTER_MODEL`)
   - Upload shaded JAR: `week12/S3UpdateNoteFunction/target/s3-update-note-function.jar` (do **not** upload `original-s3-update-note-function.jar`)
   - Enable Function URL with Auth type `NONE`.
6. Paste the two new Function URLs into `DELETE_URL` and `UPDATE_NOTE_URL` in `week12/index.html`.
7. Zip `week12/index.html` alone at the root of `index.zip`, deploy to Amplify, and hard-refresh the browser.

## 6. Related files

- `note.md`: summary of weeks 10–11 and week 12 requirements.
- `FileDeleteOrchestration.asl.json`: delete note first, then S3 object, restore note on failure.
- `FileNoteEditOrchestration.asl.json`: overwrite `noteEN` then `noteVI` with consistency condition and revert on failure.
- `S3DeleteFunction/`: delete Lambda (`StartExecution` + `DescribeExecution` poll).
- `S3UpdateNoteFunction/`: edit-note Lambda (OpenRouter translation + `StartExecution` + poll).
- `policies/`: IAM policies for the Lambda role and the two new state machine roles.
- `index.html`: bilingual page with Download, inline Edit, and Delete.
