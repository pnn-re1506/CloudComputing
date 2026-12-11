# Giải thích dễ hiểu: IAM Role, IAM Policy, Lambda Handler và Function URL

Tài liệu này giải thích 4 khái niệm bạn thao tác nhiều nhất khi deploy ứng dụng Serverless trên AWS, kèm ví dụ lấy trực tiếp từ project Week 12 của bạn.

---

## 1. Bức tranh tổng thể (Ví dụ đời thực)

Hãy tưởng tượng hệ thống AWS của bạn là một tòa nhà văn phòng có nhiều phòng bảo mật (phòng kho **S3**, phòng sổ sách **DynamoDB**, phòng điều phối **Step Functions**):

| Khái niệm AWS | Hình ảnh tương đương | Câu hỏi nó trả lời |
|---|---|---|
| **Function URL** | **Số điện thoại / Cửa lễ tân riêng** của một nhân viên Lambda | *"Trình duyệt bên ngoài gọi vào Lambda bằng địa chỉ nào?"* |
| **Handler** | **Tên bộ phận & người trực** nhận cuộc gọi bên trong file `.jar` | *"Khi có request tới, AWS phải chạy hàm Java nào đầu tiên?"* |
| **IAM Role** | **Chiếc thẻ nhân viên** đeo trên cổ Lambda hoặc State Machine | *"Dịch vụ đang chạy này đóng vai danh tính (identity) nào?"* |
| **IAM Policy** | **Danh sách quyền hạn** được nạp vào chiếc thẻ nhân viên đó | *"Chiếc thẻ này được mở cửa phòng nào, được đọc hay được xóa?"* |

---

## 2. Chi tiết từng khái niệm

### 2.1 IAM Policy (Bản quy định quyền hạn)

**Policy là gì?**
Policy chỉ là một **tờ giấy JSON** liệt kê các luật cho phép (`Allow`) hoặc cấm (`Deny`). Bản thân một Policy đứng một mình **không có tác dụng gì** cho đến khi bạn gắn (attach) nó vào một User hoặc một Role.

Mỗi luật (`Statement`) trong Policy gồm 3 phần cốt lõi:
- **`Effect`**: `Allow` (cho phép) hoặc `Deny` (từ chối).
- **`Action`**: Hành động cụ thể trên dịch vụ nào (ví dụ `s3:DeleteObject`, `dynamodb:PutItem`, `states:StartExecution`).
- **`Resource`**: Chỉ áp dụng trên tài nguyên ARN nào (nguyên tắc **Least Privilege** — chỉ cấp đúng bảng `FileNotes` hoặc đúng bucket `cloud26-phucnhan-bucket`, không dùng `"*"` tràn lan).

**Ví dụ trong Week 12 (`stepfunctions-filedelete-orchestration-execution-policy.json`):**
- Cho phép `dynamodb:GetItem`, `DeleteItem`, `PutItem` duy nhất trên bảng `FileNotes`.
- Cho phép `s3:DeleteObject` duy nhất trên các file trong `cloud26-phucnhan-bucket/*`.
- Nếu thiếu dòng `s3:DeleteObject`, bước xóa file trên S3 sẽ lập tức bị AWS chặn (`AccessDenied`) — đó chính là cách ta giả lập lỗi để test nhánh hoàn tác `RestoreNote`.

---

### 2.2 IAM Role (Danh tính dành cho dịch vụ chạy tự động)

**Role là gì?**
Khi **bạn** đăng nhập AWS Console hoặc gõ AWS CLI trên laptop, bạn dùng **IAM User** (có mật khẩu / access key lâu dài).
Nhưng khi **code Java trên Lambda** hoặc **Step Functions** tự chạy trên đám mây, bạn **không bao giờ** nhét file `accessKeys.csv` vào trong code (vì lộ code là mất tài khoản). Thay vào đó, AWS cho phép dịch vụ "khoác" lên mình một **IAM Role** (gọi là *Execution Role*) để nhận token tạm thời tự động từ AWS SDK.

Một IAM Role luôn có **2 mặt**:
1. **Trust Policy (Ai được phép đeo thẻ này?)**:
   - Role của Lambda tin tưởng `lambda.amazonaws.com`.
   - Role của Step Functions (`FileDeleteOrchestrationRole`) tin tưởng `states.amazonaws.com`. Lambda không thể lấy nhầm thẻ của Step Functions và ngược lại.
2. **Permissions Policies (Đeo thẻ này thì làm được gì?)**:
   - Là các **IAM Policy** (ở mục 2.1) được gắn vào Role.

**Tại sao Week 12 tách riêng Role của Lambda và Role của State Machine?**
- `Cloud26S3DeleteFunction` **không hề** tự xóa S3 hay DynamoDB; Role của nó chỉ có quyền gọi `CheckTokenIsValid` và ra lệnh `StartExecution` / `DescribeExecution` cho `FileDeleteOrchestration`.
- Chính `FileDeleteOrchestrationRole` mới giữ quyền xóa trên `FileNotes` và `cloud26-phucnhan-bucket`. Cách tách này đảm bảo mỗi thành phần chỉ có tối thiểu quyền nó thực sự cần.

---

### 2.3 Lambda Handler (Điểm bắt đầu chạy trong code)

