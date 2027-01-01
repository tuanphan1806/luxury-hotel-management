import AxeBuilder from "@axe-core/playwright";
import { expect, test, type Page, type Route } from "@playwright/test";

test.use({ serviceWorkers: "block" });

const booking = {
  id: 71, reservationCode: "RES-QA-REFUND", status: "CANCELLED", customerName: "Khách kiểm thử",
  checkIn: "2026-12-18T12:00:00", checkOut: "2026-12-19T12:00:00", guestCount: 1,
  totalAmount: 70_000, paidAmount: 35_000,
  roomTypes: [{ id: 1, roomTypeId: 1, roomTypeName: "Phòng tiêu chuẩn", quantity: 1 }],
};
const linked = {
  refundId: "qa-linked", refundCode: "RF-QA-71", bookingId: booking.id, reservationCode: booking.reservationCode,
  refundChannel: "MANUAL_BANK_TRANSFER", status: "REQUESTED", amount: 35_000,
  recipientBankName: "Ngân hàng QA", recipientAccountMasked: "****1234", recipientStatus: "SUBMITTED",
};
const standalone = {
  ...linked, refundId: "qa-standalone", refundCode: "RF-QA-72", bookingId: null, reservationCode: null,
  status: "AWAITING_CUSTOMER_INFO", recipientBankName: null, recipientAccountMasked: null, recipientStatus: null,
};
const pendingPath = "/api/payments/refunds/pending";
const refreshLabel = "Làm mới dữ liệu";
type Reply = (route: Route) => Promise<void>;

const emptyReviews = { items: [], total: 0, pages: 0 };

async function openDashboard(
  page: Page,
  refunds: Reply,
  reservations: Reply = route => route.fulfill({ json: [booking] }),
  reviews: Reply = route => route.fulfill({ json: emptyReviews }),
  role: "ADMIN" | "STAFF" = "ADMIN",
) {
  const { project } = test.info();
  if (project.name === "mobile-chrome") await page.setViewportSize({ width: 390, height: 844 });
  const origin = new URL(project.use.baseURL!).origin;
  await page.context().addCookies([{ name: "hotel_locale", value: "vi", url: origin }]);
  await page.route("**/*", async route => {
    const request = route.request();
    const url = new URL(request.url());
    if (url.origin !== origin || request.method() !== "GET") return route.abort();
    if (!url.pathname.startsWith("/backend_proxy/")) return route.continue();
    const path = url.pathname.slice("/backend_proxy".length);
    if (path === "/api/user/me") return route.fulfill({ json: { data: { id: 3, type: role, username: `qa-${role.toLowerCase()}` } } });
    if (path === "/api/reservations") return reservations(route);
    if (path === "/api/payments/sepay/events/review") return reviews(route);
    if (path === pendingPath) return refunds(route);
    if (path === "/api/reservation-operations/index") return route.fulfill({ json: { pending: [], history: [], contact: [] } });
    return route.fulfill({ json: [] });
  });
  await page.goto("/dashboard/reservations", { waitUntil: "domcontentloaded" });
  return page.getByRole("region", { name: "Xử lý đơn hoàn tiền", exact: true });
}

