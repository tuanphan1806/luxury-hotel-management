# Triển khai luồng hủy phòng và hoàn tiền

Áp dụng cho backend Spring Boot, frontend Next.js và schema PostgreSQL V45. Các lệnh bên dưới dành cho người vận hành trong cửa sổ triển khai đã phê duyệt. `hotel` và `hotel_restore` là tên ví dụ. Chạy thử trên bản phục hồi độc lập trước khi kết nối database đích.

## 1. Cấu hình và bản sao phục hồi

- Chạy `python scripts/check-refund-release.py` trong môi trường backend và `python scripts/check-refund-release.py --component frontend` trong môi trường frontend. Có thể thêm `--env-file <đường-dẫn>` để kiểm tra riêng một tệp. Công cụ in tên cấu hình và trạng thái. Mã thoát 2 yêu cầu xem lại mục được đánh dấu. Các mục Flyway/JPA có thể dùng giá trị mặc định của bản phát hành. Đối chiếu thêm cấu hình ghi đè trên nền tảng.
- Backend dùng profile `prod`, PostgreSQL, `ddl-auto=validate`, Flyway bật kiểm tra checksum và vô hiệu hóa clean. Tắt dữ liệu demo. Kiểm tra các trường `HOTEL_*`, `SEED_MEDIA_BASE_URL`, khóa JWT, HTTPS của `FRONTEND_BASE_URL` và `BACKEND_BASE_URL`, CORS cho đúng frontend. Vercel dùng `BACKEND_INTERNAL_URL` đến backend và `NEXT_PUBLIC_API_URL=/backend_proxy`. Xem [các biến của nền tảng](PRODUCTION_DEPLOYMENT.md).
- Bảo quản phiên bản hiện tại của `REFUND_DATA_ENCRYPTION_KEY` (Base64 của 32 byte) và cấu hình nhà cung cấp trong secret manager. Backend dùng cùng khóa để bảo vệ dữ liệu hoàn tiền và nội dung thư trong outbox. Kiểm tra khả năng giải mã khi phục hồi và dung lượng DB cho ảnh hiện tại, lịch sử, WAL và backup. Hạn chế quyền đọc bảng chứa ảnh, manifest và bản sao lưu.
- Chọn mốc cắt chuyển, tạm dừng thao tác ghi hoàn tiền và worker gửi thư trên bản cũ trong giai đoạn đổi phiên bản. Bảo đảm webhook nhận trong thời gian bảo trì được xếp hàng bền vững hoặc được lấy bù từ SePay, ghi nhận mốc cuối đã đối soát. Tránh để hai bản cùng xử lý.
- Sao lưu ngoài máy chủ, mã hóa và hạn chế quyền truy cập. Tạo snapshot/PITR nhà cung cấp và một bản dump nhất quán của toàn DB, gồm Flyway, booking, lịch sử tài khoản, hoàn tiền, giao dịch, sự kiện ngân hàng, journal, outbox, audit, media và byte ảnh. Sao lưu riêng bản gốc tại kho ảnh theo đúng object key, ghi nhận các phiên bản và biến thể đã từng công bố. Dùng `PGHOST`, `PGPORT`, `PGUSER` và `PGPASSFILE` được bảo vệ.

```sh
pg_dump --format=custom --file=/secure/refund/before.dump --dbname=hotel
createdb hotel_restore
pg_restore --exit-on-error --no-owner --no-acl --dbname=hotel_restore /secure/refund/before.dump
```

Khởi động đúng artifact trên bản phục hồi với secret tương thích, tắt gửi thư ra ngoài và kết nối ngân hàng. Xem `flyway_schema_history`, đối chiếu checksum; Flyway sẽ áp dụng các migration còn thiếu đến V45. Giữ nguyên migration đã chạy. Đối chiếu số đơn, tổng tiền theo trạng thái, số giao dịch, bút toán, số tài khoản nhận hoàn từng phiên bản và số lần đính chính. Kiểm tra cả một khoản hoàn cũ còn chờ đối soát. Xác nhận trước kích hoạt bằng readiness, health tổng hợp, API, frontend và luồng đăng nhập.

## 2. Chuyển và bảo vệ biên lai cũ

Biên lai mới được lưu trong `refund_proof_content` và phục vụ qua `/api/refund-proofs/{id}` có kiểm tra quyền mỗi lần đọc. `REFUND_PROOFS` có thể có ảnh hiện hành, ảnh thay thế đã xác nhận, ảnh chưa gắn và snapshot cũ chỉ chứa URL. Kiểm kê metadata tại nhà cung cấp theo thư mục biên lai, đối chiếu với DB và các liên kết lịch sử. Giữ riêng các object chỉ tìm thấy ở nhà cung cấp và điều tra nguồn gốc. Không suy ra rằng kho trống từ một DB không có bản ghi.

