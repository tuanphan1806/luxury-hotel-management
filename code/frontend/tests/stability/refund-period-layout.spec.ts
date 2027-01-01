import { test, expect } from '@playwright/test';
import { openDesk } from './settlement';

test('unmatched transfer history only prompts for outstanding work', async ({ page }) => {
  let phase: 'review' | 'pending' | 'paid' = 'review';
  await page.route('**/api/admin/statistics/money?*', route => {
    const period = new URL(route.request().url()).searchParams;
    const refunded = phase === 'paid' ? 35000 : 0;
    return route.fulfill({ json: { success: true, data: {
      from: period.get('from'), to: period.get('to'), granularity: 'day', timezone: 'Asia/Ho_Chi_Minh',
      totals: { cashIncome: 0, transferIncome: 0, totalIncome: 0, cashRefund: 0, transferRefund: refunded,
        totalRefund: refunded, netRevenue: -refunded, paymentCount: 0, refundCount: Number(refunded > 0) },
      periods: [], unmatchedTransferAmount: 35000, unmatchedTransferCount: 1,
      unmatchedTransferReviewCount: Number(phase === 'review'), pendingUnmatchedRefundCount: Number(phase === 'pending'),
      generatedAtUtc: new Date().toISOString(),
    } } });
  });
  await page.route('**/api/admin/statistics/money/reservations?*', route =>
    route.fulfill({ json: { success: true, data: { content: [], totalElements: 0, page: 0, size: 100 } } }));
  await openDesk(page, '/dashboard/statistics', { username: 'admin', password: process.env.QA_LOGIN ?? '123456' });
  const history = page.locator('aside').filter({ hasText: '1 khoản chuyển đến chưa ghép đơn' });
  for (const step of ['review', 'pending', 'paid'] as const) {
    phase = step;
    if (step !== 'review') await page.reload();
    await expect(page.getByRole('region', { name: 'Tổng hợp thu chi' })).toBeVisible({ timeout: 30_000 });
    await expect(history).toBeVisible();
    await expect(history).toContainText(/35[.,]000/);
    await expect(history.getByText(/giao dịch cần kiểm tra/)).toHaveCount(step === 'review' ? 1 : 0);
    await expect(history.getByText(/khoản đang chờ hoàn/)).toHaveCount(step === 'pending' ? 1 : 0);
  }
});

for (const media of ['screen', 'print'] as const) {
  test('CA09 refund-only period keeps totals and channel amounts readable on ' + media, async ({ page }, info) => {
    await page.setViewportSize({ width: 768, height: 1024 });
    // A refund can be posted in a later period than the original receipt.
    const totals = {
      cashIncome: 0, transferIncome: 0, totalIncome: 0,
      cashRefund: 37000, transferRefund: 0, totalRefund: 37000,
      netRevenue: -37000, paymentCount: 0, refundCount: 1,
    };
    await page.route('**/api/admin/statistics/money?*', route => {
      const period = new URL(route.request().url()).searchParams;
      return route.fulfill({ json: { success: true, data: {
        from: period.get('from'), to: period.get('to'), granularity: 'day',
        timezone: 'Asia/Ho_Chi_Minh', totals, periods: [],
        unmatchedTransferAmount: 0, unmatchedTransferCount: 0, generatedAtUtc: new Date().toISOString(),
      } } });
    });
    await page.route('**/api/admin/statistics/money/reservations?*', route =>
      route.fulfill({ json: { success: true, data: { content: [], totalElements: 0, page: 0, size: 100 } } }));
    await openDesk(page, '/dashboard/statistics', { username: 'admin', password: process.env.QA_LOGIN ?? '123456' });
    const summary = page.getByRole('region', { name: 'Tổng hợp thu chi' });
    for (const lang of ['vi', 'en']) {
      if (lang === 'en') {
        if (media === 'print') await page.emulateMedia({ media: 'screen' });
        await page.evaluate(() => {
          document.cookie = 'hotel_locale=en; Path=/';
          localStorage.setItem('hotel_locale', 'en');
        });
        await page.reload();
      }
      await expect(page.locator('html')).toHaveAttribute('lang', lang);
      // A language switch reloads the dashboard and repeats the permission check.
      // Enter print mode only after this session can actually see the report.
      await expect(summary).toBeVisible({ timeout: 30_000 });
      const net = new Intl.NumberFormat(lang === 'vi' ? 'vi-VN' : 'en-US',
        { style: 'currency', currency: 'VND', maximumFractionDigits: 0 }).format(-37000);
      await expect(summary.getByText(net, { exact: true })).toBeVisible();
      if (media === 'print') {
        await page.emulateMedia({ media });
        await expect(summary.getByText(net, { exact: true })).toBeVisible();
      }
      await page.evaluate(() => document.fonts.ready);
      await summary.scrollIntoViewIfNeeded();
      await summary.screenshot({ path: info.outputPath('totals-' + lang + '.png'), animations: 'disabled' });
      const overflow = await summary.evaluate(section => {
        const values = Array.from(section.querySelectorAll('article p, dt, dd'));
        return {
          page: Math.max(0, document.documentElement.scrollWidth - window.innerWidth),
          grid: section.scrollWidth - section.clientWidth,
          clipped: values.filter(el => el.scrollWidth > el.clientWidth + 1).map(el => el.textContent),
        };
      });
      console.log(lang, JSON.stringify(overflow));
      expect.soft(overflow).toEqual({ page: 0, grid: 0, clipped: [] });
    }
  });
}
