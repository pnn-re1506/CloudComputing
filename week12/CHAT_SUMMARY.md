# Tóm tắt đoạn chat Week 12

## 1. Bối cảnh từ Week 9 – 11
- Project S3 Serverless WebApp chạy trên region Singapore (`ap-southeast-1`), account `353842237220`, bucket `cloud26-phucnhan-bucket`, bảng DynamoDB `FileNotes` (partition key `fileKey`).
- **Week 10**: chuyển việc lưu note khi upload sang Standard Step Functions `FileNotesOrchestration` (retry 3 lần, nếu lỗi thì xóa bù object trên S3).
- **Week 11**: thêm nút đổi ngôn ngữ Anh/Việt (`i18n` + lưu song song `noteEN`, `noteVI` bằng cách gọi OpenRouter 1 lần lúc upload trong `S3UploadFunction`) và gắn lại nút **Download**.
- **Nguyên tắc tổ chức repo**: qua mỗi tuần chỉ tạo/sửa các thành phần thay đổi trong thư mục tuần mới (`week12/`), giữ nguyên các hàm không đổi (`Login`, `GetBucketName`, `List`, `Upload`, `Download` và `FileNotesOrchestration`).

## 2. Yêu cầu và các quyết định thiết kế đã chốt ở Week 12
Yêu cầu của giảng viên: thêm **Delete (file)** và **Edit (note)**, cả hai đều điều phối bằng **AWS Step Functions**.

Trong quá trình lên plan và trao đổi, các điểm sau đã được thống nhất:
1. **Delete (xóa note trước, xóa object sau, có retry, lỗi thì hoàn tác)**:
   - State machine `FileDeleteOrchestration` đọc và chụp lại item hiện có (`GetOldNote` → `$.old`), xóa item trong `FileNotes` (`DeleteNote`, retry 3 lần), rồi mới xóa file trên S3 (`DeleteObject`, retry 3 lần).
   - Nếu `DeleteObject` thất bại sau khi retry: kiểm tra `$.old.Item.fileKey`; nếu trước đó có note thì gọi `RestoreNote` (`dynamodb:putItem` lại nguyên vẹn `$.old.Item`, kể cả file cũ từ week 9 chỉ có attribute `note`).
2. **Edit (ghi đè lên item cũ, không tạo bản ghi trùng, `noteEN` và `noteVI` phải khớp nhau, lỗi thì revert)**:
   - **Chỗ dịch**: `S3UpdateNoteFunction` dịch tiếng Anh sang tiếng Việt qua OpenRouter **trước** khi gọi `StartExecution` (giống luồng Upload ở week 11, không cần tạo thêm Lambda dịch riêng). Nếu dịch lỗi thì trả HTTP 500 ngay, chưa đụng tới DynamoDB và khi Step Functions retry cũng không gọi lại OpenRouter.
   - **Ngôn ngữ khi sửa**: chỉ nhập tiếng Anh (điền sẵn `noteEN` hiện tại hoặc `note` cũ).
   - **File chưa có note (upload trước week 9)**: vẫn cho phép sửa note (không chặn bằng `attribute_exists(fileKey)`). Vì `fileKey` là partition key, `UpdateItem` luôn ghi trên đúng 1 item duy nhất của file đó. Khi cần revert: nếu trước đó có item cũ thì `PutItem` lại `$.old.Item`; nếu trước đó chưa có item thì `DeleteItem` để đưa bảng về đúng trạng thái ban đầu.
   - **Đảm bảo `noteEN` và `noteVI` khớp nhau**: `FileNoteEditOrchestration` tách thành 2 bước `UpdateNoteEN` (`SET #noteEN = :en REMOVE #note`) rồi `UpdateNoteVI` (`SET #noteVI = :vi` kèm `ConditionExpression: #noteEN = :en`). Nếu `UpdateNoteVI` thất bại sau 3 lần retry, state machine chạy nhánh revert về trạng thái cũ.
