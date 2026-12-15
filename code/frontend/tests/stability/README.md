# Hồi quy tại quầy

Chỉ dùng trên máy kiểm thử với Compose QA và volume mới. Không dùng cơ sở dữ liệu dùng chung.
Chạy backend từ cùng phiên bản mã nguồn. Đợi proxy 127.0.0.1:19080 sẵn sàng trước khi build.
Cấu hình kế thừa bước xác minh mạng nội bộ, PostgreSQL và tài khoản giả của playwright.qa.config.ts.
Các ca tạo đơn, nhân viên, ca làm, giao dịch và chứng từ mẫu. Giữ dữ liệu sau khi chạy để đối soát.

Từ code/frontend trong PowerShell, với pnpm đã cài theo lockfile và Chrome có sẵn

```powershell
$env:BACKEND_INTERNAL_URL='http://127.0.0.1:19080'
$env:NEXT_PUBLIC_BACKEND_URL='http://localhost:19080'
pnpm.cmd run build
pnpm.cmd exec playwright test --config=playwright.stability.config.ts p1.spec.ts
pnpm.cmd exec playwright test --config=playwright.stability.config.ts known-p2.spec.ts
```

Nhóm P1 là điều kiện nghiệm thu. Nhóm P2 chạy riêng và báo lỗi thực khi vi phạm.
Không dùng test.skip, test.fail hay đảo kỳ vọng để biến lỗi thành kết quả đạt.
Ca QR chờ tiến trình hết hạn thật trong QA. Ca tranh phòng chỉ giữ khóa tạm trên PostgreSQL đã xác minh.
Kiểm tra thêm PDF trong output/playwright/stability khi chẩn đoán bản in.