**Handler là gì?**
Trong một ứng dụng Java thông thường chạy trên máy tính, chương trình luôn bắt đầu từ hàm `public static void main(String[] args)`.
Nhưng trên **AWS Lambda**, không có hàm `main`! Một file `.jar` bạn upload lên có thể chứa hàng chục class (`AuthCheck`, `Cors`, `S3DeleteFunction`, cộng thêm hàng trăm class thư viện AWS SDK). AWS cần bạn chỉ rõ **đúng tên package, tên class và tên hàm** cần gọi mỗi khi có request tới — chuỗi chỉ đường đó gọi là **Handler**.

**Cú pháp trong Java Lambda:**
```text
<tên-package>.<TênClass>::<tênPhươngThức>
```

**Ví dụ trong Week 12:**
```text
edu.cloudcomputing26.lambda.S3DeleteFunction::handleRequest
```
- `edu.cloudcomputing26.lambda`: package khai báo ở dòng đầu file Java.
- `S3DeleteFunction`: tên class public.
- `handleRequest`: hàm nhận `(APIGatewayV2HTTPEvent event, Context context)` và trả về `APIGatewayV2HTTPResponse`.

> **Lỗi hay gặp:** Mặc định khi mới tạo hàm Java trên AWS Console, AWS điền sẵn mẫu `example.Hello::handleRequest`. Nếu quên sửa lại thành `edu.cloudcomputing26.lambda.S3DeleteFunction::handleRequest`, Lambda sẽ báo lỗi `ClassNotFoundException` ngay khi gọi.

---

### 2.4 Lambda Function URL (Đầu nhận HTTP HTTPS cho một Lambda)

**Function URL là gì?**
Mặc định, một hàm Lambda nằm kín bên trong AWS — chỉ các dịch vụ AWS khác (hoặc AWS CLI có chữ ký IAM) mới gọi được nó; trình duyệt web (`fetch()` trong `index.html`) không thể gọi trực tiếp vào ARN của Lambda.

Trước đây, muốn trình duyệt gọi được Lambda phải dựng thêm một dịch vụ trung gian là **Amazon API Gateway**. Với ứng dụng nhỏ, AWS cung cấp **Lambda Function URL**: gắn trực tiếp một địa chỉ HTTPS cố định dạng:
```text
https://<url-id>.lambda-url.ap-southeast-1.on.aws/
```
cho đúng **1 hàm Lambda** đó.

Khi trình duyệt gọi `fetch("https://dana6wwfihs4kvlxoava7w3f3m0vjprj.lambda-url.ap-southeast-1.on.aws/?key=a.txt", { method: "DELETE", headers: ... })`:
1. Function URL tự động gom method (`DELETE`), query (`?key=a.txt`), headers (`Authorization`, `X-Note`) và body thành một object JSON theo chuẩn **Payload Format v2.0** (`APIGatewayV2HTTPEvent`).
2. Nó chuyển object đó vào **Handler** (`handleRequest`) của bạn.
3. Khi `handleRequest` trả về `APIGatewayV2HTTPResponse` (`statusCode: 200`, `headers`, `body`), Function URL biến nó ngược lại thành HTTP response trả về cho trình duyệt.

**Tại sao ta chọn `Auth type: NONE` khi tạo Function URL?**
- `Auth type` của Function URL chỉ có 2 chế độ: `AWS_IAM` (bắt người gọi phải ký request bằng AWS Access Key SigV4) hoặc `NONE` (AWS cho phép request HTTP đi vào tới hàm Lambda của bạn).
- Trình duyệt của người dùng web không có AWS Access Key, mà dùng **Bearer Token riêng của ứng dụng** (`Authorization: Bearer ...`). Vì vậy ta mở cổng ngoài ở mức `NONE` để request (kể cả gói `OPTIONS` preflight của CORS) đi vào được `handleRequest`, sau đó ngay dòng đầu trong code Java, `AuthCheck.isAuthorized(...)` sẽ kiểm tra token với `CheckTokenIsValid` và chặn `401` nếu sai mật khẩu.

---

## 3. Luồng chạy xuyên suốt 4 khái niệm trong 1 cú bấm nút Delete

1. Bạn bấm **Delete** trên trang Amplify → trình duyệt gửi `DELETE ?key=demo.txt` tới **Function URL** `https://dana6wwf...on.aws/`.
2. Function URL đánh thức `Cloud26S3DeleteFunction` và gọi đúng **Handler** `edu.cloudcomputing26.lambda.S3DeleteFunction::handleRequest`.
3. Code trong Handler cần gọi `CheckTokenIsValid` và `StartExecution` trên `FileDeleteOrchestration`. Nó xuất trình **IAM Role** của Lambda; AWS kiểm tra **IAM Policy** `cto-lambda-delete-execution-policy.json` gắn trên Role đó → hợp lệ nên cho đi qua.
4. `FileDeleteOrchestration` bắt đầu chạy, khoác **IAM Role** `FileDeleteOrchestrationRole` có gắn **IAM Policy** `stepfunctions-filedelete-orchestration-execution-policy.json` → được phép xóa note trong bảng `FileNotes` rồi xóa file trong `cloud26-phucnhan-bucket`.