for (const role of ["ADMIN", "STAFF"] as const) {
  test(role + " · Chứng từ có nhiều mã hoàn không thể bỏ qua hoặc ghép lại", async ({page}) => {
    const codes = ["RF0123456789ABCDEF","RFFEDCBA9876543210"];
    await openDashboard(page, route => route.fulfill({json:[]}), undefined,
      route => route.fulfill({json:{total:1, pages:1, items:[
        {eventId:"QA-MIXED", providerEventId:"103", transferType:"in", amount:35000,
          status:"PROCESSED", awaitingEvidence:true, disputedRefundCodes:codes},
      ]}}), role);
    const item = page.getByRole("article").filter({hasText:"QA-MIXED"});
    await expect(item.getByText(/Chứng từ mâu thuẫn/)).toBeVisible();
    for(const code of codes) await expect(item.getByText(code,{exact:true})).toBeVisible();
    await expect(item.getByRole("button")).toHaveCount(0);
    expect(await item.evaluate(el => el.scrollWidth <= el.clientWidth + 1)).toBe(true);
  });

  test(role + " · SePay giữ cả phiếu đã mở xác nhận dự phòng khi chứng từ mâu thuẫn", async ({ page }) => {
    const held = { ...linked, payoutReconciliationRequired: true, bankDebitReported: true, receiptDisputed: true,
      awaitingBankConfirmation: true, fallbackOpened: true, fallbackReason: "Có biên lai", proofAssetId: 123 };
    const queue = await openDashboard(page, route => route.fulfill({ json: [held] }), undefined, undefined, role);
    await page.route("**/api/payments/refund/*/manual-details", route => route.fulfill({ json: {
      ...held, expectedAmount: held.amount, reservationId: held.bookingId, bankName: "Ngân hàng QA"
    } }));
    await queue.getByRole("button", { name: "Mở QR & theo dõi", exact: true }).click();
    const modal = page.getByTestId("manual-refund-modal");
    await expect(modal.getByText(/Chứng từ SePay mâu thuẫn/)).toBeVisible();
    await expect(modal.getByRole("button", { name: /Xác nhận thủ công|Quay lại QR/ })).toHaveCount(0);
    await expect(modal.getByText(/Xử lý sự cố đối chiếu/)).toHaveCount(0);
    await expect(modal.getByRole("img", { name: /QR/ })).toHaveCount(0);
    await expect(modal.getByRole("button", { name: "Đóng", exact: true }).last()).toBeVisible();
  });

  test(role + " · SePay chặn bỏ qua báo nợ và quyết định trên bản cũ", async ({ page }) => {
    let version = 2;
    const requests: unknown[] = [];
    await openDashboard(page, route => route.fulfill({ json: [] }), undefined,
      route => route.fulfill({ json: { total: 2, pages: 1, items: [
        { eventId: "QA-IN", eventVersion: version, providerEventId: "101", transferType: "in",
          amount: 50000, awaitingEvidence: version === 2 },
        { eventId: "QA-OUT", eventVersion: 0, providerEventId: "102", transferType: "out",
          amount: 35000, awaitingEvidence: true },
      ] } }), role);
    await page.route("**/api/payments/sepay/events/QA-IN/ignore", route => {
      requests.push(route.request().postDataJSON());
      return route.fulfill({ status: 409, json: { code: 5123, message: "Chứng từ đã thay đổi" } });
    });
    const outgoing = page.getByRole("article").filter({ hasText: "QA-OUT" });
    await expect(outgoing.getByText(/Chờ chứng từ gốc/)).toBeVisible();
    await expect(outgoing.getByRole("button")).toHaveCount(0);
    await page.getByRole("button", { name: "Bỏ qua", exact: true }).click();
    const dialog = page.getByTestId("sepay-action-modal");
    await dialog.locator("textarea").fill("Đã kiểm tra chứng từ");
    version = 3;
    const submit = dialog.getByRole("button", { name: "Xác nhận", exact: true });
    await submit.click();
    await expect(dialog.getByText(/Chứng từ đã thay đổi/)).toBeVisible();
    await expect(submit).toBeDisabled();
    expect(requests).toEqual([{ eventVersion: 2, reason: "Đã kiểm tra chứng từ" }]);
  });

  test(role + " · SePay tách thông báo chưa xác minh trên phiếu hoàn cọc", async ({ page }) => {
    const queue = await openDashboard(page, route => route.fulfill({ json: [linked] }), undefined, undefined, role);
    const movement = { version: 1, attempt: "RF-QA-71 TK1", amount: linked.amount, eligible: true };
    await page.route("**/api/payments/refund/*/manual-details", route => route.fulfill({ json: {
      ...linked, expectedAmount: linked.amount, reservationId: booking.id, bankName: "Ngân hàng QA",
      accountNumber: role === "STAFF" ? "QA1234" : undefined,
      awaitingBankConfirmation: true, refundQrCodeUrl: "/qa/obsolete-qr", payoutReconciliationRequired: true,
      debitReview: { snapshot: "s1", unclassified: true, wrongDestination: false,
        reopenAllowed: false, pendingAmount: linked.amount, unallocated: linked.amount, history: [], credits: [],
        debits: [{ ...movement, id: "complete", reference: "QA-REF-1" },
          { ...movement, id: "partial", eligible: false, awaitingEvidence: true, supportingNotice: true }] },
    } }));
    await queue.getByRole("button", { name: "Mở QR & theo dõi", exact: true }).click();
    const review = page.getByRole("region", { name: "Đối soát ngân hàng" });
    await expect(review.getByText(/Thông báo chưa xác minh/)).toBeVisible();
    await expect(review.getByText(/Thông báo chưa xác minh/)).toContainText("Chưa có mã tham chiếu");
    await expect(review.getByText(/Chênh lệch ngân hàng/)).toContainText(/35[.,]000/);
    await expect(review.getByText(/Ngân hàng đã báo tiền ra/)).toHaveCount(1);
    await expect(page.locator("img[src*='obsolete-qr']")).toHaveCount(0);
    if (role === "STAFF") await expect(page.getByText("•••• 1234", { exact: true })).toBeVisible();
    const action = review.getByRole("button", { name: "Đối soát giao dịch", exact: true });
    if (role === "ADMIN") {
      await action.click();
      await expect(review.getByRole("radio", { name: /Đã xác minh giao dịch/ })).toBeEnabled();
      await expect(review.getByRole("combobox", { name: /Giao dịch đã xác định/ })).toHaveCount(0);
    } else await expect(action).toHaveCount(0);
    expect(await review.evaluate(el => el.scrollWidth <= el.clientWidth + 1)).toBe(true);
  });

  test(`${role} · SePay chờ chứng từ và giao dịch có thể ghép`, async ({ page }) => {
    let corrected = false;
    await openDashboard(page, route => route.fulfill({ json: [] }), undefined,
      route => route.fulfill({ json: { total: 3, pages: 1, items: [
        { eventId: "QA-IN", providerEventId: "101", transferType: "in", amount: 50000, awaitingEvidence: !corrected },
        { eventId: "QA-OUT", providerEventId: "102", transferType: "out", amount: 35000,
          awaitingEvidence: true, linkedCompletionPending: true },
        { eventId: "QA-UNKNOWN", providerEventId: "103", amount: 35000, awaitingEvidence: true },
      ] } }), role);
    const queue = page.getByRole("region", { name: "Giao dịch ngân hàng cần đối soát" });
    const incoming = queue.getByRole("article").filter({ hasText: "QA-IN" });
    const outgoing = queue.getByRole("article").filter({ hasText: "QA-OUT" });
    const unknown = queue.getByRole("article").filter({ hasText: "QA-UNKNOWN" });
    await expect(unknown.getByText("Chưa xác định")).toBeVisible();
    await expect(unknown.getByRole("button")).toHaveCount(0);
    await expect(incoming.getByText(/Chờ chứng từ gốc/)).toBeVisible();
    await expect(incoming.getByRole("button")).toHaveCount(1);
    await expect(incoming.getByRole("button", { name: "Bỏ qua" })).toBeVisible();
    await expect(outgoing.getByText(/Không thu hoặc chi lại/)).toBeVisible();
    await expect(outgoing.getByRole("button")).toHaveCount(0);
    corrected = true;
    await page.getByRole("button", { name: refreshLabel }).click();
    await expect(incoming.getByRole("button", { name: "Ghép giao dịch" })).toBeVisible();
    await expect(incoming.getByRole("button", { name: "Tạo hoàn tiền" })).toBeVisible();
    await expect(incoming.getByRole("button", { name: "Khôi phục có kiểm soát" })).toHaveCount(role === "ADMIN" ? 1 : 0);
    await expect(outgoing.getByRole("button")).toHaveCount(0);
    expect(await queue.evaluate(el => el.scrollWidth <= el.clientWidth + 1)).toBe(true);
  });

  test(`${role} · ghép nút theo đơn, giữ đúng thao tác khi chờ hoàn hoặc quá giờ nhận`, async ({ page }, info) => {
    const admin = role === "ADMIN";
    await page.clock.setFixedTime(new Date("2026-12-18T13:30:00+07:00"));
    const stay = {
      ...booking, status: "CHECKED_IN", pricingVersion: "MOTEL_PACKAGE_V2",
      services: [{ status: "ACTIVE" }, { status: "CANCELLED" }],
    };
    const arrival = { ...stay, id: 72, reservationCode: "RES-LATE", status: "CONFIRMED", noShowEligible: true };
    const receipt = { refundId: "A", amount: 35_000, status: "SUCCEEDED", channel: "MANUAL_BANK_TRANSFER" };
    const cancelled = {
      ...booking, id: 73, reservationCode: "RES-RECEIPTS",
      refunds: [receipt, { ...receipt }, { ...receipt, refundId: "B" }],
    };
    await openDashboard(page, route => route.fulfill({ json: [linked] }),
      route => route.fulfill({ json: [stay, arrival, cancelled] }), undefined, role);
    const list = page.getByRole("region", { name: "Danh sách đặt phòng" });
    const buttons = (id: number) => list.locator(`button[data-modal-return-key^="reservation:${id}:"]:visible`);
    const service = "Chọn dịch vụ (1)";
    const history = admin ? ["Lịch sử"] : [];
    for (const width of info.project.name === "desktop-chrome" ? [1366, 1920] : [320, 390]) {
      await page.setViewportSize({ width, height: 840 });
      await expect(buttons(71)).toHaveText([
        "Xử lý hoàn tiền (1)", "Đối soát & trả phòng",
        ...(admin ? [service, "Gia hạn"] : ["Gia hạn", service]), ...history,
      ]);
      await expect(buttons(72)).toHaveText(["Nhận phòng", "Không đến", "Gia hạn", service, "Hủy đơn", ...history]);
      const record = "Hồ sơ hoàn tiền · 35.000 ₫";
      await expect(buttons(73)).toHaveText([`${record} · A`, `${record} · B`, "Hồ sơ hủy", ...history]);
      await expect(buttons(73).nth(0)).toHaveAttribute("title", "A");
      await expect(buttons(73).nth(1)).toHaveAttribute("title", "B");
      const rects = await buttons(71).evaluateAll(items => items.map(item => {
        const { x, y, width, height } = item.getBoundingClientRect();
        return { x, y, width, height };
      }));
      const first = rects[0], last = rects.at(-1)!, prev = rects.at(-2)!;
      expect(rects.every(r => r.height >= 44)).toBe(true);
      expect(first.width).toBeLessThanOrEqual(600);
      expect(rects[1].width).toBeCloseTo(first.width);
      expect(rects[1].y - first.y - first.height).toBeCloseTo(12);
      if (first.width >= 248) {
        expect(prev.y).toBeCloseTo(last.y);
        expect(last.x - prev.x - prev.width).toBeCloseTo(12);
        expect(last.width).toBeCloseTo(prev.width, 0);
      } else {
        expect(rects.every(r => r.width === first.width)).toBe(true);
      }
    }
    if (admin) {
      await buttons(73).last().click();
      await expect(page.getByTestId("reservation-audit-modal").getByRole("button", { name: /Hồ sơ hoàn tiền/ })).toHaveCount(2);
    }
  });

  test(`${role} · đóng hóa đơn trả tiêu điểm về đúng đơn kể cả khi chuyển bảng và thẻ`, async ({ page }, info) => {
    const stay = { ...booking, status: "CHECKED_OUT", paidAmount: booking.totalAmount };
    const other = { ...stay, id: 72, reservationCode: "RES-OTHER" };
    await openDashboard(page, route => route.fulfill({ json: [] }),
      route => route.fulfill({ json: [stay, other] }), undefined, role);
    const trigger = page.locator('button[data-modal-return-key="reservation:72:invoice"]:visible');
    const dialog = page.getByRole("dialog", { name: "Hóa đơn", exact: true });
    const desktop = info.project.name === "desktop-chrome";
    for (const escape of [true, false]) {
      const response = Promise.withResolvers<void>();
      await page.route("**/api/reservations/72/invoice", async route => {
        await response.promise;
        await route.fulfill({ json: { data: {
          ...other, invoiceNumber: "QA-72", issuedAt: other.checkOut, roomCharge: other.totalAmount,
          netPaidAmount: other.totalAmount, balanceAmount: 0, settlementStatus: "PAID", payments: [],
        } } });
      }, { times: 1 });
      if (desktop) await trigger.press("Enter");
      else await trigger.tap();
      try {
        await expect(trigger).toBeDisabled();
      } finally {
        response.resolve();
      }
      await expect(dialog).toBeVisible();
      if (desktop) await page.setViewportSize({ width: escape ? 1920 : 1366, height: 850 });
      if (escape) await page.keyboard.press("Escape");
      else await dialog.getByRole("button", { name: "Đóng", exact: true }).click();
      await expect(dialog).toBeHidden();
      await expect(trigger).toBeFocused();
    }
  });

  test(`${role} · hóa đơn đến muộn không giành bàn phím của hộp thoại dịch vụ`, async ({ page, isMobile }) => {
    const stay = { ...booking, status: "CHECKED_OUT", paidAmount: booking.totalAmount };
    const other = { ...booking, id: 72, reservationCode: "RES-OTHER", status: "CHECKED_IN" };
    await openDashboard(page, route => route.fulfill({ json: [] }),
      route => route.fulfill({ json: [stay, other] }), undefined, role);
    const response = Promise.withResolvers<void>();
    const requested = page.waitForRequest("**/api/reservations/71/invoice");
    await page.route("**/api/reservations/71/invoice", async route => {
      await response.promise;
      await route.fulfill({ json: { data: {
        ...stay, invoiceNumber: "QA-71", issuedAt: stay.checkOut, roomCharge: stay.totalAmount,
        netPaidAmount: stay.totalAmount, balanceAmount: 0, settlementStatus: "PAID", payments: [],
      } } });
    });
    const trigger = page.locator('button[data-modal-return-key="reservation:71:invoice"]:visible');
    const services = page.getByRole("button", { name: "Chọn dịch vụ", exact: true });
    const panel = page.getByTestId("reservation-services-modal");
    const close = panel.getByRole("button", { name: "Đóng", exact: true }).first();
    try {
      if (isMobile) await trigger.tap();
      else await trigger.press("Enter");
      const invoiceRequest = await requested;
      await expect(trigger).toBeDisabled();
      if (isMobile) await services.tap();
      else await services.click();
      await expect(panel.getByRole("dialog", { name: "Dịch vụ thêm · RES-OTHER" })).toBeVisible();
      await expect(close).toBeFocused();
      // Changing tasks must retire the old request before its response is released.
      await expect.poll(() => invoiceRequest.failure()).not.toBeNull();
    } finally {
      response.resolve();
    }
    await expect(trigger).toBeEnabled();
    await expect(page.getByRole("dialog", { name: "Hóa đơn", exact: true })).toHaveCount(0);
    await expect(close).toBeFocused();
    for (const key of ["Shift+Tab", "Tab"]) {
      await page.keyboard.press(key);
      await expect(panel.locator(":focus")).toHaveCount(1);
      await expect(page.getByRole("dialog")).toHaveCount(1);
    }
    await page.keyboard.press("Escape");
    await expect(services).toBeFocused();
  });

  test(`${role} · tải hóa đơn thất bại trả tiêu điểm về đúng nút và cho phép thử lại`, async ({ page, isMobile }) => {
    const stay = { ...booking, status: "CHECKED_OUT", paidAmount: booking.totalAmount };
    await openDashboard(page, route => route.fulfill({ json: [] }),
      route => route.fulfill({ json: [stay] }), undefined, role);
    const response = Promise.withResolvers<void>();
    let requests = 0;
    await page.route("**/api/reservations/71/invoice", async route => {
      if (++requests === 1) {
        await response.promise;
        return route.fulfill({ status: 409, json: { message: "Chưa tải được hóa đơn QA" } });
      }
      await route.fulfill({ json: { data: {
        ...stay, invoiceNumber: "QA-71", issuedAt: stay.checkOut, roomCharge: stay.totalAmount,
        netPaidAmount: stay.totalAmount, balanceAmount: 0, settlementStatus: "PAID", payments: [],
      } } });
    });
    const trigger = page.getByRole("button", { name: "In hóa đơn", exact: true });
    await trigger.press("Enter");
    try {
      await expect(trigger).toBeDisabled();
      if (!isMobile) await page.setViewportSize({ width: 1920, height: 940 });
    } finally {
      response.resolve();
    }
    await expect(page.getByText("Chưa tải được hóa đơn QA", { exact: true })).toBeVisible();
    await expect(trigger).toBeEnabled();
    await expect(trigger).toBeFocused();
    await page.keyboard.press("Enter");
    await expect(page.getByRole("dialog", { name: "Hóa đơn", exact: true })).toBeVisible();
    await page.keyboard.press("Escape");
    await expect(trigger).toBeFocused();
    expect(requests).toBe(2);
  });
}

