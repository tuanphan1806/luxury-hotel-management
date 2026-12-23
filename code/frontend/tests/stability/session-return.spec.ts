import { expect, test, type Page } from '@playwright/test';
import { createShiftStaff } from '../qa/staff-shift';
import { desk } from './settlement';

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

for (const [width, section] of [[1440, 'rooms'], [768, 'rooms'], [390, 'rooms'], [1440, 'settings']] as const) {
  const path = '/dashboard/' + section;
  test('S01 return a verified cashier to ' + section + ' at ' + width, async ({ page, request }, info) => {
    const staff = await createShiftStaff(request, (await desk(request)).token);
    await page.setViewportSize({ width, height: 880 });
    const events = observe(page);
    try {
      await page.goto(path);
      await expect(page.locator('#login-email')).toBeVisible();
      await page.locator('#login-email').fill(staff.username);
      await page.locator('#login-password').fill(staff.password);
      await page.getByRole('button', { name: 'Đăng nhập', exact: true }).click();
      await expect(page.locator('#dashboard-main-content')).toBeVisible();
      await page.screenshot({ path: info.outputPath('returned-' + width + '.png') });
      await expect(page).toHaveURL(url => url.pathname === path);
      await page.reload();
      await expect(page.locator('#dashboard-main-content')).toBeVisible();
      await expect(page).toHaveURL(url => url.pathname === path);
      expect(events.filter(e => e.path.endsWith('/auth/login'))).toHaveLength(1);
    } finally {
      console.log('S01', width, JSON.stringify(events));
    }
  });
}