Xuất bản gốc từ tài khoản quản trị kho vào thư mục lưu trữ riêng, giữ nguyên cây object key và byte gốc. Với public ID Cloudinary không có phần mở rộng, công cụ cũng chấp nhận đúng một tệp khớp loại nội dung. Bảo vệ bản xuất và manifest bằng ACL chỉ cho người vận hành, sao lưu ngoài hệ thống và lưu digest của manifest tại nơi độc lập. Chạy bằng Python 3.11 trở lên và `psql`. Có thể dùng `--psql` để chỉ định đường dẫn trình khách.

```sh
python code/backend/db/postgres/legacy-refund-proofs.py inventory --database hotel
python code/backend/db/postgres/legacy-refund-proofs.py plan --database hotel --archive /secure/refund/originals --manifest /secure/refund/manifest.json
python code/backend/db/postgres/legacy-refund-proofs.py copy --database hotel --archive /secure/refund/originals --manifest /secure/refund/manifest.json
python code/backend/db/postgres/legacy-refund-proofs.py verify --database hotel --manifest /secure/refund/manifest.json
```

`plan` tạo tệp mới, ghi kích thước, loại và SHA-256 của từng bản gốc. `copy` khóa dòng, kiểm tra nội dung trước khi đổi object key và chạy lại được bằng cùng manifest sau khi gián đoạn. ID, liên kết khoản hoàn, URL lịch sử dùng để tra cứu và dữ liệu audit được giữ nguyên. Nếu có thêm bản ghi cũ trong lúc chuyển, dùng `plan --prior-manifest <manifest-đã-duyệt> --manifest <manifest-mới>` với cùng kho bản gốc. Dừng khi có tham chiếu bất nhất, tệp thiếu, digest sai hoặc dung lượng không đủ. Khắc phục bằng bản gốc đáng tin cậy.

Sau khi copy, tạo một dump mới và phục hồi vào DB trống khác. Chạy `verify --database <db-phục-hồi> --manifest /secure/refund/manifest.json` trên đó. Trên ứng dụng trỏ đến bản phục hồi, admin phải xem được cả ảnh hiện tại và ảnh cũ kèm lý do. Khách đúng đơn sau hoàn thành và nhân viên đã xử lý chỉ xem được ảnh hiện hành theo quyền. Thử thêm khách khác, nhân viên khác và trình duyệt ẩn danh với chính các URL đã kiểm kê. Kiểm tra `Cache-Control: private, no-store` trên phản hồi chứa ảnh.

### Thu hồi URL tại kho và CDN

Chỉ thực hiện sau khi đủ ảnh, lịch sử và bản phục hồi đã xác minh. Không xóa bản gốc. Từ tài khoản quản trị, hạn chế đường dẫn công khai của đúng tập biên lai, giữ quyền đọc sao lưu riêng và lưu biên nhận thay đổi theo từng kho.