test("mép phải nút hoàn tiền mặt vẫn nhận được thao tác khi cuộn qua nút lên đầu trang", async ({ page }) => {
  const rows = Array.from({ length: 4 }, (_, i) => ({
    ...booking, id: 71 + i, reservationCode: `RES-CASH-${i}`,
  }));
  const refunds = rows.map(({ id, reservationCode }) => ({
    bookingId: id, reservationCode, refundId: `cash-${id}`, refundCode: `RF-${id}`,
    refundChannel: "CASH_AT_COUNTER", status: "REQUESTED", amount: 35_000,
  }));
  const queue = await openDashboard(page, route => route.fulfill({ json: refunds }), route => route.fulfill({ json: rows }));
  await page.setViewportSize({ width: 390, height: 844 });
  const pay = queue.getByRole("article").filter({ hasText: "RES-CASH-2" })
    .getByRole("button", { name: "Hoàn tiền mặt", exact: true });
  await expect(pay).toBeEnabled();
  await pay.evaluate(async el => {
    await document.fonts.ready;
    const rect = el.getBoundingClientRect();
    window.scrollBy({ top: rect.top + rect.height / 2 - innerHeight + 40, behavior: "instant" });
    // Wait for the floating button's scroll handler and the next paint before checking the hit target.
    await new Promise<void>(resolve => requestAnimationFrame(() => requestAnimationFrame(() => resolve())));
  });
  await expect.poll(() => page.evaluate(() => window.scrollY)).toBeGreaterThan(520);
  await expect(page.getByRole("button", { name: /Lên đầu trang/ })).toBeHidden();
  await expect.poll(() => pay.evaluate(el => {
    const rect = el.getBoundingClientRect();
    return el.contains(document.elementFromPoint(rect.right - 4, rect.top + rect.height / 2));
  })).toBe(true);
});

