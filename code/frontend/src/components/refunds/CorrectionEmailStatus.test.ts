import { expect, it } from "vitest";
import { correctionEmailLabel, refundTime, type CorrectionEmail } from "./CorrectionEmailStatus";

const sent: CorrectionEmail = { noticeId: 7, status: "SENT", canResendNow: false, acceptanceUncertain: false };

it.each([
  ["SENT", "ACCEPTED", "Đã gửi. Chưa có xác nhận từ hộp thư của khách."],
  ["SENT", "DELIVERED", "Đã giao đến hộp thư của khách."],
  ["SENT", "HARD_BOUNCE", "Hộp thư của khách từ chối nhận email. Hãy kiểm tra địa chỉ."],
  ["PENDING", null, "Đang chờ gửi."],
  ["PROCESSING", null, "Đang gửi."],
  ["FAILED", null, "Gửi lỗi. Hệ thống sẽ thử lại."],
] as const)("shows the provider and queue outcomes for %s / %s", (status, deliveryStatus, label) => {
  expect(correctionEmailLabel({ ...sent, status, deliveryStatus })[0]).toBe(label);
});

it("shows an uncertain send and the exact Vietnam retry time across midnight", () => {
  expect(correctionEmailLabel({ ...sent, status: "FAILED", acceptanceUncertain: true })[0]).toContain("Chưa rõ");
  expect(refundTime("2026-12-05T17:04:52Z", "vi-VN", true)).toContain("00:04:52");
  expect(refundTime("2026-12-05T17:04:52Z", "vi-VN", true)).toContain("06/12/2026");
});
