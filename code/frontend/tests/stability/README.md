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
pnpm.cmd exec playwright test --config=playwright.stability.config.ts -g 'P1-|known-p2' --output=../../output/playwright/regression
```

Bộ trên gồm 11 ca P1 và 4 ca P2 gốc. Nhóm bổ sung tạo thêm nhiều đơn và cần một volume QA sạch khác. Đặt E2E_QA_PROJECT trùng tên dự án Compose, mặc định là hotel-isolated-qa. Có thể dùng hậu tố ba chữ số như hotel-isolated-qa-212. Mỗi lần chỉ công bố một proxy QA trên 127.0.0.1:19080. Dừng proxy cũ trước khi chuyển nhóm.

```powershell
pnpm.cmd exec playwright test --config=playwright.stability.config.ts qr.spec.ts room-race.spec.ts invoice.spec.ts --output=../../output/playwright/extended
python tests/stability/check-invoice-pdf.py ../../output/playwright/regression ../../output/playwright/extended
```

Kiểm tra PDF dùng Python và pypdf. Tệp PDF dài dùng hóa đơn mô phỏng ở trình duyệt để kiểm tra đủ từng mã chi tiết. Hóa đơn ngắn và hóa đơn nhóm dùng giao dịch QA qua API. Ca QR chờ tiến trình hết hạn thật trong QA. Ca tranh phòng giữ khóa tạm trên PostgreSQL đã xác minh. Tất cả kiểm thử phải đạt, không đảo kỳ vọng hoặc bỏ qua lỗi.
