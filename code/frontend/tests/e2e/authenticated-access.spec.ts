import { expect, test, type Page } from "@playwright/test";
import { requireIsolation } from '../qa/require-isolation';

const DEMO_PASSWORD = "123456";

async function loginThroughUi(page: Page, username: string) {
  await page.goto("/login");
  // Wait for hydration before filling controlled fields after a cold compile.
  await expect(page.getByText('Đang kiểm tra phương thức đăng nhập...', { exact: true })).toBeHidden({ timeout: 30_000 });
  await page.locator("#login-email").fill(username);
  await page.locator("#login-password").fill(DEMO_PASSWORD);

  const loginResponsePromise = page.waitForResponse((response) => (
    response.request().method() === "POST"
    && response.url().includes("/backend_proxy/auth/login")
  ));
  await page.getByRole("button", { name: /^Đăng nhập$/ }).click();
  const loginResponse = await loginResponsePromise;
  expect(loginResponse.status()).toBe(200);

  const payload = await loginResponse.json() as { accessToken?: string };
  expect(payload.accessToken).toBeTruthy();
  return payload.accessToken!;
}

test.describe("authenticated role and session boundaries", () => {
  test.beforeAll(requireIsolation);
  test.describe.configure({ mode: "default" });

  test.beforeEach(({}, testInfo) => {
    test.skip(testInfo.project.name !== "desktop-chrome", "Stateful account tests run once to avoid invalidating single-device staff sessions.");
  });

  test("ADMIN reaches operations pages and the ADMIN-only audit API", async ({ page }) => {
    const token = await loginThroughUi(page, "admin");
    await expect(page).toHaveURL(/\/dashboard$/);
    await expect(page.getByRole("link", { name: "Nhật ký hệ thống" })).toBeVisible();

    const auditResponse = await page.request.get(
      "/backend_proxy/api/admin/audit-logs?page=0&size=5",
      { headers: { Authorization: `Bearer ${token}` } },
    );
    expect(auditResponse.status()).toBe(200);

    await page.getByRole("link", { name: "Nhật ký hệ thống" }).click();
    await expect(page).toHaveURL(/\/dashboard\/audit-logs$/);
    await expect(page.getByRole("heading", { name: "Dòng thời gian thao tác" })).toBeVisible();
  });

  test("room status stays inside each card and inactive prices keep their contrast", async ({ page }) => {
    await loginThroughUi(page, "admin");
    await expect(page).toHaveURL(/\/dashboard$/);
    // Present both states without deactivating a room in the shared QA database.
    await page.route("**/backend_proxy/api/room-types/admin", async (route) => {
      const response = await route.fetch();
      const json = await response.json();
      json.data[0].active = true;
      json.data[1].active = false;
      await route.fulfill({ response, json });
    });
    await page.goto("/dashboard/room-types");
    const cards = page.locator("article[aria-labelledby^='room-type-']");
    const inactive = cards.filter({ has: page.getByTestId("room-type-status").filter({ hasText: "Ngừng hoạt động" }) });
    await expect(cards.first()).toBeVisible();
    await expect(inactive.first().getByRole("button", { name: "Kích hoạt" })).toBeVisible();
    const remove = inactive.first().getByRole("button", { name: "Xóa", exact: true });
    await expect(remove).toBeVisible();
    await expect(cards.filter({ has: page.getByTestId("room-type-status").filter({ hasText: "Đang hoạt động" }) })
      .getByRole("button", { name: "Xóa", exact: true })).toHaveCount(0);
    await expect(page.getByTestId("room-type-status").filter({ hasText: "Đang hoạt động" }).first()).toBeVisible();
    for (const width of [1440, 768, 390, 320]) {
      await page.setViewportSize({ width, height: 900 });
      const metrics = await cards.evaluateAll((elements) => elements.map((card) => {
        const bounds = card.getBoundingClientRect();
        const name = card.querySelector("h4")!.getBoundingClientRect();
        const status = card.querySelector('[data-testid="room-type-status"]')!.getBoundingClientRect();
        const price = card.querySelector('[data-testid="overnight-price"]')!;
        const priceBox = price.getBoundingClientRect();
        const style = getComputedStyle(price);
        return {
          inside: [priceBox, status].every(box => box.x >= bounds.x && box.right <= bounds.right
            && box.y >= bounds.y && box.bottom <= bounds.bottom),
          separate: status.y >= priceBox.bottom && status.y >= name.bottom,
          opaque: getComputedStyle(card).opacity === "1" && style.opacity === "1",
          colors: [style.backgroundColor, style.color].join("/"),
        };
      }));
      expect(metrics.length).toBeGreaterThan(1);
      expect(new Set(metrics.map(m => m.colors)).size).toBe(1);
      for (const metric of metrics) expect(metric).toMatchObject({ inside: true, separate: true, opaque: true });
      if (width < 768) {
        await inactive.first().evaluate(card => card.scrollIntoView({ block: "start", behavior: "instant" }));
        await expect(remove).toBeInViewport();
        await expect(page.locator('button[aria-label*="Back to top"]')).toBeHidden();
        await remove.click({ trial: true });
      }
    }
    await remove.click();
    const dialog = page.getByRole("dialog", { name: "Xóa loại phòng" });
    await expect(dialog).toContainText("Thao tác xóa không thể hoàn tác.");
    await dialog.getByRole("button", { name: "Hủy" }).click();
    await expect(dialog).toBeHidden();
    await expect(remove).toBeVisible();
  });

  test("STAFF keeps operational access but cannot see or call audit history", async ({ page }) => {
    const token = await loginThroughUi(page, "staff1");
    await expect(page).toHaveURL(/\/dashboard$/);
    await expect(page.getByRole("link", { name: "Đặt phòng", exact: true })).toBeVisible();
    await expect(page.getByRole("link", { name: "Nhật ký hệ thống" })).toHaveCount(0);

    const auditResponse = await page.request.get(
      "/backend_proxy/api/admin/audit-logs?page=0&size=5",
      { headers: { Authorization: `Bearer ${token}` } },
    );
    expect(auditResponse.status()).toBe(403);
  });

  test("CUSTOMER returns to the hotel site and cannot remain in the dashboard", async ({ page }) => {
    await loginThroughUi(page, "customer1");
    await expect(page).toHaveURL(/\/$/);

    await page.goto("/dashboard");
    // The first local-dev visit may cold-compile /account before the client
    // redirect settles. Keep the assertion strict while allowing that compile.
    await expect(page).toHaveURL(/\/account$/, { timeout: 15_000 });
  });

  test("front desk searches seeded facilities with accented and unaccented Vietnamese", async ({ page }) => {
    await loginThroughUi(page, "staff1");
    await expect(page).toHaveURL(/\/dashboard$/);
    await page.goto("/dashboard/facilities");
    const search = page.locator("#facility-search");
    const pool = page.getByRole("heading", { name: "Hồ bơi", exact: true });
    await expect(pool).toBeVisible();
    for (const keyword of ["hồ bơi", "  HO  BOI  "]) {
      await search.fill(keyword);
      await expect(pool).toBeVisible();
    }
    await search.fill("no-matching-qa-facility");
    await expect(pool).toHaveCount(0);
    await search.fill("");
    await expect(pool).toBeVisible();
  });

  test("a second ADMIN login invalidates the first device token", async ({ request }) => {
    const firstLogin = await request.post("/backend_proxy/auth/login", {
      data: { username: "admin", password: DEMO_PASSWORD },
    });
    expect(firstLogin.status()).toBe(200);
    const firstToken = (await firstLogin.json() as { accessToken: string }).accessToken;

    const secondLogin = await request.post("/backend_proxy/auth/login", {
      data: { username: "admin", password: DEMO_PASSWORD },
    });
    expect(secondLogin.status()).toBe(200);
    const secondToken = (await secondLogin.json() as { accessToken: string }).accessToken;

    const staleSession = await request.get("/backend_proxy/api/user/me", {
      headers: { Authorization: `Bearer ${firstToken}` },
    });
    const currentSession = await request.get("/backend_proxy/api/user/me", {
      headers: { Authorization: `Bearer ${secondToken}` },
    });

    expect(staleSession.status()).toBe(401);
    expect(currentSession.status()).toBe(200);
  });

  test("S08 a temporary profile failure on My bookings offers a safe return to the same account", async ({ page }, info) => {
    let logins = 0;
    page.on("request", r => {
      if (r.url().endsWith("/auth/login")) logins++;
    });
    await loginThroughUi(page, "customer1");
    await expect(page).toHaveURL(/\/$/);
    const mine = () => page.waitForResponse(r => r.url().endsWith("/api/reservations/my") && r.status() === 200);
    const initial = mine();
    await page.goto("/my-bookings");
    await initial;
    let unavailable = true;
    await page.route("**/api/user/me", route => unavailable
      ? route.fulfill({ status: 503, json: {} }) : route.continue());
    const failed = page.waitForResponse(r => r.url().endsWith("/api/user/me") && r.status() === 503);
    await page.reload();
    await failed;
    const retry = page.getByRole("button", { name: "Thử lại", exact: true });
    await expect(retry).toBeVisible();
    await page.screenshot({ path: info.outputPath("guest-retry.png") });
    const resumed = mine();
    unavailable = false;
    await retry.click();
    await resumed;
    await expect(page).toHaveURL(/\/my-bookings$/);
    await expect(retry).toHaveCount(0);
    expect(logins).toBe(1);
  });
});