3. **Bỏ kiểm tra `HeadObject`**: giả định danh sách trên trang luôn mới (file thao tác luôn tồn tại trên S3), nên cả `S3DeleteFunction` và `S3UpdateNoteFunction` đều bắt đầu state machine ngay mà không gọi `HeadObject`, giúp Lambda gọn hơn và không cần quyền đọc S3.
4. **Giao diện Edit trên trang web**: chọn **sửa inline ngay trên dòng** thay vì `prompt()`. Khi bấm **Edit**, ô Note biến thành `<input>` kèm nút **Save** / **Cancel** (hỗ trợ phím `Enter` / `Escape`, khóa nút khi đang chờ, và giữ nguyên chữ đang gõ dở nếu người dùng bấm chuyển ngôn ngữ Anh/Việt). Nút **Delete** có hộp thoại `confirm()` theo ngôn ngữ hiện tại.

## 3. Các file đã tạo trong `week12/`
- `FileDeleteOrchestration.asl.json`: định nghĩa state machine xóa file + hoàn tác note.
- `FileNoteEditOrchestration.asl.json`: định nghĩa state machine ghi đè `noteEN`/`noteVI` + revert khi lỗi.
- `S3DeleteFunction/`: Lambda nhận `DELETE ?key=`, kiểm tra token qua `CheckTokenIsValid`, chạy và poll `FileDeleteOrchestration` (timeout 30s). Đã build shaded JAR tại `target/s3-delete-function.jar`.
- `S3UpdateNoteFunction/`: Lambda nhận `PUT ?key=` + header `X-Note`, dịch qua OpenRouter (`OPENROUTER_API_KEY`), chạy và poll `FileNoteEditOrchestration` (timeout 45s). Đã build shaded JAR tại `target/s3-update-note-function.jar`.
- `policies/`:
  - `stepfunctions-filedelete-orchestration-execution-policy.json` (cho role `FileDeleteOrchestrationRole`)
  - `stepfunctions-filenoteedit-orchestration-execution-policy.json` (cho role `FileNoteEditOrchestrationRole`)
  - `cto-lambda-delete-execution-policy.json` (cho role của `Cloud26S3DeleteFunction`)
  - `cto-lambda-updatenote-execution-policy.json` (cho role của `Cloud26S3UpdateNoteFunction`)
  - `cto-lambda-stepfunctions-execution-policy.json` (bản gộp nếu dùng chung role Lambda)
- `index.html` và `index.zip`: giao diện song ngữ đã điền đủ 7 Function URLs, đóng gói sẵn `index.zip` để up lên Amplify.
- `WEEK12_REPORT.md`: báo cáo kỹ thuật, bảng so sánh với week 11, kịch bản test thành công + rollback/revert, hướng dẫn deploy.
- `AWS_CONCEPTS.md`: tài liệu giải thích Role, Policy, Handler và Function URL gắn với ví dụ thực tế trong project.

## 4. Danh sách Function URL đang dùng (region `ap-southeast-1`)
- `LOGIN_URL`: `https://orov5ynge2sjracmu6chdf3hoe0ohjls.lambda-url.ap-southeast-1.on.aws/`
- `BUCKET_NAME_URL`: `https://dnuygk7cax2owbjsfeti4wbabe0oxtoo.lambda-url.ap-southeast-1.on.aws/`
- `LIST_URL`: `https://ewxuwlkar6dqdisrydzopfcuia0ugdru.lambda-url.ap-southeast-1.on.aws/`
- `UPLOAD_URL`: `https://bdps5pr2klxsv4gorlnzfovtiq0xfhtt.lambda-url.ap-southeast-1.on.aws/`
- `DOWNLOAD_URL`: `https://fuakb3n7mctfrrrhfbwqdxqqwu0ijhvv.lambda-url.ap-southeast-1.on.aws/`
- `DELETE_URL` *(mới ở Week 12)*: `https://dana6wwfihs4kvlxoava7w3f3m0vjprj.lambda-url.ap-southeast-1.on.aws/`
- `UPDATE_NOTE_URL` *(mới ở Week 12)*: `https://h7tbgj2qkgqa3pioxz6ocygdte0xyjht.lambda-url.ap-southeast-1.on.aws/`