test("hiện trọn tên hạng ngay trên số phòng khi hai hạng chỉ khác phần cuối", async ({ page }, info) => {
  const names = ["biển", "vườn"].map(view => `Phòng gia đình cao cấp hai giường đôi có ban công hướng ${view}`);
  const row = {
    ...booking, status: "CONFIRMED",
    roomTypes: names.map((roomTypeName, i) => ({ id: i + 1, roomTypeId: i + 1, roomTypeName, quantity: 1 })),
    rooms: [{ id: 1, roomName: "401", reservationRoomTypeId: 1 }, { id: 2, roomName: "403", reservationRoomTypeId: 2 }],
  };
  await openDashboard(page, route => route.fulfill({ json: [] }), route => route.fulfill({ json: [row] }));
  if (info.project.name === "desktop-chrome") await page.setViewportSize({ width: 1920, height: 900 });
  const list = page.getByRole("region", { name: "Danh sách đặt phòng" });
  for (const [index, name] of names.entries()) {
    const label = list.getByTitle(name, { exact: true }).filter({ visible: true });
    await expect(label).toBeVisible();
    await expect(label.locator("..")).toContainText(index === 0 ? "#401" : "#403");
    expect(await label.evaluate(el => el.scrollWidth <= el.clientWidth + 1 && el.scrollHeight <= el.clientHeight + 1)).toBe(true);
  }
});

for (const theme of ["light", "dark"]) {
  test(`đủ tương phản khi có cả giao dịch đối soát và phiếu hoàn (${theme})`, async ({ page }, info) => {
    if (info.project.name === "desktop-chrome") await page.setViewportSize({ width: 1920, height: 900 });
    await page.addInitScript(value => localStorage.setItem("hotel_accessibility_preferences", JSON.stringify({ theme: value })), theme);
    const items = [{
      eventId: "evt-1", providerEventId: "BANK-01", transferType: "in", amount: 850_000,
      bankReferenceCode: "QA-REF-01", paymentTransactionId: "QA-PAY-01",
    }];
    const cash = { ...linked, refundChannel: "CASH_AT_COUNTER" };
    const queue = await openDashboard(page, route => route.fulfill({ json: [cash] }), undefined,
      route => route.fulfill({ json: { items, total: 1, pages: 1 } }));
    await expect(page.locator("html")).toHaveAttribute("data-hotel-theme", theme);
    await expect(queue.getByText(/35\.000/)).toBeVisible();
    await expect(page.getByText("BANK-01", { exact: true })).toBeVisible();
    await expect(page.getByRole("button", { name: "Bỏ qua", exact: true })).toBeVisible();
    if (info.project.name === "desktop-chrome") await expect(page.getByRole("columnheader", { name: "Phòng ở" })).toBeVisible();
    const audit = await new AxeBuilder({ page }).include(".ops-page")
      .withRules(["color-contrast", "definition-list", "dlitem"]).analyze();
    expect(audit.violations.flatMap(rule => rule.nodes.map(node => [node.html, node.failureSummary]))).toEqual([]);
  });
}

test("thẻ hẹp vẫn hiện số khách, giờ thực tế và nhãn tạm tính khi tăng cỡ chữ", async ({ page }, info) => {
  if (info.project.name === "desktop-chrome") await page.setViewportSize({ width: 1024, height: 768 });
  await page.addInitScript(() => localStorage.setItem("hotel_accessibility_preferences", JSON.stringify({ textSize: "large" })));
  const stay = {
    ...booking, status: "CHECKED_IN", guestCount: 2, actualCheckIn: "2026-12-18T14:12:00",
    plannedTotalAmount: 800_000, projectedTotalAmount: 950_000, paidAmount: 425_000,
  };
  const departed = {
    ...stay, id: 72, reservationCode: "RES-OUT", status: "CHECKED_OUT", actualCheckOut: "2026-12-19T11:40:00",
  };
  await openDashboard(page, route => route.fulfill({ json: [] }), route => route.fulfill({ json: [stay, departed] }));
  await expect(page.locator("html")).toHaveAttribute("data-hotel-text-size", "large");
  const card = page.getByRole("article").filter({ hasText: stay.reservationCode });
  await expect(card).toContainText("2 khách", { useInnerText: true });
  await expect(card.getByText(/Nhận thực tế.*14:12/)).toBeVisible();
  await expect(card.getByText("Tạm tính hiện tại")).toBeVisible();
  const other = page.getByRole("article").filter({ hasText: departed.reservationCode });
  await expect(other.getByText(/Trả thực tế.*11:40/)).toBeVisible();
  await expect(other.getByText("Tạm tính hiện tại")).toBeHidden();
});

