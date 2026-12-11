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

async function openDashboard(page: Page, refunds: Reply, reservations: Reply = route => route.fulfill({ json: [booking] })) {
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
    if (path === "/api/user/me") return route.fulfill({ json: { data: { type: "ADMIN", username: "qa-admin" } } });
    if (path === "/api/reservations") return reservations(route);
    if (path === pendingPath) return refunds(route);
    if (path === "/api/reservation-operations/index") return route.fulfill({ json: { pending: [], history: [], contact: [] } });
    return route.fulfill({ json: [] });
  });
  await page.goto("/dashboard/reservations", { waitUntil: "domcontentloaded" });
  return page.getByRole("region", { name: "Xử lý đơn hoàn tiền", exact: true });
}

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
  test(`đơn hủy có ${count} khoản hoàn chỉ ghi số tiền trên nút và mở đúng hồ sơ`, async ({ page }) => {
    const amount = count === 1 ? 70_000 : 35_000;
    const refunds = Array.from({ length: count }, (_, i) => ({
      refundId: `completed-${i}`, refundCode: `RF-QA-COMPLETED-${i}`,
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

    const label = { name: `Hồ sơ hoàn tiền · ${amount.toLocaleString("vi-VN")} ₫`, exact: true };
    const buttons = page.getByRole("button", label);
    const details = page.getByTestId("manual-refund-modal");
    await expect(buttons).toHaveCount(count);
    for (const [index, refund] of refunds.entries()) {
      await buttons.nth(index).click();
      await expect(details.getByText(refund.refundCode, { exact: true })).toBeVisible();
      await details.getByRole("button", { name: "Đóng", exact: true }).click();
    }

    await page.getByRole("button", { name: "Lịch sử", exact: true }).click();
    const historyButtons = page.getByTestId("reservation-audit-modal").getByRole("button", label);
    await expect(historyButtons).toHaveCount(count);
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
  const retry = page.getByRole("button", { name: "Thử lại", exact: true });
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
