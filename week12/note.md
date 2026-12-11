# Tóm tắt đoạn chat

Tuần 10 đã chuyển việc lưu note sang state machine `FileNotesOrchestration`: Lambda vẫn upload file lên S3, Step Functions ghi note vào DynamoDB, thử lại 3 lần, và xóa file nếu ghi note thất bại. Chỉ có Part 2. Commit `f197331` là phần làm thật; `fd2d794` chỉ thêm một dòng trống.

Tuần 11 làm nút đổi Anh/Việt và gắn lại nút Download. Delete và sửa note để tuần 12. Cách dịch note lúc bấm nút bị bỏ, vì bấm đi bấm lại sẽ gọi OpenRouter nhiều lần. Bản đã làm gọi OpenRouter một lần lúc upload, lưu `noteEN` và `noteVI`, rồi nút ngôn ngữ chỉ chọn field đã có. Chữ cố định trên trang dùng i18n. File cũ chỉ có attribute `note` vẫn hiện tiếng Anh; ô tiếng Việt của file đó trống cho tới khi upload lại. DynamoDB không cần thêm cột, vì `noteEN` và `noteVI` là attribute trên từng item.

Code nằm trong `week11/`: `index.html`, `S3UploadFunction`, `S3ListFunction`, `FileNotesOrchestration.asl.json`, và `WEEK11_REPORT.md`. Commit `f8f836f` đã được đẩy lên `main`. `index.zip` và hai `dependency-reduced-pom.xml` không nằm trong commit.

Deploy trên console, region Singapore, theo thứ tự: đặt `OPENROUTER_API_KEY` và timeout 45 giây trên `Cloud26S3UploadFunction`, cập nhật definition của state machine, upload jar upload ngay sau đó, rồi jar list và trang Amplify.

## Week 12

Adding delete (files) and edit (notes) capabilities