test("Shift+Tab giữ nút thao tác bên dưới thanh tiêu đề cố định", async ({ page }, info) => {
  const records = Array.from({ length: 6 }, (_, i) => ({
    ...booking, id: booking.id + i, reservationCode: `RES-FOCUS-${i}`, status: "CHECKED_IN",
  }));
  await openDashboard(page, route => route.fulfill({ json: [] }), route => route.fulfill({ json: records }));
  await page.setViewportSize(info.project.name === "mobile-chrome"
    ? { width: 390, height: 844 } : { width: 700, height: 760 });
  // Leave enough rows below the target to place it under the header in either sort order.
  const card = page.getByRole("article").filter({ hasText: "RES-FOCUS-" }).nth(1);
  const service = card.getByRole("button", { name: "Chọn dịch vụ", exact: true });
  const history = card.getByRole("button", { name: "Lịch sử", exact: true });
  const header = page.locator("header.dashboard-sidebar");
  await expect(header).toBeVisible();
  await history.focus();
  await service.evaluate(async el => {
    await document.fonts.ready;
    window.scrollBy({ top: el.getBoundingClientRect().top - 16, behavior: "instant" });
  });
  const bottom = await header.evaluate(el => el.getBoundingClientRect().bottom);
  await expect.poll(() => service.evaluate(el => el.getBoundingClientRect().top)).toBeLessThan(bottom);
  await page.keyboard.press("Shift+Tab");
  await expect(service).toBeFocused();
  await expect.poll(() => service.evaluate(el => {
    const rect = el.getBoundingClientRect();
    const style = getComputedStyle(el);
    return rect.top - parseFloat(style.outlineWidth) - parseFloat(style.outlineOffset);
  })).toBeGreaterThanOrEqual(bottom);
  await page.keyboard.press("Tab");
  await expect(history).toBeFocused();
});

test("nền nút chính và viền nút phụ phân biệt được với thẻ đặt phòng tối", async ({ page }, info) => {
  await page.addInitScript(() => localStorage.setItem("hotel_accessibility_preferences", JSON.stringify({ theme: "dark" })));
  const stay = { ...booking, status: "CHECKED_IN", pricingVersion: "MOTEL_PACKAGE_V2" };
  await openDashboard(page, route => route.fulfill({ json: [] }), route => route.fulfill({ json: [stay] }));
  await expect(page.locator("html")).toHaveClass(/hotel-dark-mode/);
  const list = page.getByRole("region", { name: "Danh sách đặt phòng" });
  for (const width of info.project.name === "desktop-chrome" ? [1366, 1920] : [390]) {
    await page.setViewportSize({ width, height: 850 });
    const main = list.getByRole("button", { name: "Đối soát & trả phòng", exact: true });
    await expect(main).toBeVisible();
    const contrast = await main.evaluate(el => {
      // Composite any translucent border over the actual button and row colors.
      const ctx = document.createElement("canvas").getContext("2d")!;
      const luminance = (...layers: string[]) => {
        ctx.clearRect(0, 0, 1, 1);
        for (const color of layers) {
          ctx.fillStyle = color;
          ctx.fillRect(0, 0, 1, 1);
        }
        const pixel = ctx.getImageData(0, 0, 1, 1).data;
        return [0.2126, 0.7152, 0.0722].reduce((sum, weight, i) => {
          const c = pixel[i] / 255;
          return sum + weight * (c <= 0.04045 ? c / 12.92 : ((c + 0.055) / 1.055) ** 2.4);
        }, 0);
      };
      const row = el.closest("article,tr")!;
      const background: string[] = [];
      for (let node: Element | null = row; node; node = node.parentElement) {
        background.unshift(getComputedStyle(node).backgroundColor);
      }
      const base = luminance(...background);
      const ratio = (value: number) => (Math.max(base, value) + 0.05) / (Math.min(base, value) + 0.05);
      return Array.from(row.querySelectorAll("button"), button => {
        const style = getComputedStyle(button);
        const fill = [...background, style.backgroundColor];
        const face = ratio(luminance(...fill));
        const edge = parseFloat(style.borderTopWidth) ? ratio(luminance(...fill, style.borderTopColor)) : 1;
        return { name: button.innerText, main: button === el, face, edge };
      });
    });
    for (const button of contrast) {
      expect(Math.max(button.face, button.edge), button.name).toBeGreaterThanOrEqual(3);
      if (button.main) expect(button.face, button.name).toBeGreaterThanOrEqual(2);
    }
  }
});

test("nút hủy và từ chối đủ tương phản trong danh sách đặt phòng ở giao diện tối", async ({ page }, info) => {
  await page.addInitScript(() => localStorage.setItem("hotel_accessibility_preferences", JSON.stringify({ theme: "dark" })));
  const rows = [
    { ...booking, status: "DRAFT" },
    { ...booking, status: "CANCELLATION_PENDING", id: 72, reservationCode: "RES-PENDING" },
  ];
  await openDashboard(page, route => route.fulfill({ json: [] }), route => route.fulfill({ json: rows }));
  await expect(page.locator("html")).toHaveClass(/hotel-dark-mode/);
  const list = page.getByRole("region", { name: "Danh sách đặt phòng" });
  for (const width of info.project.name === "desktop-chrome" ? [1366, 1920] : [390]) {
    await page.setViewportSize({ width, height: 850 });
    for (const name of ["Hủy đơn", "Từ chối xác nhận", "Hủy không hoàn"]) {
      await expect(list.getByRole("button", { name, exact: true })).toBeVisible();
    }
    const audit = await new AxeBuilder({ page }).include('section[aria-labelledby="reservation-list-title"]')
      .withRules(["color-contrast"]).analyze();
    expect(audit.violations, `Độ tương phản tại ${width}px`).toEqual([]);
  }
});

test("nút lên đầu trang nhường chỗ cho ngày trả và tên phòng dài", async ({ page }) => {
  const rows = Array.from({ length: 6 }, (_, index) => ({
    ...booking, id: booking.id + index, reservationCode: `RES-ROOM-${index}`,
    roomTypes: [...booking.roomTypes, { id: 2, roomTypeId: 2, roomTypeName: "Phòng gia đình có ban công hướng biển", quantity: 3 }],
  }));
  await openDashboard(page, route => route.fulfill({ json: [] }), route => route.fulfill({ json: rows }));
  const card = page.getByRole("article").filter({ hasText: "RES-ROOM-2" });
  const top = page.getByRole("button", { name: /Lên đầu trang/ });
  for (const [width, line] of [[320, card.getByText(/19\/12\/2026/)], [390, card.getByText(/ban công/)]] as const) {
    await page.setViewportSize({ width, height: 790 });
    await expect(line).toBeVisible();
    await page.evaluate(() => window.scrollTo({ top: document.body.scrollHeight, behavior: "instant" }));
    await expect(top).toBeVisible();
    await line.evaluate(async el => {
      await document.fonts.ready;
      const rect = el.getClientRects()[0];
      window.scrollBy({ top: rect.top + rect.height / 2 - window.innerHeight + 40, behavior: "instant" });
      await new Promise<void>(resolve => requestAnimationFrame(() => requestAnimationFrame(() => resolve())));
    });
    await expect.poll(() => page.evaluate(() => window.scrollY)).toBeGreaterThan(520);
    await expect(top).toBeHidden();
  }
});

