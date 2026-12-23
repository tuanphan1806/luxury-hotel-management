import { expect, test, type Page, type TestInfo } from "@playwright/test";

test.use({ serviceWorkers: "block", timezoneId: "America/Los_Angeles" });

const firstCheck = Date.parse("2026-12-11T04:55:55Z");
const firstDeadline = firstCheck + 10_000;
const cooldown = 15 * 60_000;
const code = "RES-QA-EMAIL";

async function openCancellation(page: Page, info: TestInfo) {
  if (info.project.name === "mobile-chrome") await page.setViewportSize({ width: 390, height: 844 });
  const origin = new URL(info.project.use.baseURL!).origin;
  await page.context().addCookies([{ name: "hotel_locale", value: "vi", url: origin }]);
  // A fast device clock must not open the buttons before the server's deadline.
  const clientTime = firstCheck + 2 * 86_400_000;
  await page.clock.install({ time: new Date(clientTime - 60_000) });
  const booking = {
    id: 1, reservationCode: code, status: "CANCELLED", customerName: "Khách QA", guestCount: 1,
    checkIn: "2026-12-18T12:00:00", checkOut: "2026-12-19T12:00:00", totalAmount: 70_000, paidAmount: 35_000,
    roomTypes: [{ id: 1, roomTypeId: 1, roomTypeName: "Phòng tiêu chuẩn", quantity: 1 }],
  };
  const rows = [
    { id: 12, created: "2026-12-11T04:41:05Z", status: "SENT" },
    { id: 11, created: "2026-12-05T04:41:05Z", status: "SENT" },
  ];
  const state = { now: firstCheck, deadline: firstDeadline, failNextRead: false, posts: [] as number[] };
  await page.route("**/*", async route => {
    const request = route.request();
    const url = new URL(request.url());
    if (url.origin !== origin) return route.abort();
    if (!url.pathname.startsWith("/backend_proxy/")) return route.continue();
    const path = url.pathname.slice("/backend_proxy".length);
    if (request.method() === "GET") {
      if (path === "/api/user/me") return route.fulfill({ json: { data: { type: "ADMIN", username: "qa-admin" } } });
      if (path === "/api/reservations") return route.fulfill({ json: { data: [booking] } });
      if (path === "/api/reservation-operations/index") return route.fulfill({ json: { pending: [], history: [], contact: [] } });
      if (path === "/api/reservation-operations/1/cancellation") {
        if (state.failNextRead) {
          state.failNextRead = false;
          return route.fulfill({ status: 500, json: { message: "Lỗi kiểm thử" } });
        }
        return route.fulfill({ json: {
          cancellationId: 9, totalPaid: 35_000, legacyPending: false,
          noticesCheckedAt: new Date(state.now).toISOString(),
          notices: rows.map(row => ({ ...row, type: "BOOKING_CANCELLED", attempts: 1,
            canResend: state.now >= state.deadline, resendAvailableAt: new Date(state.deadline).toISOString(),
            awaitingDeliveryResult: false })),
        } });
      }
      return route.fulfill({ json: [] });
    }
    const match = /^\/api\/reservation-operations\/1\/notices\/(\d+)\/resend$/.exec(path);
    if (request.method() !== "POST" || !match) return route.abort();
    expect(request.headers()["idempotency-key"]).toBeTruthy();
    state.posts.push(Number(match[1]));
    if (state.now < state.deadline) return route.fulfill({ status: 429, json: { message: "Chưa đến giờ gửi lại email." } });
    state.deadline = state.now + cooldown;
    rows.unshift({ id: 13, created: new Date(state.now).toISOString(), status: "PENDING" });
    return route.fulfill({ status: 204, body: "" });
  });
  await page.goto("/dashboard/reservations?reservationCode=" + code);
  const open = page.getByRole("button", { name: "Hồ sơ hủy", exact: true });
  // Let the dashboard finish loading before controlling the notice deadline.
  await expect(open).toBeVisible();
  await page.clock.pauseAt(new Date(clientTime));
  await open.click();
  const emails = page.getByRole("region", { name: "Email của đơn" });
  const buttons = emails.getByRole("button", { name: "Gửi lại email", exact: true });
  return { state, buttons, emails, open };
}

