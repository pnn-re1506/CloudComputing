# Week 11 Report: Language toggle and download

## 1. Goal

The assignment asks for the existing file page, plus one button that switches the whole page between English and Vietnamese. Fixed text changes language. Each file's displayed note changes language too. The note typed at upload time is always English.

Download was already built in week 7 and dropped from the week 9 page when the note column was added. This week puts that button back. Delete and edit-note are week 12, so they are not in this page.

Translation uses OpenRouter. AWS Translate is not used. The call happens once, during upload. The toggle does not call it again.

## 2. What was done

Week 9 and week 10 stay as they were. The running copy is under `week11/`.

```
Browser (week11/index.html)
   |-- Login            -> LoginFunction                         (unchanged)
   |-- Bucket name      -> S3GetBucketNameFunction               (unchanged)
   |-- List             -> S3ListFunction                        -> S3 + DynamoDB
   |                         returns noteEN and noteVI
   |-- Upload (+ note)  -> S3UploadFunction
   |                         |-- OpenRouter, once, before PutObject
   |                         |-- S3 PutObject
   |                         '-- StartExecution + poll DescribeExecution
   |                                |
   |                                v
   |                          FileNotesOrchestration
   |                             |-- putItem noteEN + noteVI
   |                             '-- on failure: deleteObject, then Fail
   '-- Download         -> S3DownloadFunction                    (unchanged)
```

### 2.1 Page

`week11/index.html` keeps the five Function URLs from week 9. The token still lives only in page memory.

Fixed strings are an i18n table in the page, with keys for English and Vietnamese (`data-i18n`, `data-i18n-placeholder`). `applyI18n()` runs on load and on each click of the language button. The button sits on the title row. In English it reads **Tiếng Việt**. In Vietnamese it reads **English**.

The note column is not an i18n key. The page keeps the list response in memory and, when the language changes, redraws the table. English shows `noteEN`. Vietnamese shows `noteVI`. That redraw does not call list again and does not call OpenRouter.

The note field tells the user, in both languages, to type the note in English. The file picker is a labeled button so its text can be translated. The browser's own "Choose File" label cannot.

Download is the week 7 flow: `fetch` the existing download URL with `?key=` and the bearer token, then hand the blob to the browser.

### 2.2 Upload

`week11/S3UploadFunction` is the week 10 function with one step added before `PutObject`.

- `noteEN` is the text from `X-Note`.
- An empty note skips the network call and stores `noteVI` as `""`.
- Any other note is sent once to `https://openrouter.ai/api/v1/chat/completions`.
- The key is the Lambda environment variable `OPENROUTER_API_KEY`. `OPENROUTER_MODEL` is optional and defaults to `openai/gpt-4o-mini`.
- If the key is missing, or OpenRouter returns an error or an empty translation, the handler returns 500 and does not upload the file.
- The state-machine input is `{fileKey, noteEN, noteVI, bucketName}`.

The success body still prints the English note. Auth, CORS, the S3 upload, and the poll of `DescribeExecution` are the week 10 behavior. The Lambda timeout needs to be 45 seconds so the translation call and the poll both fit.

### 2.3 State machine

`week11/FileNotesOrchestration.asl.json` writes two attributes:

- `noteEN` from `$.noteEN`
- `noteVI` from `$.noteVI`

The attribute name `note` is no longer written. Retry, the compensating `deleteObject`, and the two fail states are unchanged. Step Functions does not call OpenRouter, so a DynamoDB retry does not translate the note again.

The table does not need a schema change. `fileKey` is the only declared key. `noteEN` and `noteVI` appear on an item because `PutItem` writes them. Items uploaded in week 9 and week 10 keep their old `note` attribute until that file is uploaded again.

### 2.4 List

`week11/S3ListFunction` returns `noteEN` and `noteVI` instead of `note`.

- If the item has `noteEN`, that value is used. If it does not, the old `note` attribute is returned as `noteEN`.
- If the item has no `noteVI`, the field is `""`.

An old file therefore still shows its English note. Its Vietnamese cell stays empty until the file is uploaded again.

## 3. What changed compared with week 10

| | Week 10 | Week 11 |
|---|---|---|
| Page language | English only | One button switches English and Vietnamese |
| Download button | Absent on the week 9 page | Present again, same download Lambda |
| Stored note | One attribute, `note` | `noteEN` and `noteVI` on new items |
| When translation runs | Never | Once, inside the upload Lambda, before `PutObject` |
| Language switch | None | Redraws the table from the list already in memory |
| Upload Lambda timeout | 30 seconds | 45 seconds |
| Delete / edit note | Not built | Still not built |

## 4. How the checks work

Same token as the week 9 page. After the new list function and `week11/index.html` are both deployed:

1. Log in. The button reads **Tiếng Việt**. Switch back and forth. Titles, buttons, placeholders, and column headers change. Files uploaded before this week still show their English note, and show a blank note in Vietnamese.
2. Upload a small file with the English note `works fine`. Expect 200. The list shows `works fine`. Switch to Vietnamese and the same row shows the OpenRouter translation. Switch back to English and the original sentence returns. Those two clicks do not call OpenRouter.
3. **Download** on that row saves the file.
4. In DynamoDB, the new item has `fileKey`, `noteEN`, and `noteVI`. The Step Functions graph is `SaveNoteToDynamoDB` then `SaveSucceeded`.

If `OPENROUTER_API_KEY` is missing, upload returns 500 with `OPENROUTER_API_KEY is not set.` The file is not in the bucket.

## 5. Deploy

Region `ap-southeast-1`. Update the existing functions. Do not create new Function URLs.

1. On `Cloud26S3UploadFunction`, set `OPENROUTER_API_KEY` and raise the timeout to 45 seconds. Handler stays `edu.cloudcomputing26.lambda.S3UploadFunction::handleRequest`.
2. Replace the `FileNotesOrchestration` definition with `week11/FileNotesOrchestration.asl.json`.
3. Immediately upload `week11/S3UploadFunction/target/s3-upload-function.jar`. The `original-` jar is the wrong file. A gap between steps 2 and 3 makes `PutItem` fail, and the state machine then deletes the object.
4. Upload `week11/S3ListFunction/target/s3-list-function.jar` to `Cloud26S3ListLambda`.
5. Zip `week11/index.html` alone, at the root of the zip, and deploy that zip to the existing Amplify app. Hard-refresh the page.

No new IAM permission is required. `PutItem` on `FileNotes` already allows the new attributes.

## 6. Related files

- `language-toggle-assignment.md`: the assignment text.
- `index.html`: i18n, language button, download.
- `S3UploadFunction/`: OpenRouter call, then the week 10 upload and poll.
- `FileNotesOrchestration.asl.json`: `putItem` of `noteEN` and `noteVI`.
- `S3ListFunction/`: returns both notes, with the old `note` attribute as a fallback.
- `week10/WEEK10_REPORT.md`: the orchestration this session starts from.