test("nút lên đầu trang nhường chỗ cho bộ lọc ngày rồi hiện lại khi cuộn qua", async ({ page }, info) => {
  const rows = Array.from({ length: 8 }, (_, index) => ({
    ...booking, id: booking.id + index, reservationCode: `RES-FILTER-${index}`,
  }));
  await openDashboard(page, route => route.fulfill({ json: [linked] }), route => route.fulfill({ json: rows }));
  const panel = page.getByRole("region", { name: "Bộ lọc đơn đặt phòng" });
  const date = panel.getByLabel("Ngày sử dụng", { exact: true });
  const toTop = page.getByRole("button", { name: /Lên đầu trang/ });
  await expect(panel.locator("footer strong")).toHaveText(String(rows.length));
  if (info.project.name === "mobile-chrome") {
    for (const offset of [112, 40]) {
      await date.evaluate((el, distance) => {
        const rect = el.getBoundingClientRect();
        window.scrollBy({ top: rect.top + rect.height / 2 - window.innerHeight + distance, behavior: "instant" });
      }, offset);
      await expect.poll(() => page.evaluate(() => window.scrollY)).toBeGreaterThan(520);
      await expect(toTop).toBeHidden();
      await expect.poll(() => date.evaluate(el => {
        const rect = el.getBoundingClientRect();
        return document.elementFromPoint(rect.right - 21, rect.top + rect.height / 2) === el;
      })).toBe(true);
    }
  } else {
    const controls = panel.locator("select, input[type=date]");
    await expect(controls).toHaveCount(5);
    const tops = await controls.evaluateAll(elements => elements.map(el => el.getBoundingClientRect().top));
    expect(Math.max(...tops) - Math.min(...tops)).toBeLessThan(1);
  }
  await date.fill("2026-12-20");
  await expect(panel.locator("footer strong")).toHaveText("0");
  await panel.getByRole("button", { name: "Xóa toàn bộ bộ lọc" }).click();
  await expect(panel.locator("footer strong")).toHaveText(String(rows.length));

  const history = page.getByRole("button", { name: "Lịch sử", exact: true }).nth(2);
  await history.evaluate(el => {
    const rect = el.getBoundingClientRect();
    window.scrollBy({ top: rect.top + rect.height / 2 - window.innerHeight + 40, behavior: "instant" });
  });
  await expect.poll(() => history.evaluate(el => {
    const rect = el.getBoundingClientRect();
    return rect.height >= 44 && rect.right <= window.innerWidth &&
      el.contains(document.elementFromPoint(rect.right - 10, rect.top + rect.height / 2));
  })).toBe(true);
  if (info.project.name === "mobile-chrome") await expect(toTop).toBeHidden();

  await page.evaluate(() => window.scrollTo({ top: document.body.scrollHeight, behavior: "instant" }));
  await expect(toTop).toBeVisible();
  await toTop.click();
  await expect.poll(() => page.evaluate(() => window.scrollY)).toBe(0);
});

test("khoản chờ vẫn hiện sau khi danh sách đặt phòng tải xong, lọc đơn và tải lại trang", async ({ page }) => {
  const bookingsReady = Promise.withResolvers<void>();
  const queue = await openDashboard(page, route => route.fulfill({ json: [linked, standalone] }), async route => {
    await bookingsReady.promise;
    await route.fulfill({ json: [booking] });
  });
  await expect(page.getByRole("status", { name: "Đang tải đặt phòng" })).toBeVisible();
  await expect(queue.getByRole("article")).toHaveCount(2);
  bookingsReady.resolve();
  await expect(page.getByRole("button", { name: "Xử lý hoàn tiền (1)", exact: true })).toBeVisible();
  const linkedCard = queue.getByRole("article").filter({ hasText: booking.reservationCode });
  await expect(linkedCard.getByText("Chờ hoàn tiền", { exact: true })).toBeVisible();
  await expect(linkedCard.getByRole("button", { name: "Mở QR & theo dõi" })).toBeEnabled();
  await expect(queue.getByRole("article").filter({ hasText: standalone.refundCode })
    .getByRole("button", { name: "Chờ khách bổ sung" })).toBeDisabled();
  await expect(queue.getByRole("article").filter({ hasText: standalone.refundCode })
    .getByRole("button", { name: "Xử lý đơn", exact: true })).toHaveCount(0);
  await page.getByPlaceholder("Mã đơn, tên khách hoặc ID...").fill("khong-khop");
  await expect(page.getByText("Không có đặt phòng phù hợp", { exact: true })).toBeVisible();
  await expect(queue.getByText("2 khoản", { exact: true })).toBeVisible();
  await page.reload();
  await expect(page.getByRole("button", { name: "Xử lý hoàn tiền (1)", exact: true })).toBeVisible();
  await expect(queue.getByRole("article")).toHaveCount(2);
  await expect(linkedCard).toBeVisible();
});

test("Xử lý đơn mở hồ sơ hủy của đúng đơn ngay tại khung khi có hai đơn", async ({ page }) => {
  const otherBooking = { ...booking, id: 89, reservationCode: "RES-QA-OTHER" };
  const other = { ...linked, bookingId: otherBooking.id, reservationCode: otherBooking.reservationCode, refundId: "qa-other" };
  const queue = await openDashboard(page, route => route.fulfill({ json: [linked, other] }),
    route => route.fulfill({ json: [booking, otherBooking] }));
  const opened: number[] = [];
  await page.route("**/api/reservation-operations/*/cancellation", route => {
    opened.push(Number(new URL(route.request().url()).pathname.split("/").at(-2)));
    return route.fulfill({ json: { cancellationId: 5, notices: [], totalPaid: 35_000, legacyPending: false } });
  });
  for (const row of [otherBooking, booking]) {
    const card = queue.getByRole("article").filter({ hasText: row.reservationCode });
    const actions = card.getByRole("button", { name: "Xử lý đơn", exact: true });
    await expect(actions).toHaveAttribute("aria-expanded", "false");
    await actions.click();
    await expect(actions).toHaveAttribute("aria-expanded", "true");
    await card.getByRole("button", { name: "Hồ sơ hủy", exact: true }).click();
    const dialog = page.getByRole("dialog", { name: "Hồ sơ hủy · " + row.reservationCode });
    await expect(dialog).toBeVisible();
    await expect(dialog.getByRole("button", { name: "Yêu cầu khôi phục", exact: true })).toBeVisible();
    await expect.poll(() => opened.at(-1)).toBe(row.id);
    await dialog.getByRole("button", { name: "Đóng", exact: true }).click();
  }
  expect(opened).toEqual([otherBooking.id, booking.id]);
});

test("hồ sơ hủy đã hoàn tiền đóng được ngay, kể cả khi API cũ còn cho liên kết đơn", async ({ page }) => {
  const paidRefund = { refundId: "qa-paid", refundCode: "RF-QA-PAID", channel: "MANUAL_BANK_TRANSFER",
    status: "SUCCEEDED", amount: 35_000 };
  await openDashboard(page, route => route.fulfill({ json: [] }),
    route => route.fulfill({ json: [{ ...booking, refunds: [paidRefund] }] }));
  await page.route("**/api/reservation-operations/*/cancellation", route => route.fulfill({ json: {
    cancellationId: 5, previousStatus: "DRAFT", totalPaid: 35_000, legacyPending: false, canLinkReplacement: true,
    blocker: "Đơn đã có tiền hoàn cho khách nên không thể khôi phục.", notices: [],
    payoutStatuses: { [paidRefund.refundId]: "Đã xác nhận hoàn tiền." },
  } }));
  await page.getByRole("button", { name: "Hồ sơ hủy", exact: true }).click();
  const dialog = page.getByRole("dialog", { name: "Hồ sơ hủy · " + booking.reservationCode });
  await expect(dialog.getByText("Đã xác nhận hoàn tiền.", { exact: true })).toBeVisible();
  await expect(dialog.getByText("Đã hoàn 35.000 đ · Còn phải hoàn 0 đ", { exact: true })).toBeVisible();
  await expect(dialog.getByRole("heading", { name: "Đặt phòng mới sau khi đã hoàn tiền" })).toHaveCount(0);
  await expect(dialog.getByLabel("Mã đặt phòng mới")).toHaveCount(0);
  await expect(dialog.getByRole("button", { name: "Liên kết đơn mới" })).toHaveCount(0);
  await expect(dialog.getByRole("button", { name: "Yêu cầu khôi phục" })).toHaveCount(0);
  await dialog.getByRole("button", { name: "Đóng", exact: true }).click();
  await expect(dialog).toHaveCount(0);
});

