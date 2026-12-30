import { expect, test, type Page } from '@playwright/test';
import { createShiftStaff } from '../qa/staff-shift';
import { desk, openDesk } from './settlement';

function observe(page: Page) {
  const events: { t: number; path: string; status?: number }[] = [];
  const mark = (path: string, status?: number) => events.push({ t: Date.now(), path, status });
  page.on('request', request => {
    if (request.isNavigationRequest() && request.frame() === page.mainFrame()) mark(new URL(request.url()).pathname);
  });
  page.on('response', response => {
    const path = new URL(response.url()).pathname;
    if (/\/(auth\/(?:login|refresh-token)|api\/user\/me)$/.test(path)) mark(path, response.status());
  });
  return events;
}

for (const failed of ['profile', 'rotation', 'after login'] as const) {
  test('S08 retry verification without logging in twice after a temporary failure of ' + failed, async ({ page, request }, info) => {
    const staff = await createShiftStaff(request, (await desk(request)).token);
    const events = observe(page);
    const login = failed === 'after login';
    if (login) {
      await page.goto('/login');
      await page.locator('#login-email').fill(staff.username);
      await page.locator('#login-password').fill(staff.password);
    } else {
      await openDesk(page, '/dashboard/rooms', staff);
      await expect(page.locator('#dashboard-main-content')).toBeVisible();
    }
    const path = failed === 'rotation' ? '**/auth/refresh-token' : '**/api/user/me';
    const down = page.waitForResponse(r => r.status() === 503 && r.url().endsWith(path.slice(2)));
    await page.route(path, route => route.fulfill({ status: 503, json: {} }), { times: 1 });
    if (login) await page.getByRole('button', { name: 'Đăng nhập', exact: true }).click();
    else await page.reload();
    await down;
    const retry = page.getByRole('button', { name: 'Thử lại', exact: true });
    try {
      await expect(retry).toBeVisible();
      await expect(page.locator('#dashboard-main-content, #login-password')).toHaveCount(0);
      await page.screenshot({ path: info.outputPath('verification.png') });
      await retry.click();
      await expect(page.locator('#dashboard-main-content')).toBeVisible();
      await expect(page).toHaveURL(login ? /\/dashboard$/ : /\/dashboard\/rooms$/);
      expect(events.filter(e => e.path.endsWith('/auth/login'))).toHaveLength(1);
      expect(events.filter(e => e.path === '/login')).toHaveLength(1);
    } finally {
      console.log('S08', failed, JSON.stringify(events));
      await page.screenshot({ path: info.outputPath('state.png'), mask: [page.locator('input')] });
    }
  });
}
