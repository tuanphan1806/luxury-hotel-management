# Quy trình hoàn tiền

## Nguyên tắc chung

- Kênh thanh toán online hiện hành là SePay/VietQR. Giao diện khách và nhân viên
  chỉ hiển thị tên phương thức là **QR** hoặc **chuyển khoản ngân hàng**.
- Đơn đang chờ hủy chuyển sang **Đã hủy** sau khi hoàn xong khoản hủy và
  giải quyết hết các khoản hoàn còn chờ trên đơn. Khi khách chỉ nhận lại tiền
  chuyển thừa, đặt phòng tiếp tục ở trạng thái hiện tại.
- Mọi phương thức hoàn tiền đi qua một điểm hoàn tất duy nhất trong
  `PaymentRefundService`; không endpoint nào được cập nhật thẳng reservation.
- Refund phải đúng toàn bộ `expected_amount`. Không chấp nhận hoàn thiếu, hoàn
  nhiều lần hoặc dùng một giao dịch ngân hàng cho hai refund.

## Hoàn bằng QR/chuyển khoản

1. Nếu chưa có tài khoản nhận, refund ở `AWAITING_CUSTOMER_INFO`; khách cung cấp
   đúng bốn trường: ngân hàng, số tài khoản, họ tên chủ tài khoản và mã ngân hàng
   được chọn từ danh mục.
2. Khi đã có người nhận, refund chuyển sang `REQUESTED`, có `refund_code` duy nhất
   dạng `RF` + 16 ký tự và `expected_amount`.
3. Staff/Admin chuyển đúng số tiền và ghi đúng `refund_code` trong nội dung chuyển
   khoản. UI hiển thị **Đang chờ xác nhận tự động từ ngân hàng**.
4. Webhook SePay `transferType = out` được xác thực bằng
   `Authorization: Apikey <key>`. Hệ thống chỉ hoàn tất khi nội dung chứa đúng một
   `refund_code` đang chờ và số tiền bằng chính xác `expected_amount`.
5. Event SePay được lưu bền vững và dedup theo provider event id; `referenceCode`
   và provider time UTC được giữ làm bằng chứng đối soát. Replay trả ACK nhưng
   không hoàn lần hai.
6. Giao dịch ra không khớp mã, khớp nhiều mã hoặc sai số tiền vào
   `REVIEW_REQUIRED`; không tự gán gần đúng.

`READY_FOR_MANUAL_TRANSFER` chỉ còn là alias tương thích cho dữ liệu cũ. V29
chuyển các hàng QR đang ở trạng thái đó sang `REQUESTED`.

## Fallback khi thiếu webhook

- Admin ghi lý do để mở xử lý dự phòng. **Quay lại QR** mở đúng mã của khoản
  hoàn còn chờ, kể cả khi đã điền thời điểm chuyển hoặc tải ảnh. Biên lai nháp
  được giữ để dùng tiếp khi mở lại dự phòng.
- Để xác nhận thủ công, người xử lý đối chiếu tài khoản, số tiền và mã hoàn,
  nhập thời điểm chuyển và gắn ảnh biên lai. Admin có thể thay ảnh nháp.
- Xác nhận ghi chi một lần và lưu ảnh tại thời điểm xác nhận trong lịch sử
  hoạt động của đơn. Mỗi lần sửa biên lai sau đó yêu cầu quyền admin và lý do.
  Lịch sử giữ ảnh cũ, ảnh mới, người thao tác và thời điểm. Đổi ảnh chỉ cập nhật chứng từ.
- Webhook khớp mã hoàn và số tiền trong lúc đang mở dự phòng sẽ chốt khoản hoàn
  qua SePay. Nếu admin đã xác nhận thủ công, giao dịch khớp đầu tiên bổ sung
  tham chiếu ngân hàng vào hồ sơ và lịch sử. Cả hai luồng dùng chung khóa của
  khoản hoàn và chỉ ghi một bút toán chi. Giao dịch khác dùng lại mã sau khi
  đã đối chiếu được đưa vào hàng chờ kiểm tra.

## Hoàn tiền mặt

- Chọn tiền mặt tạo refund `REQUESTED`; reservation giữ nguyên.
- Staff dùng nút **Xác nhận đã giao tiền mặt cho khách** sau khi đã giao thực tế.
- Tiền mặt không cần tài khoản nhận, mã giao dịch hoặc ảnh minh chứng.
- Chỉ thao tác xác nhận giao tiền mới chuyển refund sang `SUCCEEDED` và cho phép
  reservation đi tiếp.

## Bảo mật dữ liệu người nhận

Danh sách vận hành chỉ hiển thị ngân hàng và bốn số cuối. Thông tin đầy đủ chỉ
được tải qua endpoint staff/admin, không ghi vào URL, toast, log hoặc localStorage.

```dotenv
REFUND_DATA_ENCRYPTION_KEY=<base64-32-byte-key>
SEPAY_WEBHOOK_API_KEY=<same-value-configured-in-sepay-webhook>
SEPAY_REFUND_WEBHOOK_TIMEOUT_MINUTES=45
```

- `SEPAY_WEBHOOK_SECRET` vẫn được nhận làm alias API key để không phá cấu hình
  local cũ. Cấu hình mới nên dùng `SEPAY_WEBHOOK_API_KEY`.
- `SEPAY_WEBHOOK_HMAC_SECRET` chỉ dành cho webhook legacy khi không cấu hình API
  key; khi API key đã có, request sai API key không được hạ cấp sang HMAC.
- Không commit API key, khóa mã hóa hoặc số tài khoản thật vào Git.
- Không đổi `REFUND_DATA_ENCRYPTION_KEY` sau khi đã có dữ liệu nếu chưa có quy
  trình xoay khóa và mã hóa lại.

## URL webhook local

```text
https://<ngrok-host>/api/payments/sepay/webhook
```

Trong SePay, chọn xác thực API key và cấu hình nhận cả giao dịch tiền vào lẫn tiền
ra. Không bật bộ lọc chỉ gửi khi có mã thanh toán nếu muốn giữ được giao dịch
không khớp trong hàng đợi đối soát.
