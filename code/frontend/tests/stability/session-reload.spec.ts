import { expect, test, type Page } from '@playwright/test';
import { openDesk, stay } from './settlement';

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

test('S02 retain the cashier and unpaid stay on immediate load and reload', async ({ page, request }, info) => {
  const s = await stay(request);
  await openDesk(page, s.url);
  const action = page.getByRole('button', { name: 'Đối soát & trả phòng', exact: true });
  const events = observe(page);
  try {
    for (let n = 0; n < 10; n++) {
      await expect(action).toBeVisible();
      await page.goto(s.url);
      await page.reload();
      await expect(action).toBeVisible();
      await expect(page.locator('#login-email')).toHaveCount(0);
    }
    await action.click();
    await expect(page.getByTestId('checkout-modal')).toBeVisible();
    expect((await s.balance()).acceptedAmount).toBe(0);
    expect(events.some(e => e.path === '/login')).toBe(false);
  } finally {
    console.log('S02', JSON.stringify(events));
    await page.screenshot({ path: info.outputPath('after-reload.png') });
  }
});
