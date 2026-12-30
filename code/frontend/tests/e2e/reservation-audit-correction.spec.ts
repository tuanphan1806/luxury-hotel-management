import { expect, test } from "@playwright/test";

test.use({ serviceWorkers: "block" });

for (const [action, operation, before, after, label] of [
  ["CONFIRM", "UNDO_CONFIRMATION", "CONFIRMED", "DRAFT", "Đưa về chờ xác nhận"],
  ["MARK_NO_SHOW", "UNDO_NO_SHOW", "NO_SHOW", "CONFIRMED", "Gỡ dấu Khách không đến"],
  ["CANCEL", "OPEN_CANCELLATION", "CANCELLED", "DRAFT", "Mở hồ sơ hủy"],
]) {
  test(`offers the right correction for ${action} and reads the API response`, async ({ page }) => {
    const origin = new URL(test.info().project.use.baseURL!).origin;
    const code = "RES-QA-AUDIT";
    const reason = "Chọn nhầm đơn ở quầy";
    const now = new Date().toISOString();
    const writes: object[] = [];
    const fileActions: { reason: string }[] = [];
    const event = { id: 51, reservationId: 32, reservationCode: code, targetId: "32", targetType: "RESERVATION",
      action, actorName: "Lễ tân", actorRole: "STAFF", scope: "OPERATION", riskLevel: "NORMAL", occurredAtUtc: now };
    await page.context().addCookies([{ name: "hotel_locale", value: "vi", url: origin }]);
    await page.route("**/*", async route => {
      const url = new URL(route.request().url());
      if (url.origin !== origin) return route.abort();
      if (!url.pathname.startsWith("/backend_proxy/")) return route.continue();
      const path = url.pathname.slice("/backend_proxy".length);
      if (path === "/api/user/me") return route.fulfill({ json: { data: { username: "qa-admin", type: "ADMIN" } } });
      if (path === "/api/admin/audit-logs") return route.fulfill({ json: { data: { content: [event], totalPages: 1 } } });
      if (path.endsWith("/51/reservation-correction")) {
        if (route.request().method() === "POST") writes.push(route.request().postDataJSON());
        const result = writes.length || fileActions.length === 2 ? { auditId: 52, actor: "QA", time: now, reason, status: after } : undefined;
        return route.fulfill({ json: { data: { operation, reservationId: 32, reservationCode: code, status: result ? after : before,
          version: 3, netPaid: operation === "OPEN_CANCELLATION" ? 0 : 150000, totalAccepted: 150000,
          rooms: 2, cancellationId: operation === "OPEN_CANCELLATION" ? 7 : undefined, result } } });
      }
      if (path === "/api/reservations/32") return route.fulfill({ json: { data: { id: 32, reservationCode: code,
        status: before, checkIn: now, checkOut: now } } });
      if (path === "/api/reservation-operations/32/cancellation") return route.fulfill({ json: { cancellationId: 7,
        reason: "Nhân viên chọn nhầm", previousStatus: "DRAFT", totalPaid: 150000, notices: [], payoutStatuses: {},
        restoration: fileActions.length ? { id: 9, reason: fileActions[0].reason, contactMethod: "Tại quầy",
          requestedBy: "QA", requestedAt: now, expiresAt: now, status: fileActions.length === 1 ? "PENDING" : "APPROVED" } : null } });
      if (path === "/api/reservation-operations/32/restorations" || path === "/api/reservation-operations/32/restorations/9/approve") {
        fileActions.push(route.request().postDataJSON());
        return route.fulfill({ json: { id: 9, status: fileActions.length === 1 ? "PENDING" : "APPROVED" } });
      }
      return route.fulfill({ json: [] });
    });
    async function openRow() {
      await page.getByRole("button", { name: /Xem thay đổi|Chi tiết/ }).filter({ visible: true }).first().click();
      return page.getByRole("dialog");
    }
    await page.goto("/dashboard/audit-logs");
    const dialog = await openRow();
    await expect(dialog).toContainText("2 phòng trong đơn");
    await expect(dialog).toContainText("150.000 đ");
    const button = dialog.getByRole("button", { name: label, exact: true });
    if (operation === "OPEN_CANCELLATION") {
      await expect(dialog).toContainText("Đã thu cho đơn: 150.000 đ");
      await expect(dialog).toContainText("Tiền đang tính vào đơn: 0 đ");
      await button.click();
      await expect(page.getByRole("heading", { name: "Hồ sơ hủy · " + code })).toBeVisible();
      await page.getByLabel("Cách liên hệ khách").fill("Tại quầy");
      await page.getByLabel("Khách đã xác nhận muốn giữ phòng").check();
      await page.getByLabel("Lý do thao tác").fill("Quầy hủy nhầm");
      await page.getByRole("button", { name: "Yêu cầu khôi phục", exact: true }).click();
      await page.getByLabel(/Căn cứ xác minh chưa chi tiền/).fill(reason);
      await page.getByRole("button", { name: "Phê duyệt khôi phục", exact: true }).click();
      await expect(page.getByText("Đã khôi phục đặt phòng.", { exact: true })).toBeVisible();
      expect(fileActions.map(item => item.reason)).toEqual(["Quầy hủy nhầm", reason]);
      expect(writes).toEqual([]);
    } else {
      await expect(button).toBeDisabled();
      await dialog.getByLabel("Lý do sửa").fill(reason);
      await button.click();
      await expect(dialog.getByRole("status")).toContainText(reason);
      await page.reload();
      const reopened = await openRow();
      await expect(reopened).toContainText("Đã sửa");
      await expect(reopened.getByRole("button", { name: label })).toHaveCount(0);
      expect(writes).toEqual([{ expectedVersion: 3, reason }]);
    }
  });
}
