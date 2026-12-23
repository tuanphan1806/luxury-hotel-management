import { expect, test } from '@playwright/test';
import { createShiftStaff } from '../qa/staff-shift';
import { desk, openDesk } from './settlement';

test('S06 a pending sign-in check cannot continue after a different account takes over', async ({ page, request, context }, info) => {
  const admin = await desk(request);
  const first = await createShiftStaff(request, admin.token);
  const second = await createShiftStaff(request, admin.token);
  const events: { status: number; t: number; action: string }[] = [];
  page.on('response', response => {
    const action = new URL(response.url()).pathname.split('/').pop();
    if (action && ['me', 'login', 'refresh-token'].includes(action)) {
      events.push({ status: response.status(), t: Date.now(), action });
    }
  });
  await page.goto('/login');
  await page.locator('#login-email').fill(first.username);
  await page.locator('#login-password').fill(first.password);
  await page.route('**/api/user/me', route => route.fulfill({ status: 503, json: {} }), { times: 1 });
  await page.getByRole('button', { name: 'Đăng nhập', exact: true }).click();
  const retry = page.getByRole('button', { name: 'Thử lại', exact: true });
  await expect(retry).toBeVisible();
  const other = await context.newPage();
  await openDesk(other, '/dashboard/rooms', second);
  await expect(other.locator('#dashboard-main-content')).toBeVisible();
  await page.bringToFront();
  try {
    if (await retry.isVisible()) await retry.click();
    await expect(page.locator('#login-email')).toBeVisible();
    await expect(page.locator('#dashboard-main-content')).toHaveCount(0);
    await expect(other.locator('#dashboard-main-content')).toBeVisible();
    expect(events.filter(e => e.action === 'refresh-token')).toHaveLength(0);
  } finally {
    console.log('PENDING411A', JSON.stringify(events));
    await page.screenshot({ path: info.outputPath('account-change.png'), mask: [page.locator('input')] });
  }
});