test.afterEach(async ({ page }) => {
  // Also release the clock if an assertion fails before the next navigation.
  if (!page.isClosed()) await page.clock.resume();
});

async function reloadReservations(page: Page) {
  // The next document needs its own timers even when its JS arrives late.
  await page.clock.resume();
  await page.reload();
}

for (const [row, index, id] of [["cũ", 1, 11], ["mới", 0, 12]] as const) {
  test(`dòng ${row} chỉ gửi được khi đến giờ và khóa lại cả hai dòng sau khi gửi`, async ({ page }, info) => {
    const { state, buttons, emails, open } = await openCancellation(page, info);
    await expect(buttons).toHaveCount(2);
    await expect(emails.getByRole("article").first()).toContainText(/11:41:05.*11\/12\/2026/);
    for (const button of await buttons.all()) {
      await expect(button).toBeDisabled();
      await expect(button).toHaveAccessibleDescription(/Có thể gửi lại từ .*11:56:05.*giờ Việt Nam/);
    }
    await page.clock.fastForward(9_999);
    await expect(buttons.nth(0)).toBeDisabled();
    await expect(buttons.nth(1)).toBeDisabled();
    expect(state.posts).toEqual([]);

    state.now = firstDeadline;
    await page.clock.fastForward(1);
    await expect(buttons.nth(0)).toBeEnabled();
    await expect(buttons.nth(1)).toBeEnabled();
    await buttons.nth(index).click();
    await expect(buttons).toHaveCount(3);
    expect(state.posts).toEqual([id]);
    await expect(emails.getByText(/Có thể gửi lại từ .*12:11:05/)).toHaveCount(3);
    for (const button of await buttons.all()) await expect(button).toBeDisabled();

    await reloadReservations(page);
    await expect(open).toBeVisible();
    await open.click();
    await expect(emails.getByText(/Có thể gửi lại từ .*12:11:05/)).toHaveCount(3);
    for (const button of await buttons.all()) await expect(button).toBeDisabled();
    expect(state.posts).toEqual([id]);
  });
}

test("kiểm tra lại mốc mới sau khi mạng lỗi và một admin khác vừa gửi", async ({ page }, info) => {
  const { state, buttons, emails } = await openCancellation(page, info);
  await expect(buttons.nth(1)).toBeDisabled();
  state.failNextRead = true;
  state.now = firstDeadline;
  state.deadline = state.now + cooldown;
  await page.clock.fastForward(10_000);
  await expect(emails.getByRole("status")).toContainText("Hệ thống sẽ tự thử lại");
  for (const button of await buttons.all()) await expect(button).toBeDisabled();
  state.now += 10_000;
  await page.clock.fastForward(10_000);
  await expect(emails.getByText(/Có thể gửi lại từ .*12:11:05/)).toHaveCount(2);
  for (const button of await buttons.all()) await expect(button).toBeDisabled();
  state.now = state.deadline - 1;
  await page.clock.fastForward(cooldown - 10_001);
  for (const button of await buttons.all()) await expect(button).toBeDisabled();
  state.now = state.deadline;
  await page.clock.fastForward(1);
  for (const button of await buttons.all()) await expect(button).toBeEnabled();
  state.now += 1;
  await page.clock.fastForward(1);
  for (const button of await buttons.all()) await expect(button).toBeEnabled();
  expect(state.posts).toEqual([]);
});

test("sau khi đóng hồ sơ bằng tải lại, đồng hồ trang chạy và email chưa đến hạn vẫn bị khóa", async ({ page }, info) => {
  const { state, buttons, open } = await openCancellation(page, info);
  await expect(buttons).toHaveCount(2);
  await expect(buttons.first()).toBeDisabled();
  await reloadReservations(page);

  // A fast cached render can hide a frozen scheduler on the new document.
  const loadedAt = await page.evaluate(() => performance.now());
  await expect.poll(() => page.evaluate(() => performance.now()), {
    message: "Đồng hồ trang phải chạy sau khi tải lại danh sách đặt phòng",
  }).toBeGreaterThan(loadedAt);
  await expect(open).toBeVisible();
  await open.click();
  await expect(buttons).toHaveCount(2);
  for (const button of await buttons.all()) await expect(button).toBeDisabled();
  expect(state.posts).toEqual([]);
});