- **Cloudinary**. Bảo vệ bản gốc và các bản cũ bằng kiểu phân phối `authenticated` hoặc chính sách truy cập tương đương. Thu hồi delivery `upload` cũ và invalidate các URL đã phát hành, kể cả URL có version, biến thể và custom CDN. Đối chiếu phạm vi invalidation thực tế theo cấu hình tài khoản. [Quyền truy cập Cloudinary](https://cloudinary.com/documentation/control_access_to_media) · [Invalidation trên CDN](https://cloudinary.com/documentation/invalidate_cached_media_assets_on_the_cdn)
- **S3 và CloudFront**. Chặn đọc công khai với đúng prefix và các phiên bản object, kiểm tra cả bucket policy, ACL và quyền đọc qua CDN. Hạn chế origin, vô hiệu hóa cache cũ và giữ quyền đọc bản sao cho nhóm phụ trách phục hồi. [Chính sách S3](https://docs.aws.amazon.com/AmazonS3/latest/userguide/example-bucket-policies.html) · [Phiên bản object](https://docs.aws.amazon.com/AmazonS3/latest/userguide/versioning-workflows.html)
- **Kho local và reverse proxy**. Di chuyển bản gốc ra vùng phục vụ công khai hoặc chặn riêng đường dẫn `refund_proofs` ngay tại mọi máy phục vụ ảnh. Kiểm tra thứ tự các quy tắc Nginx và các alias. Ảnh phòng vẫn phải tải được.

Xóa cache ảnh cũ đã được phát hành qua Next/Vercel hoặc CDN riêng. Từ phiên ẩn danh kiểm tra chính xác các URL origin, CDN và biến thể đã ghi trước khi chuyển. Lặp lại sau khi nhà cung cấp hoàn tất invalidation; yêu cầu 401/403/404 và không trả byte ảnh. Đối chứng bằng một ảnh phòng công khai trả 200 và ảnh riêng tư qua API trả 200 cho admin có quyền. Ghi mã HTTP, mốc giờ, số lượng và checksum. Bảo vệ danh sách URL thực. Bản ảnh đã tải về thiết bị trước lúc thu hồi nằm ngoài phạm vi thu hồi từ máy chủ.

## 3. Thư yêu cầu tài khoản và thư khôi phục

Backend gửi thư giao dịch qua HTTPS của SendGrid hoặc Brevo. Chọn `EMAIL_PROVIDER`, đặt `EMAIL_FROM_EMAIL` với sender đã xác minh. SendGrid dùng `VERIFICATION_SENDGRID_API_KEY` và có thể dùng `VERIFICATION_SENDGRID_FROM_EMAIL`. Với Brevo cấu hình `BREVO_API_KEY` và `BREVO_WEBHOOK_SECRET` cho `/api/email/brevo/webhook`. Xem [kích hoạt và phục hồi cấu hình Brevo](BREVO_EMAIL.md).

Trên staging, giới hạn người nhận vào hộp thư QA đã duyệt. Tạo mới một đơn thử, yêu cầu tài khoản rồi thử hủy nhầm và khôi phục. Mở cả hai thư; hostname khớp frontend, đường dẫn `/booking/notice?id=…` đúng đơn. Khách có tài khoản quay lại được sau đăng nhập. Khách vãng lai dùng mã có hạn trong fragment. Kiểm tra hết hạn, cấp lại và việc liên kết cũ mất quyền ghi khi khoản hoàn đổi trạng thái. Đối chiếu outbox, số thư thực nhận và nhật ký hoạt động. Khi provider từ chối ghi nhận, kiểm tra retry/gửi lại. Với trạng thái tiếp nhận chưa chắc chắn, đối chiếu với provider trước khi gửi lại. Lưu riêng kết quả provider chấp nhận và bằng chứng thư đến hộp thư.

## 4. SePay và phục hồi dịch vụ

Đặt webhook HTTPS `POST /api/payments/sepay/webhook` và chọn cùng cơ chế ở hai đầu. HMAC dùng `SEPAY_WEBHOOK_HMAC_SECRET` hoặc `SEPAY_WEBHOOK_SECRET`, chữ ký của timestamp, dấu chấm và byte gốc; giữ đồng hồ đồng bộ. Header là `X-SePay-Signature` và `X-SePay-Timestamp`. Nếu đặt `SEPAY_WEBHOOK_API_KEY`, backend ưu tiên `Authorization: Apikey …`. [Xác thực webhook SePay](https://developer.sepay.vn/vi/sepay-webhooks/xac-thuc)

Kiểm tra tài khoản chi của khách sạn, chiều tiền ra, mã hoàn, số tiền và định danh giao dịch của nhà cung cấp. QR thu tiền có thể dùng tài khoản định danh ảo khác tài khoản quyết toán; đối chiếu cặp này trong cấu hình của ngân hàng. Thông báo chỉ có tài khoản của khách sạn không chứng minh tên hoặc số tài khoản của bên nhận. Mỗi khoản hoàn chỉ được chốt và ghi bút toán một lần. Cùng một giao dịch khớp đến sau xác nhận tay được gắn để đối soát. Khi có dấu hiệu một giao dịch khác hoặc sai số tiền, kiểm tra hàng chờ cùng sao kê trước khi xử lý tiếp.

`SEPAY_API_ACCESS_TOKEN` cấp quyền lấy giao dịch; dùng `SEPAY_API_BANK_ACCOUNT_ID` nếu cần giới hạn đúng tài khoản. Blueprint Render hiện tắt `SEPAY_RECONCILIATION_ENABLED`. Chọn cửa sổ lấy bù và mốc giao dịch đã kiểm chứng, kiểm tra quyền token cùng cursor rồi bật worker, theo dõi backlog, độ trễ và sự kiện chưa khớp. Webhook và worker phải dùng cùng quy tắc đối soát. Dùng dữ liệu ngân hàng thử có chữ ký hoặc môi trường thử của nhà cung cấp cho smoke test.

Nếu cần quay lui, dừng các writer và worker trên bản lỗi, giữ hàng đợi giao dịch đến muộn. Dùng bản ứng dụng tương thích schema V45 và API ảnh riêng. Phục hồi dump/PITR vào DB riêng, kiểm tra khóa mã hóa, ảnh và dữ liệu tài chính; đối chiếu toàn bộ giao dịch, thay đổi đơn và email phát sinh sau mốc backup rồi mới chuyển kết nối. Giữ nguyên chính sách chặn tại kho/CDN. Kích hoạt một bộ worker, đưa những sự kiện còn thiếu qua đường xử lý có chống trùng và so khớp lại số bút toán. Ghi mốc sao lưu, phục hồi và quyết định mở lại dịch vụ.