test("tạm đóng và mở lại một khoản trong hồ sơ hủy, giữ số tiền qua lần tải lại", async ({ page }) => {
  let paused = false;
  let version = 2;
  const changes: boolean[] = [];
  const other = { ...linked, refundId: "qa-second", refundCode: "RF-QA-OTHER", amount: 14_000 };
  const refunds = () => [linked, other].map(r => ({ ...r, status: "AWAITING_CUSTOMER_INFO", channel: "MANUAL_BANK_TRANSFER",
    recipientStatus: null, recipientAccountMasked: null, recipientContactPaused: r === linked && paused }));
  const queue = await openDashboard(page, route => route.fulfill({ json: refunds().filter(r => !r.recipientContactPaused) }),
    route => route.fulfill({ json: [{ ...booking, refunds: refunds() }] }));
  await page.route("**/api/reservation-operations/71/cancellation", route => route.fulfill({ json: {
    cancellationId: 9, totalPaid: 49_000, notices: [], legacyPending: false,
    contactActions: { [linked.refundId]: { paused, version }, [other.refundId]: { paused: false, version: 2 } },
  } }));
  await page.route("**/api/reservation-operations/71/refunds/qa-linked/recipient-contact", route => {
    const body = route.request().postDataJSON();
    expect(body.version).toBe(version);
    if (body.paused) expect(body.reason).toBe("Khách chưa phản hồi");
    paused = body.paused;
    changes.push(paused);
    version++;
    return route.fulfill({ status: 200, body: "" });
  });
  const dialog = page.getByRole("dialog", { name: "Hồ sơ hủy · " + booking.reservationCode });
  const target = dialog.getByRole("group", { name: "Khoản hoàn " + linked.refundCode, exact: true });
  const closeContact = "Tạm đóng – chờ khách gửi tài khoản";
  const openRecord = () => page.getByRole("button", { name: "Hồ sơ hủy", exact: true }).click();
  await openRecord();
  await expect(target.getByRole("button", { name: closeContact })).toBeDisabled();
  await target.getByLabel("Lý do tạm đóng").fill("Khách chưa phản hồi");
  await target.getByRole("button", { name: closeContact }).click();
  await expect(target.getByRole("button", { name: "Mở lại để hoàn tiền" })).toBeVisible();
  await expect(dialog.getByRole("group", { name: "Khoản hoàn " + other.refundCode }).getByRole("button", { name: closeContact })).toBeVisible();
  await page.reload();
  await page.getByLabel("Hủy và hoàn tiền", { exact: true }).selectOption("PAUSED");
  await expect(queue.getByRole("article")).toHaveCount(1);
  await openRecord();
  await expect(dialog.getByText("Đã hoàn 0 đ · Còn phải hoàn 49.000 đ")).toBeVisible();
  await target.getByRole("button", { name: "Mở lại để hoàn tiền" }).click();
  await expect(target.getByRole("button", { name: closeContact })).toBeVisible();
  await dialog.getByRole("button", { name: "Đóng", exact: true }).click();
  await expect(page.getByText("Không có đặt phòng phù hợp", { exact: true })).toBeVisible();
  await expect(queue.getByRole("article")).toHaveCount(2);
  expect(changes).toEqual([true, false]);
});

test("mở xử lý theo mã đơn khi danh sách đặt phòng còn chậm, cho thử lại nếu lỗi", async ({ page }) => {
  const ready = Promise.withResolvers<void>();
  const queue = await openDashboard(page, route => route.fulfill({ json: [linked] }), async route => {
    await ready.promise;
    await route.fulfill({ json: [booking] });
  });
  let reads = 0;
  await page.route("**/api/reservations/" + booking.id, route => ++reads === 1
    ? route.fulfill({ status: 503, json: {} }) : route.fulfill({ json: { data: booking } }));
  await queue.getByRole("button", { name: "Xử lý đơn", exact: true }).click();
  await expect(queue.getByText("Chưa tải được thông tin đơn.")).toBeVisible();
  await queue.getByRole("button", { name: "Thử lại" }).click();
  await expect(queue.getByRole("button", { name: "Hồ sơ hủy", exact: true })).toBeVisible();
  expect(reads).toBe(2);
  ready.resolve();
  await expect(page.getByRole("status", { name: "Đang tải đặt phòng" })).toHaveCount(0);
  await expect(queue.getByRole("button", { name: "Hồ sơ hủy", exact: true })).toBeVisible();
});

test("nút QR trên khung và trong đơn mở đúng cùng khoản giữa hai khoản cùng số tiền", async ({ page }) => {
  const other = { ...linked, refundId: "qa-another-refund", refundCode: "RF-QA-SECOND" };
  const queue = await openDashboard(page, route => route.fulfill({ json: [linked, other] }));
  const readIds: string[] = [];
  await page.route("**/api/payments/refund/*/manual-details", route => {
    const id = new URL(route.request().url()).pathname.split("/").at(-2)!;
    readIds.push(id);
    const row = id === other.refundId ? other : linked;
    return route.fulfill({ json: { ...row, expectedAmount: row.amount, reservationId: row.bookingId, bankName: "Ngân hàng QA" } });
  });
  const refundList = page.getByTestId("reservation-refunds-modal");
  const details = page.getByTestId("manual-refund-modal");
  for (const source of [queue, refundList]) {
    if (source === refundList) await page.getByRole("button", { name: "Xử lý hoàn tiền (2)", exact: true }).click();
    await source.getByRole("article").filter({ hasText: other.refundCode })
      .getByRole("button", { name: "Mở QR & theo dõi", exact: true }).click();
    await expect(details.getByText(other.refundCode, { exact: true })).toBeVisible();
    await expect(details).toContainText(booking.reservationCode);
    await expect(details.locator("header")).toContainText(/35[.,]000\s*₫/);
    await details.getByRole("button", { name: "Đóng", exact: true }).click();
  }
  expect(readIds).toEqual([other.refundId, other.refundId]);
});

