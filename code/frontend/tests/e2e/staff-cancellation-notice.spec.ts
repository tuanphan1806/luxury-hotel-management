import { expect, test, type Page } from "@playwright/test";

test.use({ serviceWorkers: "block" });

async function openCancellation(page: Page) {
  const origin = new URL(test.info().project.use.baseURL!).origin;
  await page.context().addCookies([{ name: "hotel_locale", value: "vi", url: origin }]);
  const checkIn = new Date(Date.now() + 7 * 86_400_000);
  const booking = {
    id: 1, reservationCode: "RES-QA-CANCEL", status: "CONFIRMED", customerName: "Khách QA",
    checkIn: checkIn.toISOString(), checkOut: new Date(checkIn.getTime() + 86_400_000).toISOString(),
    guestCount: 1, totalAmount: 100_000, paidAmount: 50_000,
    roomTypes: [{ id: 1, roomTypeId: 1, roomTypeName: "Phòng tiêu chuẩn", quantity: 1 }],
  };
  const writes: string[] = [];
  const refund = {
    bookingId: booking.id, reservationCode: booking.reservationCode, refundId: "qa-refund",
    amount: booking.paidAmount, refundVersion: 1, status: "REQUESTED", cancellationRefund: true,
  };
  let channel: string | undefined;
  await page.route("**/*", async (route) => {
    const request = route.request();
    const url = new URL(request.url());
    if (url.origin !== origin) return route.abort();
    const path = url.pathname;
    const isRead = request.method() === "GET" || request.method() === "HEAD";
    if (!path.startsWith("/backend_proxy/")) return isRead ? route.continue() : route.abort();
    if (!isRead) writes.push(`${request.method()} ${path}`);
    if (path.endsWith("/api/user/me")) return route.fulfill({ json: { data: { id: 7, type: "STAFF", username: "qa-staff" } } });
    if (path.endsWith("/api/payments/sepay/events/review")) return route.fulfill({ json: { items: [], total: 0, pages: 0 } });
    if (path.endsWith("/api/reservations")) return route.fulfill({ json: { data: [booking] } });
    if (path.endsWith("/api/reservation-operations/index")) return route.fulfill({ json: { pending: [], history: [], contact: [] } });
    if (path.endsWith(`/api/reservations/cancel/${booking.id}/staff`) && request.method() === "PATCH") {
      channel = request.postDataJSON().refundChannel;
      booking.status = "CANCELLED";
      return route.fulfill({ json: { data: booking } });
    }
    if (path.endsWith("/api/payments/refunds/pending") && channel) {
      return route.fulfill({ json: { data: [{
        ...refund, refundChannel: channel,
        status: channel === "CASH_AT_COUNTER" ? "REQUESTED" : "AWAITING_CUSTOMER_INFO",
        cashStartRequired: channel === "CASH_AT_COUNTER",
      }] } });
    }
    if (path.endsWith("/api/reservation-operations/refunds/qa-refund/cash-status") && request.method() === "POST") {
      expect(request.headers()["x-desk-operator"]).toBe("STAFF:7");
      return route.fulfill({ json: { ...refund, refundChannel: channel } });
    }
    return route.fulfill({ json: [] });
  });

  await page.goto(`/dashboard/reservations?reservationCode=${booking.reservationCode}`);
  await page.getByRole("button", { name: "Hủy đơn", exact: true }).click();
  const dialog = page.getByRole("dialog", { name: `Hủy đơn ${booking.reservationCode}`, exact: true });
  const confirm = dialog.getByRole("button", { name: "Xác nhận hủy đơn" });
  return { dialog, confirm, booking, writes };
}

test("Esc trả tiêu điểm về đúng nút Hủy đơn và không gửi lệnh hủy", async ({ page }) => {
  const { dialog, writes } = await openCancellation(page);
  await expect(dialog.getByRole("textbox", { name: "Lý do hủy" })).toBeFocused();
  await page.keyboard.press("Escape");
  await expect(dialog).toBeHidden();
  await expect(page.getByRole("button", { name: "Hủy đơn", exact: true })).toBeFocused();
  expect(writes).toEqual([]);
});

test("Esc giữ đúng nút Hủy đơn khi chuyển giữa thẻ và bảng", async ({ page }) => {
  const { dialog, booking, writes } = await openCancellation(page);
  const cancel = page.getByRole("button", { name: "Hủy đơn", exact: true });
  for (const width of [1920, 1366]) {
    if (width === 1366) await cancel.press("Enter");
    await expect(dialog.getByRole("textbox", { name: "Lý do hủy" })).toBeFocused();
    await page.setViewportSize({ width, height: 850 });
    const row = page.locator(width === 1920 ? "tbody tr" : "article").filter({ hasText: booking.reservationCode });
    await expect(row).toBeVisible();
    await page.keyboard.press("Escape");
    await expect(dialog).toBeHidden();
    await expect(row.getByRole("button", { name: "Hủy đơn", exact: true })).toBeFocused();
  }
  expect(writes).toEqual([]);
});

test("staff sees the effect of cancelling and can close before committing", async ({ page }) => {
  const { dialog, confirm, booking, writes } = await openCancellation(page);
  await expect(dialog).toHaveAccessibleDescription(/Đã hủy.*phòng có thể được đặt lại ngay/);
  await expect(dialog.getByRole("status")).toContainText(/khoản hoàn sẽ chờ khách bổ sung.*liên kết trong email/);
  await expect(confirm).toBeDisabled();

  await dialog.getByText("Tiền mặt tại quầy", { exact: true }).click();
  await expect(dialog.getByRole("status")).toContainText(/chờ giao tiền tại quầy.*khi khách đã nhận đủ/);
  await dialog.getByRole("textbox", { name: "Lý do hủy" }).fill("Chọn nhầm đơn");
  await expect(confirm).toBeEnabled();

  await dialog.getByRole("spinbutton", { name: "Tiền phạt" }).fill(String(booking.paidAmount));
  await expect(dialog.getByRole("radio")).toHaveCount(0);
  await expect(dialog.getByRole("status")).toHaveCount(0);
  await expect(confirm).toBeVisible();
  await dialog.getByRole("button", { name: "Đóng", exact: true }).click();
  await expect(dialog).toBeHidden();
  expect(writes).toEqual([]);
});

for (const channel of ["MANUAL_BANK_TRANSFER", "CASH_AT_COUNTER"] as const) {
  test(`confirming a cancellation leaves the ${channel} refund pending`, async ({ page }) => {
    const { dialog, confirm, booking, writes } = await openCancellation(page);
    if (channel === "CASH_AT_COUNTER") {
      await dialog.getByText("Tiền mặt tại quầy", { exact: true }).click();
    }
    await dialog.getByRole("textbox", { name: "Lý do hủy" }).fill("Khách đã yêu cầu hủy");
    const sent = page.waitForRequest(request => request.url().endsWith(`/api/reservations/cancel/${booking.id}/staff`) && request.method() === "PATCH");
    await confirm.click();
    expect((await sent).postDataJSON()).toMatchObject({ refundPayment: true, refundChannel: channel });
    await expect(dialog).toBeHidden();
    if (channel === "CASH_AT_COUNTER") {
      const handover = page.getByRole("dialog", { name: "Hoàn tiền mặt", exact: true });
      await expect(handover).toContainText(booking.reservationCode);
      await expect(handover.getByRole("button", { name: "Bắt đầu giao tiền", exact: true })).toBeVisible();
      await handover.getByRole("button", { name: "Đóng", exact: true }).click();
      await expect(handover).toBeHidden();
    } else {
      await expect(page.getByText("Đã hủy và giải phóng phòng. Khoản hoàn đang chờ khách bổ sung tài khoản.")).toBeVisible();
    }
    await page.reload();
    await expect(page.getByRole("button", { name: "Hồ sơ hủy", exact: true })).toBeVisible();
    await expect(page.getByRole("button", { name: "Xử lý hoàn tiền (1)", exact: true })).toBeVisible();
    // Cash preview inspects the record by POST. It must never claim or complete a payout.
    expect(writes).toEqual([
      `PATCH /backend_proxy/api/reservations/cancel/${booking.id}/staff`,
      ...(channel === "CASH_AT_COUNTER" ? ["POST /backend_proxy/api/reservation-operations/refunds/qa-refund/cash-status"] : []),
    ]);
  });
}