for (const count of [1, 2]) {
  test(`đơn hủy có ${count} khoản hoàn chỉ thêm mã khi trùng số tiền và mở đúng hồ sơ`, async ({ page }) => {
    const amount = count === 1 ? 70_000 : 35_000;
    const refunds = Array.from({ length: count }, (_, i) => ({
      refundId: `completed-${i}`, refundCode: `RF-0${i + 1}`,
      channel: "MANUAL_BANK_TRANSFER", status: "SUCCEEDED", completionMethod: "SEPAY_WEBHOOK", amount,
    }));
    await openDashboard(page, route => route.fulfill({ json: [] }),
      route => route.fulfill({ json: [{ ...booking, refunds }] }));
    await page.route("**/api/payments/refund/*/manual-details", route => {
      const id = new URL(route.request().url()).pathname.split("/").at(-2);
      const refund = refunds.find(item => item.refundId === id);
      return refund
        ? route.fulfill({ json: { ...refund, expectedAmount: amount, reservationId: booking.id } })
        : route.fulfill({ status: 404, json: {} });
    });

    const label = `Hồ sơ hoàn tiền · ${amount.toLocaleString("vi-VN")} ₫`;
    const names = refunds.map(refund => count === 1 ? label : `${label} · ${refund.refundCode}`);
    const buttons = page.getByRole("button", { name: /^Hồ sơ hoàn tiền ·/ });
    const details = page.getByTestId("manual-refund-modal");
    await expect(buttons).toHaveText(names);
    for (const [index, refund] of refunds.entries()) {
      await page.getByRole("button", { name: names[index], exact: true }).click();
      await expect(details.getByText(refund.refundCode, { exact: true })).toBeVisible();
      await details.getByRole("button", { name: "Đóng", exact: true }).click();
    }

    await page.getByRole("button", { name: "Lịch sử", exact: true }).click();
    const historyButtons = page.getByTestId("reservation-audit-modal").getByRole("button", { name: /^Hồ sơ hoàn tiền ·/ });
    await expect(historyButtons).toHaveText(names);
    await historyButtons.last().click();
    await expect(details.getByText(refunds[count - 1].refundCode, { exact: true })).toBeVisible();
  });
}

test("danh sách hoàn tải chậm chỉ mở khung khi có khoản và ẩn lại khi hết việc", async ({ page }) => {
  const refundsReady = Promise.withResolvers<void>();
  let pending = [linked];
  const queue = await openDashboard(page, async route => {
    await refundsReady.promise;
    await route.fulfill({ json: pending });
  });
  await expect(page.getByText(booking.customerName, { exact: true }).filter({ visible: true })).toBeVisible();
  await expect(queue).toHaveCount(0);
  refundsReady.resolve();
  await expect(queue.getByRole("article")).toHaveCount(1);
  pending = [];
  await page.getByRole("button", { name: refreshLabel }).click();
  await expect(queue).toHaveCount(0);
  const empty = page.waitForResponse(r => r.url().endsWith(pendingPath) && r.ok());
  await page.reload();
  expect(await (await empty).json()).toEqual([]);
  await expect(page.getByText(booking.customerName, { exact: true }).filter({ visible: true })).toBeVisible();
  await expect(queue).toHaveCount(0);
});

test("lỗi tải không tạo khung rỗng hoặc xóa các khoản đã tải, cho phép thử lại", async ({ page }) => {
  let error = true;
  const queue = await openDashboard(page, route => error
    ? route.fulfill({ status: 503, json: { message: "QA" } })
    : route.fulfill({ json: [linked] }));
  const retry = page.getByRole("status").filter({ hasText: "danh sách hoàn tiền" })
    .getByRole("button", { name: "Thử lại", exact: true });
  await expect(page.getByText("Chưa tải được danh sách hoàn tiền.", { exact: true })).toBeVisible();
  await expect(queue).toHaveCount(0);
  error = false;
  await retry.click();
  await expect(queue.getByRole("article")).toHaveCount(1);
  await expect(retry).toHaveCount(0);
  error = true;
  await page.getByRole("button", { name: refreshLabel }).click();
  await expect(page.getByText(/Đang hiển thị kết quả lần tải trước/)).toBeVisible();
  await expect(queue.getByText(booking.reservationCode)).toBeVisible();
  error = false;
  await retry.click();
  await expect(retry).toHaveCount(0);
  await expect(queue.getByRole("article")).toHaveCount(1);
});

test("hai danh sách cùng lỗi chỉ thử lại đúng khu vực được chọn", async ({ page }) => {
  let refunds = 0;
  let reviews = 0;
  const unavailable = { status: 503, json: { message: "QA" } };
  const queue = await openDashboard(page,
    route => route.fulfill(++refunds === 1 ? unavailable : { json: [linked] }),
    undefined,
    route => route.fulfill(++reviews === 1 ? unavailable : { json: emptyReviews }),
  );
  const refundError = page.getByRole("status").filter({ hasText: "danh sách hoàn tiền" });
  const bankError = page.getByRole("alert").filter({ hasText: "giao dịch chờ đối soát" });
  const retry = { name: "Thử lại", exact: true };
  await expect(bankError).toBeVisible();
  await refundError.getByRole("button", retry).click();
  await expect(queue).toBeVisible();
  await expect(refundError).toHaveCount(0);
  expect([refunds, reviews]).toEqual([2, 1]);
  // The alert clears as soon as the retry starts, before the request reaches the mock.
  const reviewRetry = page.waitForResponse(response =>
    new URL(response.url()).pathname === "/backend_proxy/api/payments/sepay/events/review");
  await bankError.getByRole("button", retry).click();
  expect((await reviewRetry).status()).toBe(200);
  await expect(bankError).toHaveCount(0);
  await expect(queue).toBeVisible();
  expect([refunds, reviews]).toEqual([2, 2]);
});

test("thu hồi quyền xem sẽ ẩn cả các khoản đã tải", async ({ page }) => {
  let allowed = true;
  const queue = await openDashboard(page, route => allowed
    ? route.fulfill({ json: [linked] })
    : route.fulfill({ status: 403, json: { message: "Forbidden" } }));
  await expect(queue.getByText(booking.reservationCode)).toBeVisible();
  allowed = false;
  await page.getByRole("button", { name: refreshLabel }).click();
  await expect(page.getByText("Chưa tải được danh sách hoàn tiền.", { exact: true })).toBeVisible();
  await expect(queue).toHaveCount(0);
});

test("kết quả cũ về muộn không làm hiện lại khoản đã xử lý", async ({ page }) => {
  const oldRequest = Promise.withResolvers<void>();
  const releaseOld = Promise.withResolvers<void>();
  let reads = 0;
  const queue = await openDashboard(page, async route => {
    const number = ++reads;
    if (number === 2) {
      oldRequest.resolve();
      await releaseOld.promise;
    }
    await route.fulfill({ json: number <= 2 ? [linked] : [] });
  });
  await expect(queue).toBeVisible();
  const refresh = page.getByRole("button", { name: refreshLabel });
  await refresh.click();
  await oldRequest.promise;
  await refresh.click();
  await expect(queue).toHaveCount(0);
  const late = page.waitForResponse(r => r.url().endsWith(pendingPath));
  releaseOld.resolve();
  expect(await (await late).json()).toEqual([linked]);
  await page.evaluate(() => new Promise<void>(done => requestAnimationFrame(() => requestAnimationFrame(() => done()))));
  await expect(queue).toHaveCount(0);
});
